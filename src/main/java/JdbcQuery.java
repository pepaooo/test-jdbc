import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Timer;
import java.util.TimerTask;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import oracle.jdbc.OracleTypes;

/** Runs read-only queries against an Oracle database from the command line. */
public class JdbcQuery {

    private static final int MAX_CELL_WIDTH = 100;

    private static final int CONNECT_TIMEOUT_SECONDS = 15;

    /** How long the server may take to confirm that a query was stopped. */
    private static final int STOP_GRACE_SECONDS = 10;

    /** What shells report for a program ended with Ctrl-C. */
    private static final int EXIT_ABANDONED = 130;

    /** What Java leaves in an argument it could not decode with the server's locale. */
    private static final char UNDECODABLE = '\ufffd';

    private static final String USAGE = String.join(System.lineSeparator(),
            "Usage: java -jar jdbc-query.jar [-e <sql> | -f <file>] [options]",
            "Without -e or -f, opens a prompt.",
            "  -e <sql>          query to run",
            "  -f <file>         file of queries, each ending with ; at the end of a line",
            "  --param <value>   value for the next ?, repeatable; prefix with int:, dec:,",
            "                    date: (yyyy-mm-dd) or str: to set the type",
            "  --max-rows <n>    rows to print per query, 0 for all (default 100)",
            "  --timeout <sec>   query timeout, 0 for none (default 60)",
            "Environment: DB_URL, DB_USER, DB_PASSWORD (prompted for if unset)");

