# JDBC query runner: design

Status: approved 2026-12-22

## Why

Some queries need testing against Oracle databases that can't be reached from
the laptop. The tool is built on the laptop, copied to a server that has
database access, and run there.

## Goals

- One jar to copy, containing the class and the Oracle driver.
- Run a query, or a file of queries, from the command line.
- Show the rows, the row count and the time taken.

## Non-goals

- Interactive shell, other databases, connection pool, CSV/JSON output.
- INSERT/UPDATE/DELETE, DDL, PL/SQL blocks.

## Must not happen

- Changing data by accident.
- Exposing the password in the shell history or process list.

## Approaches

1. **SQLLine plus the driver jar.** No code, but no bind parameters seen in its
   options, and `-p` puts the password on the command line.
2. **Own small class (chosen by the user).** Code to maintain, but full control
   over the JDBC calls and safety.
3. **SSH tunnel from the laptop.** Nothing to copy, but queries don't run from
   the server, and tunnels may not be allowed.

## Usage

    export DB_URL='jdbc:oracle:thin:@//dbhost:1521/service'
    export DB_USER='user'
    java -jar jdbc-query.jar -e "select * from emp where id = ?" --param int:42
    java -jar jdbc-query.jar -f queries.sql

| Option | Meaning |
|---|---|
| `-e <sql>` / `-f <file>` | What to run; exactly one is required |
| `--param <value>` | Value for the next `?`, repeatable, only with a single query |
| `--max-rows <n>` | Rows to print per query; default 100, 0 for all |
| `--timeout <sec>` | Query timeout; default 60 |

## Behaviour

Everything below is a proposal by Claude, not something the user specified.

- **Password:** read from `DB_PASSWORD`; if unset, prompt without echo.
- **Parameters:** text by default. `int:`, `dec:`, `date:` (yyyy-mm-dd) and
  `str:` prefixes set the type, since a wrong type can change Oracle's plan.
- **Files:** a query ends with `;` at the end of a line. The `;` is removed
  before sending. Queries run in order and stop at the first error.
- **Read-only:** only statements starting with SELECT or WITH (after comments)
  are accepted. Autocommit is off, `SET TRANSACTION READ ONLY` runs first, and
  the run ends with a rollback. A SELECT calling a function that uses an
  autonomous transaction could still write; a read-only database user is the
  real guarantee.
- **Output:** aligned text table, `NULL` for nulls, then rows printed, whether
  more were available, and time to execute and to fetch.
- **Errors:** print the ORA- message to stderr, exit code 1. Bad options exit 2.

## Build

- Maven, one class `JdbcQuery`, no libraries beyond the Oracle driver.
- Java 11 bytecode with `ojdbc11`. If the server has Java 8, use Java 8
  bytecode and `ojdbc8` instead.

## Testing

- Unit tests for options, parameter types, file splitting, the SELECT/WITH check
  and table output.
- One end-to-end test against an Oracle container if Docker is available.
  Otherwise the first real check is `select 1 from dual` on the server.

## Left to the builder

Method structure, column width limits, exact wording of messages.
