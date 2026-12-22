# JDBC Query Runner Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One runnable jar that executes read-only queries against Oracle from the command line.

**Architecture:** A single class, `JdbcQuery`, with small static methods for parsing and formatting, and a `run` method that does the JDBC work and returns the exit code. `main` only calls `run` and exits. Maven Shade bundles the Oracle driver.

**Tech Stack:** Java 11 bytecode, Maven, ojdbc11, JUnit 5, Testcontainers (tests only).

**Spec:** `docs/superpowers/specs/2026-12-22-jdbc-query-design.md`

## Global Constraints

- Compile with `maven.compiler.release` 11: no records, text blocks or switch expressions, tests included.
- Only runtime dependency: `com.oracle.database.jdbc:ojdbc11:23.26.3.0.0`.
- Only statements starting with SELECT or WITH are accepted.
- The password comes from `DB_PASSWORD` or a no-echo prompt; there is no password option, and it is never printed.
- Defaults: 100 rows, 60 second timeout. `--max-rows 0` means all.
- Exit codes: 0 success, 1 database error, 2 bad usage or configuration.

## Review Focus

- A `;` inside a comment or string at a line end: must not split the query (Task 1).
- A trailing `;` on `-e`: must be removed, or Oracle rejects the query (Task 1).
- Values with line breaks, or very long ones: must not break the table (Task 1).
- Database unreachable: must fail with a message and exit 1, not hang (Task 2).
- No `DB_PASSWORD` and no terminal, such as a cron job: must explain and exit 2 (Task 2).

---

### Task 1: Project setup, input parsing and table output

**Files:**
- Create: `pom.xml`, `.gitignore` (`target/`, `.idea/`), `src/main/java/JdbcQuery.java`
- Test: `src/test/java/JdbcQueryTest.java`

**Interfaces (all static, package-private, in `JdbcQuery`, default package):**
- `class UsageException extends RuntimeException` with a message constructor
- `class Options { String sql; Path file; List<String> params; int maxRows = 100; int timeoutSeconds = 60; }`
- `Options parseArgs(String[] args)`
- `Object parseParam(String raw)`
- `List<String> splitStatements(String text)`
- `boolean isQuery(String sql)`
- `String formatTable(List<String> headers, List<List<String>> rows)`

- [ ] **Step 1: Create the branch and commit the documents**

```bash
git switch -c jdbc-query
git add docs && git commit -m "docs: add JDBC query runner design and plan"
```

- [ ] **Step 2: Create `pom.xml` and `.gitignore`**

Coordinates `test:jdbc-query:1.0`, `finalName` `jdbc-query`, UTF-8 sources, the driver above, `org.junit.jupiter:junit-jupiter:5.13.4` (test), compiler plugin 3.14.1, surefire 3.5.4.

- [ ] **Step 3: Write the failing tests**

| Test | Assertions |
|---|---|
| `parsesDefaults` | `-e "select 1 from dual"` gives that sql, 100 rows, 60 seconds, no params |
| `parsesAllOptions` | `--param int:1 --param b --max-rows 0 --timeout 5` gives params `[int:1, b]` in order, 0, 5 |
| `rejectsBadUsage` | `UsageException` for: no args; both `-e` and `-f`; unknown option; option without a value; `--max-rows -1`; `--max-rows x`; `--timeout -1` |
| `parsesParams` | `abc` → `"abc"`; `str:int:1` → `"int:1"`; `int:42` → `42L`; `dec:1.50` → `new BigDecimal("1.50")`; `date:2026-01-31` → `java.sql.Date.valueOf("2026-01-31")`; `foo:1` → `"foo:1"` |
| `rejectsBadParams` | `UsageException` for `int:x`, `dec:x`, `date:31/01/2026` |
| `splitsStatements` | `"select 1\nfrom dual;\r\nselect 2 from dual"` → two statements without `;` |
| `stripsTrailingSemicolon` | `"select 1 from dual; "` → `["select 1 from dual"]` |
| `ignoresSemicolonInCommentsAndQuotes` | One statement each for `"select 1 -- note;\nfrom dual"`, `"select /* a;\n */ 1 from dual"`, `"select 'a;\nb' from dual"` |
| `dropsEmptyAndCommentOnlyParts` | `""` and `"-- end"` → empty list |
| `recognisesQueries` | True for `"SELECT 1"`, `"with x as"`, `"-- c\n/* d */ select 1"`; false for `"delete from t"`, `"selected"`, `"begin null; end;"` |
| `formatsTable` | Header, dashes, then rows; columns padded to the widest value, separated by two spaces; a Java `null` shows as `NULL` |
| `keepsRowsOnOneLine` | Line breaks become spaces; values over 100 characters are cut to 97 plus `...` |

- [ ] **Step 4: Run `mvn -q test`.** Expected: compilation fails, `JdbcQuery` missing.

- [ ] **Step 5: Implement the interfaces above**

`splitStatements` is one character scan with four modes: normal, quote (`'` or `"`), line comment and block comment. It splits only in normal mode, on a `;` followed by nothing but whitespace up to the line end. `isQuery` skips leading whitespace and comments, then needs SELECT or WITH as a whole word, in any case.

- [ ] **Step 6: Run `mvn -q test`.** Expected: all pass.

- [ ] **Step 7: Commit**

```bash
git add pom.xml .gitignore src && git commit -m "feat: parse query input and format results"
```

### Task 2: Run queries against Oracle