    private static final Pattern QUERY_START =
            Pattern.compile("(SELECT|WITH)\\b.*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern INLINE_PLSQL =
            Pattern.compile("(FUNCTION|PROCEDURE)\\b.*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** The command line or configuration is wrong; nothing was sent to the database. */
    static class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    /** The user gave up at the password prompt. */
    private static class AbandonedException extends RuntimeException {
    }

    static class Options {
        String sql;
        Path file;
        List<String> params = new ArrayList<>();
        int maxRows = 100;
        int timeoutSeconds = 60;
        boolean boxed;
        boolean printEmpty = true;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), JdbcQuery::promptForPassword,
                utf8Stream(FileDescriptor.out), utf8Stream(FileDescriptor.err), JlineInput::open));
    }

    /** Servers often have no locale set, which would turn accented text into question marks. */
    private static PrintStream utf8Stream(FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), true, StandardCharsets.UTF_8);
    }

    private static char[] promptForPassword() {
        Console console = System.console();
        return console == null ? null : console.readPassword("Password: ");
    }

    /** Runs the tool and returns its exit code. Both suppliers return null if there is no terminal. */
    static int run(String[] args, Map<String, String> env, Supplier<char[]> passwordPrompt,
            PrintStream out, PrintStream err, Supplier<Shell.Input> terminal) {
        try {
            for (String arg : args) {
                if (arg.indexOf(UNDECODABLE) >= 0) {
                    throw new UsageException("The server's locale cannot represent: " + arg
                            + System.lineSeparator() + "Run: export LC_ALL=C.UTF-8");
                }
            }
            Options options = parseArgs(args);
            if (options.sql == null && options.file == null) {
                return runShell(options, env, out, err, terminal);
            }
            List<String> statements = readStatements(options);
            List<Object> params = new ArrayList<>();
            for (String raw : options.params) {
                params.add(parseParam(raw));
            }
            try (Connection connection = connect(env, passwordPrompt, options)) {
                runReadOnly(connection, statements, params, options, out);
            }
            return 0;
        } catch (UsageException e) {
            err.println(printable(e.getMessage()));
            err.println(USAGE);
            return 2;
        } catch (AbandonedException e) {
            return EXIT_ABANDONED;
        } catch (SQLException e) {
            err.println(printable(String.valueOf(e.getMessage())));
            return 1;
        }
    }

    private static int runShell(Options options, Map<String, String> env, PrintStream out,
            PrintStream err, Supplier<Shell.Input> terminal) throws SQLException {
        try (Shell.Input input = terminal.get()) {
            if (input == null) {
                throw new UsageException("The prompt needs a full terminal. If you are in one,"
                        + " run: export TERM=xterm. Otherwise use -e or -f");
            }
            Supplier<char[]> passwordPrompt = () -> {
                char[] typed = input.readPassword();
                if (typed == null) {
                    throw new AbandonedException();
                }
                return typed;
            };
            Runnable forceQuit = () -> {
                input.close();
                Runtime.getRuntime().halt(1);
            };
            try (Connection connection = connect(env, passwordPrompt, options)) {
                return new Shell(connection, options, input, out, err, forceQuit).run();
            }
        }
    }

    private static Connection connect(Map<String, String> env, Supplier<char[]> passwordPrompt,
            Options options) throws SQLException {
        String url = requireSetting(env, "DB_URL");
        Properties properties = new Properties();
        properties.setProperty("user", requireSetting(env, "DB_USER"));
        properties.setProperty("password", readPassword(env, passwordPrompt));
        properties.setProperty("oracle.net.CONNECT_TIMEOUT", String.valueOf(CONNECT_TIMEOUT_SECONDS * 1000));
        // Covers a server that accepts the connection but never answers.
        properties.setProperty("oracle.jdbc.loginTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));
        Connection connection = DriverManager.getConnection(url, properties);
        if (options.timeoutSeconds > 0) {
            // Stopping a query needs an answer from the server, which a dropped link never gives.
            connection.setNetworkTimeout(Runnable::run,
                    (int) Math.min(Integer.MAX_VALUE, (options.timeoutSeconds + STOP_GRACE_SECONDS) * 1000L));
        }
        return connection;
    }

    /** Removes control characters, which could drive the terminal, but keeps line breaks. */
    static String printable(String message) {
        return message.replaceAll("[\\p{Cntrl}\\x{80}-\\x{9f}&&[^\\r\\n]]", " ");
    }

    private static List<String> readStatements(Options options) {
        String text = options.sql;
        String source = "-e";
        if (options.file != null) {
            source = options.file.toString();
            try {
                text = Files.readString(options.file);
            } catch (IOException e) {
                throw new UsageException("Cannot read " + source + " as UTF-8 text: " + e);
            }
        }
        List<String> statements = parseQueries(text);
        if (statements.isEmpty()) {
            throw new UsageException("No query found in " + source);
        }
        if (statements.size() > 1 && !options.params.isEmpty()) {
            throw new UsageException("--param works only with a single query");
        }
        return statements;
    }

    /** Splits the text into statements, and refuses it all if any is not a query. */
    static List<String> parseQueries(String text) {
        List<String> statements = splitStatements(text);
        for (String statement : statements) {
            if (!isQuery(statement)) {
                throw new UsageException("Only SELECT and WITH queries are allowed, without inline PL/SQL: "
                        + statement.lines().findFirst().orElse(""));
            }
        }
        return statements;
    }

    private static String requireSetting(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new UsageException("Set the " + name + " environment variable");
        }
        return value;
    }

    private static String readPassword(Map<String, String> env, Supplier<char[]> passwordPrompt) {
        String password = env.get("DB_PASSWORD");
        if (password != null) {
            return password;
        }
        char[] typed = passwordPrompt.get();
        if (typed == null) {
            throw new UsageException("Set DB_PASSWORD, or run from a terminal to be prompted for it");
        }
        return new String(typed);
    }

    static void runReadOnly(Connection connection, List<String> statements,
            List<Object> params, Options options, PrintStream out) throws SQLException {
        runReadOnly(connection, statements, params, options, new Cancellation(), out);
    }

    /** Returns the number of rows printed. */
    static int runReadOnly(Connection connection, List<String> statements, List<Object> params,
            Options options, Cancellation cancellation, PrintStream out) throws SQLException {
        int rows = 0;
        connection.setAutoCommit(false);
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION READ ONLY");
            }
            for (int i = 0; i < statements.size(); i++) {
                String label = statements.size() == 1 ? "" : "Query " + (i + 1);
                if (!label.isEmpty()) {
                    out.println(label);
                }
                try {
                    rows += runQuery(connection, statements.get(i), params, options, cancellation, out);
                } catch (SQLException e) {
                    throw label.isEmpty() ? e : new SQLException(label + ": " + e.getMessage(), e);
                }
            }
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                e.addSuppressed(rollbackFailure);
            }
            throw e;
        }
        // Oracle commits on close, so end the transaction explicitly.
        connection.rollback();
        return rows;
    }

    /** Lets another thread stop the running query. Does nothing when no query is running. */
    static class Cancellation {
        private Statement running;
        private boolean cancelled;

        private synchronized void start(Statement statement) {
            running = statement;
            cancelled = false;
        }

        private synchronized void finish() {
            running = null;
        }

        private synchronized boolean isCancelled() {
            return cancelled;
        }

        synchronized void cancel() {
            if (running != null) {
                cancelled = true;
                try {
                    running.cancel();
                } catch (SQLException e) {
                    // the query fails or finishes on its own
                }
            }
        }
    }

    /**
     * Cancels a statement that runs past its limit. The driver's own query timeout does not
     * cover fetching rows, so this one runs until closed. Repeats, as a cancel that arrives
     * between two calls to the server has no effect.
     */
    private static class Deadline implements AutoCloseable {
        private final Timer timer = new Timer("query-timeout", true);
        private boolean expired;
        private boolean closed;

        Deadline(Statement statement, int seconds) {
            if (seconds > 0) {
                timer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        expire(statement);
                    }
                }, seconds * 1000L, 500);
            }
        }

        private synchronized void expire(Statement statement) {
            if (!closed) {
                expired = true;
                try {
                    statement.cancel();
                } catch (SQLException e) {
                    // the query fails or finishes on its own
                }
            }
        }

        synchronized boolean isExpired() {
            return expired;
        }

        @Override
        public synchronized void close() {
            closed = true;
            timer.cancel();
        }
    }

    private static int runQuery(Connection connection, String sql, List<Object> params,
            Options options, Cancellation cancellation, PrintStream out) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
                Deadline deadline = new Deadline(statement, options.timeoutSeconds)) {
            cancellation.start(statement);
            try {
                return printResult(statement, params, options, deadline, cancellation, out);
            } catch (SQLException e) {
                if (cancellation.isCancelled()) {
                    throw new SQLException("Cancelled", e);
                }
                if (deadline.isExpired()) {
                    throw new SQLException("Stopped after " + options.timeoutSeconds
                            + " seconds; use --timeout to allow more", e);
                }
                throw e;
            } finally {
                cancellation.finish();
            }
        }
    }

    private static int printResult(PreparedStatement statement, List<Object> params,
            Options options, Deadline deadline, Cancellation cancellation, PrintStream out) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            statement.setObject(i + 1, params.get(i));
        }
        long start = System.nanoTime();
        try (ResultSet result = statement.executeQuery()) {
            long executed = System.nanoTime();
            ResultSetMetaData metaData = result.getMetaData();
            List<String> headers = new ArrayList<>();
            for (int i = 1; i <= metaData.getColumnCount(); i++) {
                headers.add(metaData.getColumnLabel(i));
            }
            List<List<String>> rows = new ArrayList<>();
            boolean more = false;
            while (!more && result.next()) {
                if (deadline.isExpired() || cancellation.isCancelled()) {
                    throw new SQLException("Stopped while fetching rows");
                }
                if (options.maxRows > 0 && rows.size() == options.maxRows) {
                    more = true;
                } else {
                    rows.add(readRow(result, metaData));
                }
            }
            long fetched = System.nanoTime();
            if (rows.isEmpty() && !options.printEmpty) {
                return 0;
            }
            for (String line : format(headers, rows, options.boxed)) {
                if (cancellation.isCancelled()) {
                    throw new SQLException("Stopped while printing");
                }
                out.println(line);
            }
            out.printf("%d %s, execute %d ms, fetch %d ms%s%n%n",
                    rows.size(), rows.size() == 1 ? "row" : "rows",
                    (executed - start) / 1_000_000, (fetched - executed) / 1_000_000,
                    more ? ", more available" : "");
            return rows.size();
        }
    }

    private static List<String> readRow(ResultSet result, ResultSetMetaData metaData)
            throws SQLException {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
            if (hasTextForm(metaData.getColumnType(i))) {
                row.add(result.getString(i));
            } else {
                row.add(isNull(result, i) ? null : "<" + metaData.getColumnTypeName(i) + ">");
            }
        }
        return row;
    }

    private static boolean hasTextForm(int type) {
        switch (type) {
            case Types.BLOB:
            case Types.SQLXML:
            case Types.STRUCT:
            case Types.ARRAY:
            case Types.REF:
            case Types.REF_CURSOR:
            case OracleTypes.CURSOR:
            case OracleTypes.OPAQUE:
            case OracleTypes.BFILE:
                return false;
            default:
                return true;
        }
    }

    private static boolean isNull(ResultSet result, int column) throws SQLException {
        try {
            return result.getObject(column) == null;
        } catch (LinkageError e) {
            // A value is there, but reading XML needs Oracle libraries that are not bundled.
            return false;
        }
    }

    static Options parseArgs(String[] args) {
        Options options = new Options();
        for (int i = 0; i < args.length; i += 2) {
            String name = args[i];
            if (!List.of("-e", "-f", "--param", "--max-rows", "--timeout").contains(name)) {
                throw new UsageException("Unknown option: " + name);
            }
            if (i + 1 == args.length) {
                throw new UsageException("Missing value for " + name);
            }
            String value = args[i + 1];
            switch (name) {
                case "-e":
                    options.sql = value;
                    break;
                case "-f":
                    options.file = Path.of(value);
                    break;
                case "--param":
                    options.params.add(value);
                    break;
                case "--max-rows":
                    options.maxRows = parseCount(name, value);
                    break;
                default:
                    options.timeoutSeconds = parseCount(name, value);
            }
        }
        if (options.sql != null && options.file != null) {
            throw new UsageException("Give either -e or -f, not both");
        }
        if (options.sql == null && options.file == null && !options.params.isEmpty()) {
            throw new UsageException("--param needs a query given with -e or -f");
        }
        return options;
    }

    private static int parseCount(String name, String value) {
        try {
            int count = Integer.parseInt(value);
            if (count >= 0) {
                return count;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new UsageException(name + " needs a whole number, 0 or more: " + value);
    }

    /** Converts a --param value, using its type prefix if it has one. */
    static Object parseParam(String raw) {
        int colon = raw.indexOf(':');
        String type = raw.substring(0, Math.max(colon, 0));
        String value = raw.substring(colon + 1);
        try {
            switch (type) {
                case "str":
                    return value;
                case "int":
                    return Long.valueOf(value);
                case "dec":
                    return new BigDecimal(value);
                case "date":
                    return Date.valueOf(LocalDate.parse(value));
                default:
                    return raw;
            }
        } catch (NumberFormatException | DateTimeException e) {
            throw new UsageException("Invalid parameter: " + raw);
        }
    }

    /**
     * Splits on each ';' that ends a line, ignoring those inside quotes and comments.
     * Parts holding only whitespace and comments are dropped.
     */
    static List<String> splitStatements(String text) {
        List<String> statements = new ArrayList<>();
        int start = 0;
        for (int terminator : findTerminators(text)) {
            addStatement(statements, text.substring(start, terminator));
            start = terminator + 1;
        }
        addStatement(statements, text.substring(start));
        return statements;
    }

    /** Whether the text ends with the ';' of a finished statement. */
    static boolean endsWithTerminator(String text) {
        List<Integer> terminators = findTerminators(text);
        return !terminators.isEmpty()
                && text.substring(terminators.get(terminators.size() - 1) + 1).isBlank();
    }

    private static List<Integer> findTerminators(String text) {
        List<Integer> terminators = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\'' || c == '"') {
                i = endOf(text, String.valueOf(c), i + 1);
            } else if (text.startsWith("--", i)) {
                i = endOf(text, "\n", i + 2);
            } else if (text.startsWith("/*", i)) {
                i = endOf(text, "*/", i + 2);
            } else {
                if (c == ';' && endsLine(text, i + 1)) {
                    terminators.add(i);
                }
                i++;
            }
        }
        return terminators;
    }

    /** Position just after the next occurrence of token, or the end of the text. */
    private static int endOf(String text, String token, int from) {
        int found = text.indexOf(token, from);
        return found < 0 ? text.length() : found + token.length();
    }

    private static boolean endsLine(String text, int from) {
        return text.substring(from, endOf(text, "\n", from)).isBlank();
    }

    private static void addStatement(List<String> statements, String part) {
        if (!skipBlanksAndComments(part).isEmpty()) {
            statements.add(part.strip());
        }
    }

    private static String skipBlanksAndComments(String sql) {
        String rest = sql.stripLeading();
        while (rest.startsWith("--") || rest.startsWith("/*")) {
            rest = rest.substring(endOf(rest, rest.startsWith("--") ? "\n" : "*/", 2)).stripLeading();
        }
        return rest;
    }

    static boolean isQuery(String sql) {
        String query = skipBlanksAndComments(sql);
        if (!QUERY_START.matcher(query).matches()) {
            return false;
        }
        // WITH FUNCTION and WITH PROCEDURE run inline PL/SQL, which can change data.
        boolean isWith = query.regionMatches(true, 0, "WITH", 0, 4);
        return !isWith || !INLINE_PLSQL.matcher(skipBlanksAndComments(query.substring(4))).matches();
    }

    static String formatTable(List<String> headers, List<List<String>> rows) {
        return joinLines(format(headers, rows, false));
    }

    static String formatBoxed(List<String> headers, List<List<String>> rows) {
        return joinLines(format(headers, rows, true));
    }

    private static String joinLines(List<String> lines) {
        return String.join(System.lineSeparator(), lines) + System.lineSeparator();
    }

    private static List<String> format(List<String> headers, List<List<String>> rows, boolean boxed) {
        List<List<String>> lines = new ArrayList<>();
        lines.add(toCells(headers));
        for (List<String> row : rows) {
            lines.add(toCells(row));
        }
        int[] widths = new int[headers.size()];
        for (List<String> line : lines) {
            for (int i = 0; i < widths.length; i++) {
                widths[i] = Math.max(widths[i], line.get(i).length());
            }
        }
        List<String> dashes = new ArrayList<>();
        for (int width : widths) {
            dashes.add("-".repeat(width));
        }
        String divider = boxed ? "+-" + String.join("-+-", dashes) + "-+" : String.join("  ", dashes);

        List<String> table = new ArrayList<>();
        for (List<String> line : lines) {
            List<String> padded = new ArrayList<>();
            for (int i = 0; i < widths.length; i++) {
                padded.add(line.get(i) + " ".repeat(widths[i] - line.get(i).length()));
            }
            table.add(boxed ? "| " + String.join(" | ", padded) + " |"
                    : String.join("  ", padded).stripTrailing());
        }
        table.add(1, divider);
        if (boxed) {
            table.add(0, divider);
            table.add(divider);
        }
        return table;
    }

    private static List<String> toCells(List<String> values) {
        List<String> cells = new ArrayList<>();
        for (String value : values) {
            String cell = value == null ? "NULL" : value.replaceAll("\\r\\n|[\\p{Cntrl}\\x{80}-\\x{9f}]", " ");
            cells.add(cell.length() > MAX_CELL_WIDTH
                    ? cell.substring(0, MAX_CELL_WIDTH - 3) + "..." : cell);
        }
        return cells;
    }
}
