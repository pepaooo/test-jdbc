import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
        "-e|select 1|-f|q.sql", "-e|select 1|--nope", "-e", "-e|select 1|--param",
        "-e|select 1|--max-rows|-1", "-e|select 1|--max-rows|x", "-e|select 1|--timeout|-1"
    })
    void rejectsBadUsage(String args) {
        assertThrows(JdbcQuery.UsageException.class, () -> parse(args.split("\\|")));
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

    private static final Map<String, String> UNREACHABLE = Map.of(
            "DB_URL", "jdbc:oracle:thin:@//127.0.0.1:1/x", "DB_USER", "scott", "DB_PASSWORD", "s3cret-pw");

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(Map<String, String> env, String... args) {
        return JdbcQuery.run(args, env, () -> null, new PrintStream(out), new PrintStream(err),
                () -> null);
    }

    private void assertErrContains(String text) {
        assertTrue(err.toString().contains(text), err.toString());
    }

    @Test
    void usageErrorsExit2() {
        assertEquals(2, run(UNREACHABLE));
        assertErrContains("Usage:");
    }

    @Test
    void missingConnectionSettingsExit2() {
        assertEquals(2, run(Map.of("DB_USER", "u", "DB_PASSWORD", "p"), "-e", "select 1 from dual"));
        assertErrContains("DB_URL");
        err.reset();
        assertEquals(2, run(Map.of("DB_URL", "jdbc:x", "DB_PASSWORD", "p"), "-e", "select 1 from dual"));
        assertErrContains("DB_USER");
    }

    @Test
    void missingPasswordExit2() {
        assertEquals(2, run(Map.of("DB_URL", "jdbc:x", "DB_USER", "u"), "-e", "select 1 from dual"));
        assertErrContains("DB_PASSWORD");
    }

    @Test
    void rejectsNonQueryBeforeConnecting() throws IOException {
        Path file = Files.writeString(dir.resolve("q.sql"), "select 1 from dual;\ndelete from t;\n");
        assertEquals(2, run(UNREACHABLE, "-f", file.toString()));
        assertErrContains("Only SELECT");
    }

    @Test
    void rejectsParamsWithSeveralQueries() {
        assertEquals(2, run(UNREACHABLE, "-e", "select 1 from dual;\nselect ? from dual", "--param", "a"));
        assertErrContains("--param");
    }

    @Test
    void emptyOrMissingFileExit2() throws IOException {
        Path empty = Files.writeString(dir.resolve("empty.sql"), "\n");
        assertEquals(2, run(UNREACHABLE, "-f", empty.toString()));
        assertErrContains("empty.sql");
        assertEquals(2, run(UNREACHABLE, "-f", dir.resolve("missing.sql").toString()));
        assertErrContains("missing.sql");
    }

    @Test
    void unreachableDatabaseExit1() {
        assertTimeout(Duration.ofSeconds(30),
                () -> assertEquals(1, run(UNREACHABLE, "-e", "select 1 from dual")));
        assertErrContains("ORA-");
        assertFalse((out.toString() + err).contains("s3cret-pw"));
    }

    @Test
    void silentServerExit1() throws IOException {
        try (ServerSocket server = new ServerSocket(0)) {
            Map<String, String> env = Map.of("DB_USER", "u", "DB_PASSWORD", "p",
                    "DB_URL", "jdbc:oracle:thin:@//127.0.0.1:" + server.getLocalPort() + "/x");
            assertEquals(1, assertTimeoutPreemptively(Duration.ofSeconds(25),
                    () -> run(env, "-e", "select 1 from dual")));
        }
    }

    @Test
    void rejectsInlinePlSql() {
        assertFalse(JdbcQuery.isQuery("with function f return number is begin return 1; end; select f from dual"));
        assertFalse(JdbcQuery.isQuery("WITH /* c */ procedure p is begin null; end; select 1 from dual"));
        assertTrue(JdbcQuery.isQuery("with functions as (select 1 a from dual) select a from functions"));
    }

    @Test
    void removesControlCharacters() {
        String table = JdbcQuery.formatTable(List.of("C"), List.of(List.of("a\u001b[2Jb\u0007c\u009bd")));
        assertEquals("a [2Jb c d", table.split(System.lineSeparator())[2]);
        assertEquals(2, run(UNREACHABLE, "-e", "delete \u001b[2J"));
        assertFalse(err.toString().contains("\u001b"));
    }

    @Test
    void rollbackFailureDoesNotHideTheCause() {
        Connection broken = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("setAutoCommit")) {
                        return null;
                    }
                    throw new SQLException(method.getName().equals("rollback") ? "closed" : "real cause");
                });
        SQLException e = assertThrows(SQLException.class, () -> JdbcQuery.runReadOnly(broken,
                List.of("select 1 from dual"), List.of(), new JdbcQuery.Options(), new PrintStream(out)));
        assertEquals("real cause", e.getMessage());
    }

    @Test
    void rejectsArgumentsDamagedByTheLocale() {
        assertEquals(2, run(UNREACHABLE, "-e", "select '\ufffd' from dual"));
        assertErrContains("LC_ALL");
    }

    @Test
    void printsUtf8WithoutALocale() throws Exception {
        Path file = Files.writeString(dir.resolve("q.sql"), "d\u00e9lete");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), "JdbcQuery", "-f", file.toString());
        builder.environment().put("LC_ALL", "C");
        Process process = builder.redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(2, process.waitFor());
        assertTrue(output.contains("d\u00e9lete"), output);
    }

    @Test
    void formatsBoxedTable() {
        String table = JdbcQuery.formatBoxed(List.of("ID", "NAME"),
                List.of(List.of("1", "Anna"), Arrays.asList("200", null)));
        assertEquals(String.join(System.lineSeparator(),
                "+-----+------+",
                "| ID  | NAME |",
                "+-----+------+",
                "| 1   | Anna |",
                "| 200 | NULL |",
                "+-----+------+", ""), table);
    }

    @Test
    void findsTerminator() {
        assertTrue(JdbcQuery.endsWithTerminator("select 1;"));
        assertTrue(JdbcQuery.endsWithTerminator("select 1\nfrom dual; "));
        for (String text : List.of("select 1", "select 1 -- a;", "select 'a;", "select 1; select 2", "")) {
            assertFalse(JdbcQuery.endsWithTerminator(text), text);
        }
    }

    @Test
    void paramNeedsAQuery() {
        assertEquals(2, run(UNREACHABLE, "--param", "a"));
        assertErrContains("--param");
        assertErrContains("-e");
    }

    @Test
    void optionsAloneOpenThePrompt() {
        JdbcQuery.Options options = parse("--max-rows", "5");
        assertNull(options.sql);
        assertNull(options.file);
        assertEquals(5, options.maxRows);
    }

    @Test
    void noTerminalExit2() {
        assertEquals(2, run(UNREACHABLE));
        assertErrContains("terminal");
        assertErrContains("Usage:");
    }
}
