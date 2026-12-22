import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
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
    private volatile boolean forcedQuit;

    private static final String LONG_QUERY =
            "select count(*) from all_objects a, all_objects b, all_objects c";

    /** Replays typed text; runs any Runnable it finds before going on to the next text. */
    private static class ScriptedInput implements Shell.Input {
        private final Deque<Object> steps;
        private volatile Runnable interrupt;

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
            interrupt = action;
        }

        /** A step that presses Ctrl-C the given number of times once the next query is running. */
        ScriptedInput pressLater(int times) {
            steps.addFirst((Runnable) () -> new Thread(() -> {
                for (int i = 0; i < times; i++) {
                    pause(1000);
                    interrupt.run();
                }
            }).start());
            return this;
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

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private int runOn(Connection connection, ScriptedInput input) throws SQLException {
        return new Shell(connection, new JdbcQuery.Options(), input, new PrintStream(out),
                new PrintStream(err), () -> forcedQuit = true).run();
    }

    private int runAs(String user, Object... steps) throws SQLException {
        try (Connection connection = connectAs(user)) {
            return runOn(connection, new ScriptedInput(steps));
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
        for (String quit : List.of("!quit", "!quit;", "quit", "exit;")) {
            assertEquals(0, run(quit, "select 'after' a from dual;"));
        }
        assertEquals(0, run());
        assertFalse(out.toString().contains("after"), out.toString());
        assertContains(out, "Connected as TEST");
    }

    @Test
    void listsOwnTables() throws SQLException {
        assertEquals(0, run("!tables;", "!quit"));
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
        Connection connection = connectAs(ORACLE.getUsername());
        String sid;
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("select sys_context('userenv', 'sid') from dual")) {
            result.next();
            sid = result.getString(1);
        }
        Runnable kill = () -> killSession(sid);
        assertEquals(1, runOn(connection, new ScriptedInput(
                "select 1 from dual;", kill, "select 'after' a from dual;", "!quit")));
        assertContains(err, "Connection lost");
    }

    /** Passes traffic to Oracle until told to drop it silently, as some firewalls do. */
    private static class Proxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0);
        private volatile boolean dropping;

        Proxy() throws IOException {
            start(() -> {
                Socket client = server.accept();
                Socket oracle = new Socket(ORACLE.getHost(), ORACLE.getMappedPort(1521));
                start(() -> copy(client, oracle));
                start(() -> copy(oracle, client));
            });
        }

        private interface Task {
            void run() throws IOException;
        }

        private static void start(Task task) {
            Thread thread = new Thread(() -> {
                try {
                    task.run();
                } catch (IOException e) {
                    // the test is over
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void copy(Socket from, Socket to) throws IOException {
            byte[] buffer = new byte[8192];
            for (int n = from.getInputStream().read(buffer); n >= 0; n = from.getInputStream().read(buffer)) {
                if (!dropping) {
                    to.getOutputStream().write(buffer, 0, n);
                }
            }
        }

        String url() {
            return "jdbc:oracle:thin:@//localhost:" + server.getLocalPort() + "/" + ORACLE.getDatabaseName();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    private void assertEndsOnDroppedLink(int exit, String typed) throws Exception {
        try (Proxy proxy = new Proxy()) {
            Connection connection = DriverManager.getConnection(
                    proxy.url(), ORACLE.getUsername(), ORACLE.getPassword());
            Runnable drop = () -> proxy.dropping = true;
            assertEquals(exit, assertTimeoutPreemptively(Duration.ofSeconds(12), () -> {
                try (connection) {
                    return runOn(connection, new ScriptedInput("select 1 from dual;", drop, typed));
                }
            }));
        }
    }

    @Test
    void queryOnDroppedLinkExit1() throws Exception {
        assertEndsOnDroppedLink(1, "select 2 from dual;");
        assertContains(err, "Connection lost");
    }

    @Test
    void quitOnDroppedLinkEnds() throws Exception {
        assertEndsOnDroppedLink(0, "!quit");
    }

    @Test
    void timeoutEndsQueryWhenLinkDropsMidway() throws Exception {
        try (Proxy proxy = new Proxy()) {
            new Thread(() -> {
                pause(3000);
                proxy.dropping = true;
            }).start();
            int exit = assertTimeoutPreemptively(Duration.ofSeconds(25), () -> JdbcQuery.run(
                    new String[] {"-e", LONG_QUERY, "--timeout", "4"},
                    Map.of("DB_URL", proxy.url(), "DB_USER", ORACLE.getUsername(),
                            "DB_PASSWORD", ORACLE.getPassword()),
                    () -> null, new PrintStream(out), new PrintStream(err), () -> null));
            assertEquals(1, exit);
        }
    }

    @Test
    void interruptCancelsAndKeepsThePrompt() throws SQLException {
        try (Connection connection = connectAs(ORACLE.getUsername())) {
            assertEquals(0, runOn(connection, new ScriptedInput(
                    LONG_QUERY + ";", "select 'alive' a from dual;", "!quit").pressLater(1)));
        }
        assertContains(err, "Cancelled");
        assertContains(out, "alive");
        assertFalse(forcedQuit);
    }

    @Test
    void secondInterruptForcesQuit() throws Exception {
        try (Proxy proxy = new Proxy()) {
            Connection connection = DriverManager.getConnection(
                    proxy.url(), ORACLE.getUsername(), ORACLE.getPassword());
            ScriptedInput input = new ScriptedInput(LONG_QUERY + ";").pressLater(2);
            Thread shell = new Thread(() -> {
                try {
                    runOn(connection, input);
                } catch (SQLException e) {
                    // aborted below
                }
            });
            shell.start();
            pause(700);
            proxy.dropping = true;
            pause(2500);
            assertTrue(forcedQuit, "out: " + out + "\nerr: " + err);
            connection.abort(Runnable::run);
        }
    }

    private static void killSession(String sid) {
        executeAs("system", "begin for s in (select sid, serial# n from v$session where sid = " + sid
                + ") loop execute immediate 'alter system kill session ''' || s.sid || ',' || s.n"
                + " || ''' immediate'; end loop; end;");
    }
}
