import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.oracle.OracleContainer;

@Testcontainers(disabledWithoutDocker = true)
class ShellIT {

    @Container
    static final OracleContainer ORACLE = new OracleContainer("gvenzl/oracle-free:slim-faststart");

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /** Replays typed text; runs any Runnable it finds before going on to the next text. */
    private static class ScriptedInput implements Shell.Input {
        private final Deque<Object> steps;

        ScriptedInput(Object... steps) {
            this.steps = new ArrayDeque<>(List.of(steps));
        }

        @Override
        public String readStatement() {
            while (steps.peek() instanceof Runnable) {
                ((Runnable) steps.remove()).run();
            }
            return (String) steps.poll();
        }

        @Override
        public char[] readPassword() {
            throw new AssertionError("the shell is already connected");
        }

        @Override
        public void onInterrupt(Runnable action) {
        }

        @Override
        public void close() {
        }
    }

    private static Connection connectAs(String user) throws SQLException {
        return DriverManager.getConnection(ORACLE.getJdbcUrl(), user, ORACLE.getPassword());
    }

    private static void executeAs(String user, String... statements) {
        try (Connection connection = connectAs(user); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeAll
    static void createUsersAndTables() throws Exception {
        executeAs(ORACLE.getUsername(), "create table t(id number)", "insert into t values (1)");
        executeAs("system", "create user reader identified by \"" + ORACLE.getPassword() + "\"",
                "grant create session to reader",
                "grant select on " + ORACLE.getUsername() + ".t to reader");
        // A read-only transaction cannot read a table created moments ago (ORA-01466).
        Thread.sleep(4000);
    }

    private int runAs(String user, Object... steps) throws SQLException {
        try (Connection connection = connectAs(user)) {
            return new Shell(connection, new JdbcQuery.Options(), new ScriptedInput(steps),
                    new PrintStream(out), new PrintStream(err)).run();
        }
    }

    private int run(Object... steps) throws SQLException {
        return runAs(ORACLE.getUsername(), steps);
    }

    private void assertContains(ByteArrayOutputStream stream, String text) {
        assertTrue(stream.toString().contains(text), "out: " + out + "\nerr: " + err);
    }

    @Test
    void quits() throws SQLException {
        for (String quit : List.of("!quit", "quit", "exit;")) {
            assertEquals(0, run(quit, "select 'after' a from dual;"));
        }
        assertEquals(0, run());
        assertFalse(out.toString().contains("after"), out.toString());
        assertContains(out, "Connected as TEST");
    }

    @Test
    void listsOwnTables() throws SQLException {
        assertEquals(0, run("!tables", "!quit"));
        assertContains(out, "| TEST  | T    | TABLE |");
    }

    @Test
    void listsAnotherSchemaWithoutRowLimit() throws SQLException {
        assertEquals(0, run("!tables sys", "!quit"));
        assertContains(out, "| DUAL ");
        assertFalse(out.toString().contains("more available"));
    }

    @Test
    void listsSchemasWhenYouHaveNoTables() throws SQLException {
        assertEquals(0, runAs("reader", "!tables", "!quit"));
        assertContains(out, "No tables or views");
        assertContains(out, "| TEST ");
    }

    @Test
    void runsPastedQueries() throws SQLException {
        assertEquals(0, run("select 'first' a from dual;\nselect 'second' a from dual;", "!quit"));
        assertTrue(out.toString().indexOf("first") < out.toString().indexOf("second"), out.toString());
        assertContains(out, "| first |");
    }

    @Test
    void carriesOnAfterErrors() throws SQLException {
        assertEquals(0, run("select * from missing_table;", "delete from t;", "!nope", "",
                "select 'still here' a from dual;", "!quit"));
        assertContains(err, "ORA-00942");
        assertContains(err, "Only SELECT");
        assertContains(err, "!nope");
        assertContains(out, "still here");
    }

    @Test
    void seesFreshData() throws SQLException {
        String count = "select 'rows=' || count(*) c from t;";
        Runnable insert = () -> executeAs(ORACLE.getUsername(), "insert into t values (2)");
        Runnable undo = () -> executeAs(ORACLE.getUsername(), "delete from t where id = 2");
        assertEquals(0, run(count, insert, count, undo, "!quit"));
        assertContains(out, "rows=1");
        assertContains(out, "rows=2");
    }

    @Test
    void lostConnectionExit1() throws SQLException {
        try (Connection connection = connectAs(ORACLE.getUsername());
                Statement statement = connection.createStatement()) {
            String sid;
            try (ResultSet result = statement.executeQuery("select sys_context('userenv', 'sid') from dual")) {
                result.next();
                sid = result.getString(1);
            }
            Runnable kill = () -> killSession(sid);
            int exit = new Shell(connection, new JdbcQuery.Options(),
                    new ScriptedInput("select 1 from dual;", kill, "select 'after' a from dual;", "!quit"),
                    new PrintStream(out), new PrintStream(err)).run();
            assertEquals(1, exit);
            assertContains(err, "Connection lost");
        } catch (SQLException e) {
            // closing a killed connection may fail
            assertContains(err, "Connection lost");
        }
    }

    private static void killSession(String sid) {
        executeAs("system", "begin for s in (select sid, serial# n from v$session where sid = " + sid
                + ") loop execute immediate 'alter system kill session ''' || s.sid || ',' || s.n"
                + " || ''' immediate'; end loop; end;");
    }
}
