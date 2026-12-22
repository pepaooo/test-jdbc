import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.jline.reader.EOFError;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.ParsedLine;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.DefaultParser;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.InfoCmp;

/** Reads from the terminal with line editing and an in-memory history. */
class JlineInput implements Shell.Input {

    private static final String DEFAULT_TYPE = "xterm";

    /** Keeps asking for lines until the statement is complete, so history holds it whole. */
    private static class StatementParser extends DefaultParser {
        @Override
        public ParsedLine parse(String line, int cursor, ParseContext context) {
            if (context == ParseContext.ACCEPT_LINE && !Shell.isComplete(line)) {
                throw new EOFError(-1, -1, "Statement does not end with ;");
            }
            return super.parse(line, cursor, context);
        }
    }

    private final Terminal terminal;
    private final LineReader reader;

    JlineInput(Terminal terminal) {
        this.terminal = terminal;
        this.reader = LineReaderBuilder.builder()
                .terminal(terminal)
                .parser(new StatementParser())
                .variable(LineReader.SECONDARY_PROMPT_PATTERN, "  -> ")
                // Otherwise "!tables" would be taken as a history lookup.
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .option(LineReader.Option.INSERT_TAB, true)
                .build();
        disableEditor(reader);
    }

    /** Ctrl-X Ctrl-E would write the typed text, even a password, to a temporary file. */
    private static void disableEditor(LineReader reader) {
        reader.getWidgets().put(LineReader.EDIT_AND_EXECUTE_COMMAND, () -> true);
    }

    /** Returns null if there is no usable terminal. */
    static Shell.Input open() {
        String type = terminalType(System.getenv("TERM"));
        if (type == null) {
            return null;
        }
        try {
            // "exec" uses the system's stty, so no native code is unpacked into /tmp.
            Terminal terminal = TerminalBuilder.builder()
                    .system(true)
                    .provider("exec")
                    .type(type)
                    .dumb(false)
                    .encoding(StandardCharsets.UTF_8)
                    .build();
            if (terminal.getWidth() == 0) {
                // Without a size, nothing would be drawn.
                terminal.setSize(new Size(80, 24));
            }
            return new JlineInput(terminal);
        } catch (IOException | IllegalStateException e) {
            return null;
        }
    }

    /**
     * Returns the terminal type to use: xterm when the given one is missing or unknown here, as
     * nearly all terminals follow it, or null for dumb terminals, which would show the password.
     */
    static String terminalType(String term) {
        if (Terminal.TYPE_DUMB.equals(term) || Terminal.TYPE_DUMB_COLOR.equals(term)) {
            return null;
        }
        if (term == null || term.isBlank()) {
            return DEFAULT_TYPE;
        }
        try {
            InfoCmp.getInfoCmp(term);
            return term;
        } catch (IOException e) {
            return DEFAULT_TYPE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return DEFAULT_TYPE;
        }
    }

    @Override
    public String readStatement() {
        try {
            return reader.readLine("sql> ");
        } catch (UserInterruptException e) {
            return "";
        } catch (EndOfFileException e) {
            return null;
        }
    }

    @Override
    public char[] readPassword() {
        // A reader of its own, so the password cannot reach the history.
        LineReader passwordReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        disableEditor(passwordReader);
        try {
            return passwordReader.readLine("Password: ", (char) 0).toCharArray();
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }

    @Override
    public void onInterrupt(Runnable action) {
        terminal.handle(Terminal.Signal.INT, signal -> action.run());
    }

    @Override
    public void close() {
        try {
            terminal.close();
        } catch (IOException e) {
            // leaving anyway
        }
    }
}
