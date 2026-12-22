import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The interactive prompt: reads commands and queries until the user quits. */
class Shell {

    private static final int VALIDITY_CHECK_SECONDS = 5;

    private static final Pattern QUIT =
            Pattern.compile("!quit|(quit|exit)\\s*;?", Pattern.CASE_INSENSITIVE);

    private static final String TABLES =
            "select owner, object_name name, object_type type from all_objects"
            + " where owner = ? and object_type in ('TABLE', 'VIEW') order by object_name";

    private static final String SCHEMAS =
            "select o.owner, count(*) tables from all_objects o"
            + " join all_users u on u.username = o.owner"
            + " where u.oracle_maintained = 'N' and o.object_type in ('TABLE', 'VIEW')"
            + " group by o.owner order by o.owner";

    private static final String HELP = String.join(System.lineSeparator(),
            "  select ...;       run a query; it can span lines and ends with ;",
            "  !tables           list your tables and views",
            "  !tables <schema>  list the tables and views of another schema",
            "  !help             show this help",
            "  !quit             leave (also quit, exit or Ctrl-D)",
            "Ctrl-C cancels a running query. For ? values, use -e with --param instead.");

    /** Where the shell reads from. */
    interface Input extends AutoCloseable {

        /** Returns a whole command or query, "" if it was abandoned, or null at the end of input. */
        String readStatement();

        /** Returns null if the user gave up. */
        char[] readPassword();

        /** Sets what Ctrl-C does while a query is running. */
        void onInterrupt(Runnable action);

        @Override
        void close();
    }

    private final Connection connection;
    private final JdbcQuery.Options options;
    private final Input input;
    private final PrintStream out;
    private final PrintStream err;
    private final JdbcQuery.Cancellation cancellation = new JdbcQuery.Cancellation();

    Shell(Connection connection, JdbcQuery.Options options, Input input, PrintStream out, PrintStream err) {
        this.connection = connection;
        this.options = options;
        this.input = input;
        this.out = out;
        this.err = err;
    }

    /** Whether the text can run as it is, rather than needing more lines. */
    static boolean isComplete(String text) {
        String typed = text.strip();
        return typed.isEmpty() || typed.startsWith("!") || QUIT.matcher(typed).matches()
                || JdbcQuery.endsWithTerminator(text);
    }

    /** Runs until the user quits, and returns the exit code. */
    int run() throws SQLException {
        options.boxed = true;
        input.onInterrupt(cancellation::cancel);
        out.println("Connected as " + connection.getMetaData().getUserName() + ". Type !help for help.");
        while (true) {
            String typed = input.readStatement();
            if (typed == null || QUIT.matcher(typed.strip()).matches()) {
                return 0;
            }
            try {
                execute(typed.strip());
            } catch (JdbcQuery.UsageException e) {
                err.println(JdbcQuery.printable(e.getMessage()));
            } catch (SQLException e) {
                err.println(JdbcQuery.printable(String.valueOf(e.getMessage())));
                if (!connection.isValid(VALIDITY_CHECK_SECONDS)) {
                    err.println("Connection lost. Start again to reconnect.");
                    return 1;
                }
            }
        }
    }

    private void execute(String typed) throws SQLException {
        if (!typed.startsWith("!")) {
            for (String query : JdbcQuery.parseQueries(typed)) {
                runQuery(query, List.of(), options);
            }
            return;
        }
        String[] words = typed.split("\\s+", 2);
        if (words[0].equalsIgnoreCase("!tables")) {
            listTables(words.length == 1 ? connection.getSchema() : toSchemaName(words[1]));
        } else if (typed.equalsIgnoreCase("!help")) {
            out.println(HELP);
        } else {
            throw new JdbcQuery.UsageException("Unknown command: " + typed + ". Type !help for help.");
        }
    }

    /** Applies Oracle's rule: names are upper case unless quoted. */
    private static String toSchemaName(String typed) {
        String name = typed.replaceAll("\\s*;$", "");
        boolean quoted = name.length() > 2 && name.startsWith("\"") && name.endsWith("\"");
        return quoted ? name.substring(1, name.length() - 1) : name.toUpperCase(Locale.ROOT);
    }

    private void listTables(String schema) throws SQLException {
        JdbcQuery.Options allRows = new JdbcQuery.Options();
        allRows.boxed = true;
        allRows.maxRows = 0;
        allRows.timeoutSeconds = options.timeoutSeconds;
        if (hasTables(schema)) {
            runQuery(TABLES, List.of(schema), allRows);
        } else {
            out.println("No tables or views you can read in " + schema + ". Other schemas:");
            runQuery(SCHEMAS, List.of(), allRows);
        }
    }

    private boolean hasTables(String schema) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(TABLES)) {
            statement.setQueryTimeout(options.timeoutSeconds);
            statement.setString(1, schema);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private void runQuery(String sql, List<Object> params, JdbcQuery.Options queryOptions)
            throws SQLException {
        JdbcQuery.runReadOnly(connection, List.of(sql), params, queryOptions, cancellation, out);
    }
}
