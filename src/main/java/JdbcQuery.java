import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Date;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Runs read-only queries against an Oracle database from the command line. */
public class JdbcQuery {

    private static final int MAX_CELL_WIDTH = 100;

    private static final Pattern QUERY_START =
            Pattern.compile("(SELECT|WITH)\\b.*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** The command line or configuration is wrong; nothing was sent to the database. */
    static class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    static class Options {
        String sql;
        Path file;
        List<String> params = new ArrayList<>();
        int maxRows = 100;
        int timeoutSeconds = 60;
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
        if ((options.sql == null) == (options.file == null)) {
            throw new UsageException("Give either -e or -f");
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
                    addStatement(statements, text.substring(start, i));
                    start = i + 1;
                }
                i++;
            }
        }
        addStatement(statements, text.substring(start));
        return statements;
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
        return QUERY_START.matcher(skipBlanksAndComments(sql)).matches();
    }

    static String formatTable(List<String> headers, List<List<String>> rows) {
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
        lines.add(1, dashes);

        StringBuilder table = new StringBuilder();
        for (List<String> line : lines) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < widths.length; i++) {
                text.append(line.get(i)).append(" ".repeat(widths[i] - line.get(i).length() + 2));
            }
            table.append(text.toString().stripTrailing()).append(System.lineSeparator());
        }
        return table.toString();
    }

    private static List<String> toCells(List<String> values) {
        List<String> cells = new ArrayList<>();
        for (String value : values) {
            String cell = value == null ? "NULL" : value.replaceAll("\\r\\n|[\\r\\n\\t]", " ");
            cells.add(cell.length() > MAX_CELL_WIDTH
                    ? cell.substring(0, MAX_CELL_WIDTH - 3) + "..." : cell);
        }
        return cells;
    }
}
