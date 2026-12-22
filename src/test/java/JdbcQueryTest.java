import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JdbcQueryTest {

    private static JdbcQuery.Options parse(String... args) {
        return JdbcQuery.parseArgs(args);
    }

    @Test
    void parsesDefaults() {
        JdbcQuery.Options options = parse("-e", "select 1 from dual");
        assertEquals("select 1 from dual", options.sql);
        assertEquals(100, options.maxRows);
        assertEquals(60, options.timeoutSeconds);
        assertEquals(List.of(), options.params);
    }

    @Test
    void parsesAllOptions() {
        JdbcQuery.Options options = parse("-f", "q.sql", "--param", "int:1", "--param", "b",
                "--max-rows", "0", "--timeout", "5");
        assertEquals("q.sql", options.file.toString());
        assertEquals(List.of("int:1", "b"), options.params);
        assertEquals(0, options.maxRows);
        assertEquals(5, options.timeoutSeconds);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "-e|select 1|-f|q.sql", "-e|select 1|--nope", "-e", "-e|select 1|--param",
        "-e|select 1|--max-rows|-1", "-e|select 1|--max-rows|x", "-e|select 1|--timeout|-1"
    })
    void rejectsBadUsage(String args) {
        String[] split = args.isEmpty() ? new String[0] : args.split("\\|");
        assertThrows(JdbcQuery.UsageException.class, () -> parse(split));
    }

    @Test
    void parsesParams() {
        assertEquals("abc", JdbcQuery.parseParam("abc"));
        assertEquals("int:1", JdbcQuery.parseParam("str:int:1"));
        assertEquals(42L, JdbcQuery.parseParam("int:42"));
        assertEquals(new BigDecimal("1.50"), JdbcQuery.parseParam("dec:1.50"));
        assertEquals(Date.valueOf("2026-01-31"), JdbcQuery.parseParam("date:2026-01-31"));
        assertEquals("foo:1", JdbcQuery.parseParam("foo:1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"int:x", "dec:x", "date:31/01/2026"})
    void rejectsBadParams(String raw) {
        assertThrows(JdbcQuery.UsageException.class, () -> JdbcQuery.parseParam(raw));
    }

    @Test
    void splitsStatements() {
        assertEquals(List.of("select 1\nfrom dual", "select 2 from dual"),
                JdbcQuery.splitStatements("select 1\nfrom dual;\r\nselect 2 from dual"));
    }

    @Test
    void stripsTrailingSemicolon() {
        assertEquals(List.of("select 1 from dual"), JdbcQuery.splitStatements("select 1 from dual; "));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "select 1 -- note;\nfrom dual", "select /* a;\n */ 1 from dual", "select 'a;\nb' from dual"
    })
    void ignoresSemicolonInCommentsAndQuotes(String sql) {
        assertEquals(List.of(sql), JdbcQuery.splitStatements(sql));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-- end", "/* end */\n"})
    void dropsEmptyAndCommentOnlyParts(String text) {
        assertEquals(List.of(), JdbcQuery.splitStatements(text));
    }

    @Test
    void recognisesQueries() {
        assertTrue(JdbcQuery.isQuery("SELECT 1"));
        assertTrue(JdbcQuery.isQuery("with x as"));
        assertTrue(JdbcQuery.isQuery("-- c\n/* d */ select 1"));
        assertFalse(JdbcQuery.isQuery("delete from t"));
        assertFalse(JdbcQuery.isQuery("selected"));
        assertFalse(JdbcQuery.isQuery("begin null; end;"));
    }

    @Test
    void formatsTable() {
        String table = JdbcQuery.formatTable(List.of("ID", "NAME"),
                List.of(List.of("1", "Anna"), Arrays.asList("200", null)));
        assertEquals(String.join(System.lineSeparator(),
                "ID   NAME", "---  ----", "1    Anna", "200  NULL", ""), table);
    }

    @Test
    void keepsRowsOnOneLine() {
        String table = JdbcQuery.formatTable(List.of("C"),
                List.of(List.of("a\r\nb\nc"), List.of("x".repeat(101))));
        String[] lines = table.split(System.lineSeparator());
        assertEquals(4, lines.length);
        assertEquals("a b c", lines[2]);
        assertEquals("x".repeat(97) + "...", lines[3]);
    }
}
