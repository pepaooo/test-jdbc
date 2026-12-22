# Interactive prompt: design

Status: approved 2026-12-22

Adds to `2026-12-22-jdbc-query-design.md`, where an interactive shell was a
non-goal. Everything else there still applies.

## Why

On the server, the user wants to connect once, list the tables, run some
selects and quit, without starting the tool again for each query.

## Goals

- A prompt with line editing and up-arrow history, in the same single jar.
- List tables and views.
- The same protections as now: SELECT only, read-only transactions, time limit.

## Non-goals

- `!connect`, switching databases, databases other than Oracle.
- Tab completion, `?` parameters at the prompt (`-e` and `--param` have them).
- Any change to how `-e` and `-f` behave or print.

## Must not happen

- Changing data by accident.
- Writing the password or the queries to disk on the server.

## Approaches

1. **JLine prompt in our tool (chosen by the user).** Line editing and history,
   for one more library in the jar.
2. **Plain prompt in our tool.** No library, but no editing or history.
3. **SQLLine next to our jar.** Nothing to build, but no SELECT-only check.

## What it looks like

    $ java -jar jdbc-query.jar
    Password:
    Connected as SCOTT
    sql> !tables
    +-------+------+-------+
    | OWNER | NAME | TYPE  |
    +-------+------+-------+
    | SCOTT | EMP  | TABLE |
    +-------+------+-------+
    1 row, execute 9 ms, fetch 1 ms
    sql> select count(*) c
      -> from emp;
    +----+
    | C  |
    +----+
    | 14 |
    +----+
    1 row, execute 12 ms, fetch 1 ms
    sql> !quit

## Behaviour

Everything below is a proposal by Claude, not something the user specified.

- **Starting:** no `-e` or `-f`, in a terminal. `--max-rows` and `--timeout`
  still apply; `--param` is refused. Without a terminal, it prints the usage and
  exits 2, as now.
- **Queries:** end with `;` at the end of a line, as in files, and can span
  lines. Each runs in its own read-only transaction, so results are current.
- **Commands:** `!tables`, `!tables <schema>`, `!help`, `!quit`. No `;` needed.
- **`!tables`:** tables and views in your own schema, without the row limit. If
  there are none, as is common for read-only users, it lists the other
  non-system schemas holding tables you can read.
- **Errors:** printed, then the prompt returns. If the connection is lost, it
  says so and exits 1.
- **Ctrl-C:** clears the line being typed, or cancels the running query.
  **Ctrl-D:** quits.
- **History:** in memory only, gone when you quit.

## JLine

- Only `jline-reader` and `jline-terminal` 4.7.1 and what they require, not the
  full bundle. That leaves out its telnet server, file viewer and editor.
- Prefer the mode that uses the system's `stty` command over native code, so
  nothing is unpacked into `/tmp`, which some servers block. This is the first
  thing to prove when building; if it doesn't work, come back to the user.
- Runs on Java 11. Adds under 1 MB to the 7.4 MB jar.

## Testing

- Unit tests for commands, multi-line input and the boxed table.
- Container tests for `!tables`, fresh data between queries, and carrying on
  after an error.
- The final jar in a real terminal session on Java 11, including up arrow,
  Ctrl-C and the password prompt.

## Left to the builder

How the class is split, exact wording of messages.
