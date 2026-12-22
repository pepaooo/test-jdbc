import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.oracle.OracleContainer;

@Testcontainers(disabledWithoutDocker = true)
class JdbcQueryIT {

    @Container
    static final OracleContainer ORACLE = new OracleContainer("gvenzl/oracle-free:slim-faststart");

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeAll
    static void createTable() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                    ORACLE.getJdbcUrl(), ORACLE.getUsername(), ORACLE.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("create table t(id number, name varchar2(20))");
            statement.execute("insert into t values (1, 'a')");
            statement.execute("insert into t values (2, null)");
            statement.execute("insert into t values (3, 'c')");
            awaitReadableInReadOnlyTransaction(connection, statement);
        }
    }

    /** Oracle raises ORA-01466 when a read-only transaction reads a table created moments ago. */
    private static void awaitReadableInReadOnlyTransaction(Connection connection, Statement statement)
            throws Exception {
        connection.setAutoCommit(false);
        for (int attempt = 1; ; attempt++) {
            try {
                statement.execute("set transaction read only");
                statement.executeQuery("select id from t").close();
                return;
            } catch (SQLException e) {
                if (e.getErrorCode() != 1466 || attempt == 40) {
                    throw e;
                }
                Thread.sleep(250);
            } finally {
                connection.rollback();
            }
        }
    }

    private int run(String... args) {
        Map<String, String> env = Map.of("DB_URL", ORACLE.getJdbcUrl(),
                "DB_USER", ORACLE.getUsername(), "DB_PASSWORD", ORACLE.getPassword());
        return JdbcQuery.run(args, env, () -> null, new PrintStream(out), new PrintStream(err),
                () -> null);
    }

    private void assertPrints(String text, String... args) {
        assertEquals(0, run(args), err.toString());
        assertTrue(out.toString().contains(text), out.toString());
    }

    @Test
    void runsQueryWithParam() {
        assertPrints("1 row,", "-e", "select name from t where id = ?", "--param", "int:1");
        assertEquals("a", out.toString().split("\\R")[2]);
    }

    @Test
    void bindsDate() {
        assertPrints("2026-01-31", "-e", "select to_char(?, 'YYYY-MM-DD') d from dual",
                "--param", "date:2026-01-31");
    }

    @Test
    void printsNull() {
        assertPrints("NULL", "-e", "select name from t where id = 2");
    }

    @Test
    void limitsRows() {
        String sql = "select id from t order by id";
        assertPrints("2 rows,", "-e", sql, "--max-rows", "2");
        assertTrue(out.toString().contains("more available"), out.toString());
        for (String limit : new String[] {"3", "0"}) {
            out.reset();
            assertPrints("3 rows,", "-e", sql, "--max-rows", limit);
            assertFalse(out.toString().contains("more available"), out.toString());
        }
    }

    @Test
    void runsFileAndStopsAtError() throws IOException {
        Path file = Files.writeString(dir.resolve("q.sql"),
                "select 'first' a from dual;\nselect * from missing_table;\nselect 'third' a from dual;\n");
        assertEquals(1, run("-f", file.toString()));
        assertTrue(out.toString().contains("first"), out.toString());
        assertTrue(err.toString().contains("ORA-00942"), err.toString());
        assertFalse(out.toString().contains("third"), out.toString());
    }

    @Test
    void transactionIsReadOnly() {
        assertEquals(1, run("-e", "select id from t for update"));
        assertTrue(err.toString().contains("ORA-01456"), err.toString());
    }

    @Test
    void printsClob() {
        assertPrints("hello", "-e", "select to_clob('hello') c from dual");
    }

    @Test
    void printsBlobPlaceholder() {
        assertPrints("<BLOB>", "-e", "select to_blob(hextoraw('00ff')) b from dual");
    }

    @Test
    void printsPlaceholdersForTypesWithoutText() {
        assertPrints("XMLTYPE>", "-e", "select xmltype('<a/>') x, 'shown' s from dual");
        assertPrints("ODCINUMBERLIST>", "-e", "select sys.odcinumberlist(1, 2) l from dual");
        assertPrints("<", "-e", "select cursor(select 1 from dual) c from dual");
        out.reset();
        assertPrints("NULL", "-e", "select (select xmltype('<a/>') from dual where 1 = 0) x from dual");
    }

    @Test
    void timeoutStopsExecute() {
        assertTimesOut("select count(*) from all_objects a, all_objects b, all_objects c");
    }

    @Test
    void timeoutStopsFetch() {
        assertTimesOut("select level n from dual connect by level <= 100 union all "
                + "select count(*) from all_objects a, all_objects b, all_objects c");
    }

    private void assertTimesOut(String sql) {
        int exit = assertTimeoutPreemptively(Duration.ofSeconds(15),
                () -> run("-e", sql, "--max-rows", "0", "--timeout", "2"));
        assertEquals(1, exit);
        assertTrue(err.toString().contains("--timeout"), err.toString());
    }

    @Test
    void namesTheFailingQuery() {
        assertEquals(1, run("-e", "select 1 a from dual;\nselect * from missing_table"));
        assertTrue(out.toString().contains("Query 1"), out.toString());
        assertTrue(err.toString().contains("Query 2"), err.toString());
    }

    @Test
    void cancelStopsQuery() throws Exception {
        JdbcQuery.Cancellation cancellation = new JdbcQuery.Cancellation();
        JdbcQuery.Options options = new JdbcQuery.Options();
        PrintStream print = new PrintStream(out);
        try (Connection connection = DriverManager.getConnection(
                ORACLE.getJdbcUrl(), ORACLE.getUsername(), ORACLE.getPassword())) {
            Thread canceller = new Thread(() -> {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                cancellation.cancel();
            });
            canceller.start();
            SQLException e = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(SQLException.class, () -> JdbcQuery.runReadOnly(connection,
                            List.of("select count(*) from all_objects a, all_objects b, all_objects c"),
                            List.of(), options, cancellation, print)));
            canceller.join();
            assertEquals("Cancelled", e.getMessage());
            JdbcQuery.runReadOnly(connection, List.of("select 1 from dual"), List.of(), options, cancellation, print);
            assertTrue(out.toString().contains("1 row,"), out.toString());
        }
    }

    @Test
    void cancelStopsPrinting() throws SQLException {
        JdbcQuery.Cancellation cancellation = new JdbcQuery.Cancellation();
        PrintStream cancelsOnFirstLine = new PrintStream(out) {
            @Override
            public void write(byte[] bytes, int offset, int length) {
                super.write(bytes, offset, length);
                cancellation.cancel();
            }
        };
        JdbcQuery.Options options = new JdbcQuery.Options();
        options.maxRows = 0;
        try (Connection connection = DriverManager.getConnection(
                ORACLE.getJdbcUrl(), ORACLE.getUsername(), ORACLE.getPassword())) {
            String sql = "select level n from dual connect by level <= 5000";
            SQLException e = assertThrows(SQLException.class, () -> JdbcQuery.runReadOnly(connection,
                    List.of(sql), List.of(), options, cancellation, cancelsOnFirstLine));
            assertEquals("Cancelled", e.getMessage());
            assertFalse(out.toString().contains("5000"));
            JdbcQuery.runReadOnly(connection, List.of(sql), List.of(), options, new PrintStream(out));
            assertTrue(out.toString().contains("5000"));
        }
    }
}
