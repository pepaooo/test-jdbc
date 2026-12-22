# test-jdbc

Runs read-only queries against an Oracle database from the command line. It
builds into one jar, driver included, that you can copy to a server that has
database access. The server needs Java 11 or newer.

## Build and copy

```bash
mvn package
scp target/jdbc-query.jar user@server:
```

`mvn verify` also runs the tests against a real Oracle container, and needs Docker.

## Run

```bash
export DB_URL='jdbc:oracle:thin:@//dbhost:1521/service'
export DB_USER='user'
java -jar jdbc-query.jar -e 'select * from emp where id = ?' --param int:42
java -jar jdbc-query.jar -f queries.sql
```

Keep the single quotes around `-e`, or the shell changes names like `v$session`.
For SQL that contains quotes itself, `-f` is easier.

You are prompted for the password. To run without a terminal, set `DB_PASSWORD`.

| Option | Meaning |
|---|---|
| `-e <sql>` / `-f <file>` | What to run; exactly one is required |
| `--param <value>` | Value for the next `?`, repeatable, only with a single query |
| `--max-rows <n>` | Rows to print per query; default 100, 0 for all |
| `--timeout <sec>` | Time limit per query, fetching included; default 60, 0 for none |

Parameters are sent as text unless you add a prefix: `int:42`, `dec:1.50`,
`date:2026-01-31`, or `str:` for text that starts with one of the others. Use the
column's type, since a wrong one can change Oracle's execution plan.

In a file, each query ends with `;` at the end of a line. Queries run in order
and stop at the first error. Files must be UTF-8.

Exit codes: 0 success, 1 database error, 2 wrong usage or settings.

## Good to know

- Only `SELECT` and `WITH` queries are accepted, in a read-only transaction. A
  query calling a function with an autonomous transaction could still write, so
  use a read-only database user where you can.
- `select seq.nextval` advances the sequence, even in a read-only transaction.
- XML, object, collection, cursor and BLOB columns print only their type, such as
  `<SYS.XMLTYPE>`. Use `xmlserialize(content col as clob)` to see XML.
- If the tool says the locale cannot represent your query, run
  `export LC_ALL=C.UTF-8` first. Do the same if `DB_PASSWORD` has accented characters.
- `--max-rows 0` keeps every row in memory before printing.
- Values over 100 characters are cut in the output.
- `ORA-01466` means a table was created or altered moments ago. Try again shortly.
