# Interactive Prompt Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Running the jar without `-e` or `-f` opens a prompt to list tables and run selects until you quit.

**Architecture:** A new `Shell` class holds the prompt loop and commands, and reads through a small `Input` interface so it can be tested without a terminal. `JlineInput` implements it. Queries still run through `JdbcQuery.runReadOnly`, which keeps every existing protection.

**Tech Stack:** Java 11 bytecode, JLine 4.7.1, ojdbc11, JUnit 5, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-22-interactive-prompt-design.md`

## Global Constraints

- Compile with `maven.compiler.release` 11.
- Runtime dependencies: the existing `ojdbc11`, plus `org.jline:jline-reader:4.7.1` and `org.jline:jline-terminal:4.7.1` with `org.jline:jline-native` excluded.
- `-e` and `-f` keep their behaviour and output format.
- Only SELECT and WITH, each query in its own read-only transaction.
- Neither the password nor the queries are written to disk. The password never enters the history.
- Exit codes: 0 quit, 1 database error or lost connection, 2 bad usage or no terminal.

## Proven before planning

On `eclipse-temurin:11-jre` with a noexec `/tmp` and no `jline-native`,
`TerminalBuilder.builder().system(true).provider("exec").dumb(false).encoding(UTF_8)`
gives a working terminal: masked input, up arrow, accents, and Ctrl-C both while
typing and while code runs. A terminal reporting 0 columns draws nothing until
given a size.

## Review Focus

- `quit` or `exit` typed without `!`: must quit, not wait for a `;` (Task 2).
- Several queries pasted at once: must all run, in order (Task 2).
- A read-only user who owns no tables: `!tables` must still help (Task 2).
- Connection dropped while idle, as firewalls do: must say so and exit 1, not repeat errors (Task 2).
- A terminal that reports no size: the prompt must still be visible (Task 3).

---

### Task 1: Prepare the query engine

**Files:**
- Modify: `src/main/java/JdbcQuery.java`
- Test: `src/test/java/JdbcQueryTest.java`, `src/test/java/JdbcQueryIT.java`

**Interfaces (static, package-private, in `JdbcQuery`):**
- `Options` gains `boolean boxed` (default false)
- `String formatBoxed(List<String> headers, List<List<String>> rows)`
- `boolean endsWithTerminator(String text)`
- `class Cancellation { void cancel(); }`
- `void runReadOnly(Connection, List<String> statements, List<Object> params, Options, Cancellation, PrintStream out) throws SQLException`. The current five-argument form stays and passes a new `Cancellation`.

- [ ] **Step 1: Create the branch and commit the documents**

```bash
git switch -c interactive-prompt
git add docs && git commit -m "docs: add interactive prompt design and plan"
```

- [ ] **Step 2: Write the failing tests**

| Test | Assertions |
|---|---|
| `formatsBoxedTable` | Headers `ID`, `NAME` with rows `1, Anna` and `200, null` give the box below |
| `findsTerminator` | True for `"select 1;"`, `"select 1\nfrom dual; "`; false for `"select 1"`, `"select 1 -- a;"`, `"select 'a;"`, `"select 1; select 2"`, `""` |
| `cancelStopsQuery` (IT) | `cancel()` from another thread 1 second into the long `all_objects` cross join, with a 60 second timeout: `SQLException` with message `Cancelled` within 10 seconds, and the same connection then runs `select 1 from dual` |

```
+-----+------+
| ID  | NAME |
+-----+------+
| 1   | Anna |
| 200 | NULL |
+-----+------+
```

- [ ] **Step 3: Run `mvn -q test-compile`.** Expected: compilation fails on the new names.

- [ ] **Step 4: Implement**

- `formatBoxed` reuses `toCells` and the width calculation from `formatTable`.
- `endsWithTerminator` shares the scan in `splitStatements`; don't write a second scanner.
- `Cancellation` holds the running statement, set and cleared by `runQuery`. `cancel()` does nothing when no query is running. It also sets a flag, reset when a query starts, that the fetch loop checks alongside the deadline.

- [ ] **Step 5: Run `mvn verify`.** Expected: all pass, none skipped.

- [ ] **Step 6: Commit** `git add src && git commit -m "feat: add boxed tables and query cancellation"`

### Task 2: The prompt

**Files:**
- Create: `src/main/java/Shell.java`, `src/main/java/JlineInput.java`
- Modify: `pom.xml`, `src/main/java/JdbcQuery.java`
- Test: `src/test/java/ShellTest.java`, `src/test/java/ShellIT.java`, helpers in the two existing test classes

**Interfaces:**
- Consumes: Task 1
- `interface Input extends AutoCloseable` (nested in `Shell`):
  - `String readStatement()`: a whole command or query; `null` on Ctrl-D, `""` on Ctrl-C
  - `char[] readPassword()`: `null` on Ctrl-C or Ctrl-D
  - `void onInterrupt(Runnable action)`: Ctrl-C while a query runs
- `Shell(Connection connection, JdbcQuery.Options options, Input input, PrintStream out, PrintStream err)` and `int run() throws SQLException`
- `static boolean Shell.isComplete(String text)`
- `static Input JlineInput.open()`: `null` when there is no usable terminal
- `JdbcQuery.run` gains a last parameter, `Supplier<Shell.Input> terminal`

- [ ] **Step 1: Add the two JLine dependencies**, each excluding `org.jline:jline-native`

- [ ] **Step 2: Write the failing unit tests** (existing helpers pass `() -> null` as the terminal)

| Test | Assertions |
|---|---|
| `knowsWhenInputIsComplete` | True for `""`, `"!tables"`, `"quit"`, `"EXIT;"`, `"select 1;"`; false for `"select 1"`, `"select 1\nfrom dual"` |
| `noTerminalExit2` | No args, terminal gives `null`: exit 2, usage on `err` |
| `paramNeedsAQuery` | `--param a` alone: exit 2, `err` contains `--param` |
| `optionsAloneOpenThePrompt` | `parseArgs("--max-rows", "5")` succeeds with `sql` and `file` both null |

In the existing `rejectsBadUsage`, drop the empty case, now valid for `parseArgs`.

- [ ] **Step 3: Write the failing `ShellIT` tests**, with an `Input` fed from a list and the table from `JdbcQueryIT`

| Test | Assertions |
|---|---|
| `quits` | `!quit`, `quit`, `exit;` and end of input each return 0 |
| `listsOwnTables` | `!tables` prints a boxed table with `T` and `TABLE` |
| `listsAnotherSchema` | `!tables sys` prints `DUAL`; case does not matter |
| `listsSchemasWhenYouHaveNoTables` | Connected as a new user who can only read `t`: `!tables` prints `No tables or views` and the owner of `t` |
| `runsPastedQueries` | One input with two queries prints both results, in order |
| `carriesOnAfterErrors` | Missing table, `delete from t;`, `!nope`, then a valid query: three messages on `err`, last result printed, exit 0 |
| `seesFreshData` | Same count query before and after another connection commits an insert: the count changes |
| `lostConnectionExit1` | Session killed by `system` between two queries: exit 1, `err` contains `Connection lost` |

- [ ] **Step 4: Run `mvn -q test-compile`.** Expected: compilation fails, `Shell` missing.

- [ ] **Step 5: Implement `Shell`**

- Prints `Connected as <user>` and a hint naming `!help`, then loops. Sets `boxed` on the options.
- Input holding several queries runs each through `runReadOnly` separately, and stops at the first error.
- `isQuery` failures print the existing "Only SELECT" message.
- After a `SQLException`, `connection.isValid(5)` false means `Connection lost`, exit 1.
- `!tables` uses `connection.getSchema()`. A schema argument is upper-cased unless it is in double quotes. It ignores `--max-rows`.
- `!help` lists the commands, says queries end with `;`, and points to `-e` with `--param` for `?` values.

Tables query, with the schema bound:

```sql
select owner, object_name name, object_type type from all_objects
where owner = ? and object_type in ('TABLE', 'VIEW') order by object_name
```

When it would be empty, print `No tables or views you can read in <schema>. Other schemas:` and run:

```sql
select o.owner, count(*) tables from all_objects o
join all_users u on u.username = o.owner
where u.oracle_maintained = 'N' and o.object_type in ('TABLE', 'VIEW')
group by o.owner order by o.owner
```

- [ ] **Step 6: Implement `JlineInput`**

- Terminal built as in "Proven before planning"; a build failure returns `null`. If the width is 0, set the size to 80x24.
- A parser that throws `EOFError` on accept while `Shell.isComplete` is false, so a multi-line query is one history entry. Prompts are `sql> ` and `  -> `.
- Options: `DISABLE_EVENT_EXPANSION` (or `!tables` is taken as a history command) and `INSERT_TAB`. Set no history file.
- The password is read by a separate `LineReader`, so it cannot reach the history.

- [ ] **Step 7: Connect it in `JdbcQuery`**

With neither `-e` nor `-f`: refuse `--param`, open the terminal or exit 2 with the usage, read settings, connect as now, run the `Shell`, and close the terminal. The password prompt comes from `Input.readPassword()`. Add the prompt to the usage text.

- [ ] **Step 8: Run `mvn verify`.** Expected: all pass, none skipped.

- [ ] **Step 9: Commit** `git add pom.xml src && git commit -m "feat: add interactive prompt"`

### Task 3: Real terminal check and README

**Files:**
- Modify: `README.md`

- [ ] **Step 1: Drive the packaged jar through a pseudo-terminal**

Use a temporary Oracle container and `eclipse-temurin:11-jre` with a noexec `/tmp`, sharing its network. Session: password, `!tables`, a two-line query, up arrow and edit, a query containing `é`, Ctrl-C while typing, Ctrl-C during a long query, `!quit`. Run it with a normal size and no locale, with size 0x0, and with `TERM` unset.

Expected each time: every step answers, exit 0, the password never appears, and no new files in the home directory. Remove only the containers started here.

- [ ] **Step 2: Check the jar**

`unzip -l target/jdbc-query.jar` lists no JLine `.so`, `.dylib` or `.dll`, and the jar is under 8.5 MB. `-e` output matches the format from before this branch.

- [ ] **Step 3: Update `README.md`**: a prompt section with the example session from the design, the commands, Ctrl-C and Ctrl-D, and that history is not saved

- [ ] **Step 4: Commit** `git add README.md && git commit -m "docs: describe the interactive prompt"`
