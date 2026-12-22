import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