**Files:**
- Modify: `pom.xml`, `src/main/java/JdbcQuery.java`, `src/test/java/JdbcQueryTest.java`
- Test: `src/test/java/JdbcQueryIT.java`

**Interfaces:**
- Consumes: everything from Task 1
- Produces: `static int run(String[] args, Map<String, String> env, Supplier<char[]> passwordPrompt, PrintStream out, PrintStream err)` and `public static void main(String[] args)`

- [ ] **Step 1: Add test tooling to `pom.xml`**

`org.testcontainers:oracle-free:1.21.4` and `org.testcontainers:junit-jupiter:1.21.4` (test), and failsafe 3.5.4 bound to `integration-test` and `verify`.

- [ ] **Step 2: Write the failing unit tests (no database)**

| Test | Assertions |
|---|---|
| `usageErrorsExit2` | No args: exit 2, usage text on `err` |
| `missingConnectionSettingsExit2` | Missing `DB_URL` or `DB_USER`: exit 2, `err` names the variable |
| `missingPasswordExit2` | No `DB_PASSWORD` and the prompt returns `null`: exit 2, `err` contains `DB_PASSWORD` |
| `rejectsNonQueryBeforeConnecting` | File with a SELECT then a DELETE, unreachable URL: exit 2, `err` contains `Only SELECT` |
| `rejectsParamsWithSeveralQueries` | Two statements plus `--param`: exit 2 |
| `emptyOrMissingFileExit2` | Exit 2 for each, with the file name on `err` |
| `unreachableDatabaseExit1` | URL `jdbc:oracle:thin:@//127.0.0.1:1/x`: exit 1 within 30 seconds, password not in `out` or `err` |

- [ ] **Step 3: Write the failing Oracle tests in `JdbcQueryIT`**

Use `@Testcontainers(disabledWithoutDocker = true)` and a static `OracleContainer("gvenzl/oracle-free:slim-faststart")`. Setup creates table `t(id number, name varchar2(20))` with rows `(1,'a')`, `(2,null)`, `(3,'c')`.

| Test | Assertions |
|---|---|
| `runsQueryWithParam` | `select name from t where id = ?` with `int:1`: exit 0, prints `a` and `1 row` |
| `bindsDate` | `select to_char(?, 'YYYY-MM-DD') d from dual` with `date:2026-01-31` prints `2026-01-31` |
| `printsNull` | Row 2 prints `NULL` |
| `limitsRows` | `--max-rows 2`: prints 2 rows and `more available`; with 3 or 0, that text is absent |
| `runsFileAndStopsAtError` | Valid query, query on a missing table, valid query: exit 1, first result printed, `ORA-00942` on `err`, third not run |
| `transactionIsReadOnly` | A SELECT calling a function that inserts into `t`: exit 1, `t` still has 3 rows |
| `printsClob` | `select to_clob('hello') c from dual` prints `hello` |

- [ ] **Step 4: Run `mvn -q verify`.** Expected: compilation fails, `run` missing.

- [ ] **Step 5: Implement `run` and `main`**

- Order: parse options, read and check all statements, parse params, read settings, connect. Nothing connects until the input is valid.
- Connect with properties `user`, `password` and `oracle.net.CONNECT_TIMEOUT` = `15000`.
- `setAutoCommit(false)`, execute `SET TRANSACTION READ ONLY`, run each statement as a `PreparedStatement` with `setQueryTimeout`, and always roll back before closing.
- Read values with `getString`, except BLOB columns, which print `<BLOB>`. With a row limit, read one extra row to know whether more exist.
- After each table: `N row(s), execute X ms, fetch Y ms`, plus `, more available` when cut off. Use `row` for 1 and `rows` otherwise.
- `UsageException` → message, exit 2. `SQLException` → message, exit 1. No stack traces.
- `main` passes `System.getenv()` and a prompt using `System.console()`, returning `null` when there is no console.

- [ ] **Step 6: Run `mvn -q verify`.** Expected: all pass, and the `JdbcQueryIT` tests are run, not skipped (see `target/failsafe-reports`). The first run downloads the Oracle image.

- [ ] **Step 7: Commit**

```bash
git add pom.xml src && git commit -m "feat: run read-only queries against Oracle"
```

### Task 3: Single jar and README

**Files:**
- Modify: `pom.xml`, `README.md`

**Interfaces:**
- Consumes: `JdbcQuery.main`
- Produces: `target/jdbc-query.jar`

- [ ] **Step 1: Add shade plugin 3.6.1 at `package`**

Main class `JdbcQuery`, manifest entry `Multi-Release: true`, `ServicesResourceTransformer` so the driver still registers, and exclude `META-INF/*.SF`, `META-INF/*.DSA` and `META-INF/*.RSA`.

- [ ] **Step 2: Build and check the jar without a database**

Run: `mvn -q package && java -jar target/jdbc-query.jar; echo $?`
Expected: usage text, then `2`.

- [ ] **Step 3: Check the jar against Oracle**

Start a temporary `gvenzl/oracle-free:slim-faststart` container with a generated password on a free local port. From an empty directory containing only the jar, run `-e "select 1 from dual"`. Expected: a table with `1`, exit 0. Remove only that container afterwards.

- [ ] **Step 4: Write `README.md`**

Cover the build command, copying the jar with `scp`, the three environment variables, one `-e` and one `-f` example, the options table and parameter prefixes from the spec, exit codes, and the advice to use a read-only database user. State that Java 11 or newer is required.

- [ ] **Step 5: Commit**

```bash
git add pom.xml README.md && git commit -m "feat: package as a single runnable jar"
```
