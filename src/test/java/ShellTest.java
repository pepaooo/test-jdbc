import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jline.terminal.impl.DumbTerminal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShellTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "!tables", " !quit", "quit", "EXIT;", "select 1;", "select 1\nfrom dual;"})
    void knowsWhenInputIsComplete(String text) {
        assertTrue(Shell.isComplete(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"select 1", "select 1\nfrom dual", "select 'a;", "quite"})
    void waitsForTheRest(String text) {
        assertFalse(Shell.isComplete(text));
    }

    @Test
    void choosesATerminalType() {
        assertEquals("xterm", JlineInput.terminalType("xterm"));
        assertEquals("xterm", JlineInput.terminalType(null));
        assertEquals("xterm", JlineInput.terminalType(""));
        assertEquals("xterm", JlineInput.terminalType("no-such-terminal"));
        // JLine would show the password there.
        assertNull(JlineInput.terminalType("dumb"));
    }

    /** Ctrl-X Ctrl-E would write the text to a temporary file to open an editor. */
    @Test
    void editorShortcutIsOff() throws IOException {
        ByteArrayOutputStream screen = new ByteArrayOutputStream();
        String editor = "\u0018\u0005";
        ByteArrayInputStream keys = new ByteArrayInputStream(
                ("pw" + editor + "\r!help" + editor + "\r").getBytes(StandardCharsets.UTF_8));
        PrintStream realErr = System.err;
        System.setErr(new PrintStream(screen));
        try (JlineInput input = new JlineInput(
                new DumbTerminal("test", "xterm", keys, screen, StandardCharsets.UTF_8))) {
            assertEquals("pw", new String(input.readPassword()));
            assertEquals("!help", input.readStatement());
        } finally {
            System.setErr(realErr);
        }
        assertFalse(screen.toString().contains("Nano"), screen.toString());
    }

    @Test
    void givingUpOnThePasswordIsQuiet() {
        Shell.Input input = new Shell.Input() {
            @Override
            public String readStatement() {
                return null;
            }

            @Override
            public char[] readPassword() {
                return null;
            }

            @Override
            public void onInterrupt(Runnable action) {
            }

            @Override
            public void close() {
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = JdbcQuery.run(new String[0], Map.of("DB_URL", "jdbc:x", "DB_USER", "u"),
                () -> null, System.out, new PrintStream(err), () -> input);
        assertEquals(130, exit);
        assertEquals("", err.toString());
    }
}
