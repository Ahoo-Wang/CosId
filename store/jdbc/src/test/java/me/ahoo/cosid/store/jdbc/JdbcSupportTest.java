/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosid.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.store.StoreTimeoutException;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The plumbing every operation shares: timeouts, transactions, retries, table names.
 */
class JdbcSupportTest {
    private static DriverManagerDataSource h2() {
        return new DriverManagerDataSource("jdbc:h2:mem:support-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    }

    @Test
    void fetchPlansParseIgnoringCaseAndSeparators() {
        assertEquals(FetchPlan.STATEMENT, FetchPlan.of(null));
        assertEquals(FetchPlan.STATEMENT, FetchPlan.of("statement"));
        assertEquals(FetchPlan.TRANSACTION, FetchPlan.of(" Transaction "));
        assertEquals(FetchPlan.TRANSACTION, FetchPlan.of("TRANS-ACTION"));
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> FetchPlan.of("lastInsertId"));
        assertTrue(unknown.getMessage().contains("statement or transaction"), unknown.getMessage());
    }

    @Test
    void timeoutBecomesWholeQueryTimeoutSeconds() {
        assertEquals(1, Jdbc.queryTimeoutSeconds(Duration.ofMillis(1)));
        assertEquals(2, Jdbc.queryTimeoutSeconds(Duration.ofMillis(1500)));
        assertEquals(3, Jdbc.queryTimeoutSeconds(Duration.ofSeconds(3)));
        assertEquals(Integer.MAX_VALUE, Jdbc.queryTimeoutSeconds(Duration.ofDays(100_000)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.queryTimeoutSeconds(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.queryTimeoutSeconds(Duration.ZERO), "R1-spi-04: no zero timeout");
    }

    @Test
    void statementsCarryTheTimeout() {
        Jdbc jdbc = new Jdbc(h2(), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofMillis(2500));
        int timeout = jdbc.run("probe", session -> {
            try (PreparedStatement statement = session.prepare("select 1")) {
                return statement.getQueryTimeout();
            }
        });
        assertEquals(3, timeout);
    }

    @Test
    void aStatementThatRunsOutOfTheTimeoutIsAStoreTimeout() {
        Jdbc jdbc = new Jdbc(h2(), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(1));
        SQLTimeoutException cause = new SQLTimeoutException("Statement was canceled or the session timed out", "57014");
        StoreTimeoutException timeout = assertThrows(StoreTimeoutException.class, () -> jdbc.run("reserve", session -> {
            throw cause;
        }));
        assertSame(cause, timeout.getCause());
        assertThrows(JdbcStoreException.class, () -> jdbc.run("reserve", session -> {
            throw new SQLException("other", "42000");
        }));
    }

    @Test
    void transactionRollsBackAndRestoresTheConnection() throws SQLException {
        DriverManagerDataSource dataSource = h2();
        Jdbc jdbc = new Jdbc(dataSource, JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(5));
        jdbc.run("schema", session -> session.connection().createStatement().execute("create table t (v int)"));
        try (Connection connection = dataSource.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            JdbcSession session = new JdbcSession(connection, JdbcTables.DEFAULT, 5);
            IllegalStateException failure = new IllegalStateException("boom");
            IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> session.transaction(() -> {
                assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation());
                connection.createStatement().execute("insert into t values (1)");
                throw failure;
            }));
            assertSame(failure, thrown);
            assertTrue(connection.getAutoCommit());
            assertEquals(Connection.TRANSACTION_SERIALIZABLE, connection.getTransactionIsolation());
            try (var rs = connection.createStatement().executeQuery("select count(*) from t")) {
                rs.next();
                assertEquals(0, rs.getInt(1), "rolled back");
            }
            assertEquals(7, session.transaction(() -> 7));
        }
    }

    @Test
    void deadlockVictimsRunAgainOtherFailuresDoNot() {
        Jdbc jdbc = new Jdbc(h2(), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(5));
        AtomicInteger calls = new AtomicInteger();
        assertEquals("ok", jdbc.run("deadlocking", session -> {
            if (calls.incrementAndGet() < 3) {
                throw new SQLException("deadlock", "40001");
            }
            return "ok";
        }));
        assertEquals(3, calls.get());

        calls.set(0);
        JdbcStoreException always = assertThrows(JdbcStoreException.class, () -> jdbc.run("always", session -> {
            calls.incrementAndGet();
            throw new SQLException("deadlock", "40001");
        }));
        assertEquals(Jdbc.RETRIES, calls.get());
        assertTrue(always.getMessage().startsWith("always failed on h2: deadlock"), always.getMessage());

        calls.set(0);
        assertThrows(JdbcStoreException.class, () -> jdbc.run("broken", session -> {
            calls.incrementAndGet();
            throw new SQLException("syntax", "42000");
        }));
        assertEquals(1, calls.get());
    }

    @Test
    void duplicatesRunAgainABoundedNumberOfTimes() throws SQLException {
        Jdbc jdbc = new Jdbc(h2(), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(5));
        AtomicInteger calls = new AtomicInteger();
        assertEquals(2, jdbc.retryingDuplicates(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new SQLException("dup", "23505");
            }
            return calls.get();
        }));
        calls.set(0);
        assertThrows(SQLException.class, () -> jdbc.retryingDuplicates(() -> {
            calls.incrementAndGet();
            throw new SQLException("dup", "23505");
        }));
        assertEquals(Jdbc.RETRIES, calls.get());
    }

    @Test
    void tableNamesAreIdentifiers() {
        assertEquals(JdbcTables.DEFAULT, JdbcTables.of(Map.of()));
        assertEquals(new JdbcTables("app.ids", "cosid_slot", "cosid_namespace"), JdbcTables.of(Map.of("rangeTable", "app.ids")));
        for (String bad : new String[] {"", "1abc", "a b", "a;b", "a.b.c", "a-b", "\"quoted\""}) {
            assertThrows(IllegalArgumentException.class, () -> new JdbcTables(bad, "s", "n"), bad);
        }
        assertThrows(NullPointerException.class, () -> new JdbcTables("r", null, "n"));
        assertEquals("select * from r join s on n.x = cosid_rangex",
            new JdbcTables("r", "s", "n").rename("select * from cosid_range join cosid_slot on cosid_namespace.x = cosid_rangex"));
    }

    /** A data source whose pool hands out no connection: it fails with {@code failure}. */
    private static javax.sql.DataSource failing(SQLException failure) {
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(JdbcSupportTest.class.getClassLoader(),
            new Class<?>[] {javax.sql.DataSource.class}, (proxy, method, args) -> {
                if ("getConnection".equals(method.getName())) {
                    throw failure;
                }
                throw new UnsupportedOperationException(method.getName());
            });
    }

    @Test
    void poolTimeoutsAreStoreTimeouts() {
        for (SQLException timeout : new SQLException[] {
            new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 3000ms."),
            new SQLException("Communications link failure", "08S01"),
            new SQLTimeoutException("login timeout")}) {
            Jdbc jdbc = new Jdbc(failing(timeout), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(3));
            StoreTimeoutException thrown = assertThrows(StoreTimeoutException.class, () -> jdbc.run("probe", session -> 1), timeout.toString());
            assertSame(timeout, thrown.getCause());
        }
        Jdbc denied = new Jdbc(failing(new SQLException("Access denied", "28000")), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(3));
        assertThrows(JdbcStoreException.class, () -> denied.run("probe", session -> 1), "a refused login is no timeout");
    }

    @Test
    void aDialectStatementIsBuiltOncePerTableNames() {
        AtomicInteger built = new AtomicInteger();
        TableSql sql = new TableSql(tables -> "select " + built.incrementAndGet() + " from " + tables.range());
        assertEquals("select 1 from cosid_range", sql.of(JdbcTables.DEFAULT));
        assertEquals("select 1 from cosid_range", sql.of(new JdbcTables("cosid_range", "cosid_slot", "cosid_namespace")));
        assertEquals("select 2 from app.r", sql.of(new JdbcTables("app.r", "app.s", "app.n")));
        assertEquals("select 3 from cosid_range", sql.of(JdbcTables.DEFAULT));
    }

    @Test
    void anUnpooledDataSourceKeepsTheUrlPasswordOutAndTheJvmSettingsAlone() {
        // R1-jdbc-09.
        assertEquals("jdbc:mysql://cosid:***@db:3306/cosid", DriverManagerDataSource.redacted("jdbc:mysql://cosid:secret@db:3306/cosid"));
        assertEquals("jdbc:postgresql://db/cosid?user=cosid&password=***&ssl=true",
            DriverManagerDataSource.redacted("jdbc:postgresql://db/cosid?user=cosid&password=secret&ssl=true"));
        assertEquals("jdbc:sqlserver://db;user=sa;pwd=***", DriverManagerDataSource.redacted("jdbc:sqlserver://db;user=sa;pwd=secret"));
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:x?password=secret", null, null);
        assertTrue(!dataSource.toString().contains("secret"), dataSource.toString());
        int global = java.sql.DriverManager.getLoginTimeout();
        dataSource.setLoginTimeout(global + 7);
        assertEquals(global + 7, dataSource.getLoginTimeout());
        assertEquals(global, java.sql.DriverManager.getLoginTimeout());
        java.io.PrintWriter writer = new java.io.PrintWriter(new java.io.StringWriter());
        dataSource.setLogWriter(writer);
        assertSame(writer, dataSource.getLogWriter());
    }

    @Test
    void aFailedConnectionKeepsTheUrlPasswordOut() {
        // R2-mig-05: DriverManager quotes the url when no driver takes it ("No suitable driver found for <url>").
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:nosuchdriver://db/cosid?user=cosid&password=secret", null, null);
        java.sql.SQLException failure = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class, dataSource::getConnection);
        assertTrue(!failure.getMessage().contains("secret"), failure.getMessage());
        assertTrue(failure.getMessage().contains("password=***"), failure.getMessage());
        assertTrue(failure.getCause() == null || !String.valueOf(failure.getCause()).contains("secret"));
        java.sql.SQLException withAccount = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class,
            () -> dataSource.getConnection("cosid", "other"));
        assertTrue(!withAccount.getMessage().contains("secret"), withAccount.getMessage());
        // A url without a password: the failure as it is.
        DriverManagerDataSource plain = new DriverManagerDataSource("jdbc:nosuchdriver://db/cosid", null, null);
        java.sql.SQLException asIs = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException.class, plain::getConnection);
        assertTrue(asIs.getMessage().contains("jdbc:nosuchdriver://db/cosid"), asIs.getMessage());
    }

    @Test
    void dialectsAreLoadedFromTheContextClassLoaderElseThisModule() {
        // R1-jdbc-08.
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        try {
            assertSame(context, JdbcDialects.classLoader());
            thread.setContextClassLoader(null);
            assertSame(JdbcDialects.class.getClassLoader(), JdbcDialects.classLoader());
        } finally {
            thread.setContextClassLoader(context);
        }
    }

    @Test
    void multiStatementOperationsEndAtTheTimeout() throws InterruptedException {
        Jdbc bounded = new Jdbc(h2(), JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofMillis(20));
        long deadline = bounded.deadline();
        bounded.checkDeadline(deadline, "probe", null, -1);
        Thread.sleep(40);
        StoreTimeoutException thrown = assertThrows(StoreTimeoutException.class, () -> bounded.checkDeadline(deadline, "acquire in", "ns", -1));
        assertTrue(thrown.getMessage().startsWith("acquire in ns did not complete on h2 within"), thrown.getMessage());
        StoreTimeoutException renew = assertThrows(StoreTimeoutException.class, () -> bounded.checkDeadline(deadline, "renew", "ns", 7));
        assertTrue(renew.getMessage().startsWith("renew ns/7 did not complete on h2 within"), renew.getMessage());
    }

    @Test
    void transactionRestoresIsolationOnSetAutoCommitFailureAndSuppressesCleanupErrors() {
        AtomicInteger isolation = new AtomicInteger(Connection.TRANSACTION_SERIALIZABLE);
        SQLException autoCommitFailure = new SQLException("cannot begin");
        Connection failOnBegin = (Connection) java.lang.reflect.Proxy.newProxyInstance(JdbcSupportTest.class.getClassLoader(),
            new Class<?>[] {Connection.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getTransactionIsolation" -> isolation.get();
                case "setTransactionIsolation" -> {
                    isolation.set((Integer) args[0]);
                    yield null;
                }
                case "setAutoCommit" -> {
                    throw autoCommitFailure;
                }
                case "rollback" -> throw new AssertionError("rollback must not run when setAutoCommit(false) failed");
                default -> throw new UnsupportedOperationException(method.getName());
            });
        JdbcSession beginSession = new JdbcSession(failOnBegin, JdbcTables.DEFAULT, 5);
        assertSame(autoCommitFailure, assertThrows(SQLException.class, () -> beginSession.transaction(() -> 1)));
        assertEquals(Connection.TRANSACTION_SERIALIZABLE, isolation.get(), "isolation is restored when setAutoCommit(false) throws");

        SQLException restoreAutoCommit = new SQLException("restore autoCommit failed");
        SQLException restoreIsolation = new SQLException("restore isolation failed");
        AtomicInteger restoredIsolationCalls = new AtomicInteger();
        Connection failOnCleanup = (Connection) java.lang.reflect.Proxy.newProxyInstance(JdbcSupportTest.class.getClassLoader(),
            new Class<?>[] {Connection.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getTransactionIsolation" -> Connection.TRANSACTION_SERIALIZABLE;
                case "setTransactionIsolation" -> {
                    int level = (Integer) args[0];
                    if (level == Connection.TRANSACTION_SERIALIZABLE) {
                        restoredIsolationCalls.incrementAndGet();
                        throw restoreIsolation;
                    }
                    yield null;
                }
                case "setAutoCommit" -> {
                    if ((Boolean) args[0]) {
                        throw restoreAutoCommit;
                    }
                    yield null;
                }
                case "rollback" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        JdbcSession cleanupSession = new JdbcSession(failOnCleanup, JdbcTables.DEFAULT, 5);
        IllegalStateException primary = new IllegalStateException("work failed");
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> cleanupSession.transaction(() -> {
            throw primary;
        }));
        assertSame(primary, thrown);
        assertEquals(1, restoredIsolationCalls.get(), "isolation restore still runs after setAutoCommit(true) throws");
        assertEquals(2, thrown.getSuppressed().length);
        assertSame(restoreAutoCommit, thrown.getSuppressed()[0]);
        assertSame(restoreIsolation, thrown.getSuppressed()[1]);
    }

    @Test
    void hasIndexUsesSchemaQualifierAndAddMissingIndexSetsQueryTimeout() throws SQLException {
        DriverManagerDataSource dataSource = h2();
        new JdbcStore(dataSource, JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(5)).initSchema();
        JdbcTables qualified = new JdbcTables("custom_schema.cosid_range", "custom_schema.cosid_slot", "custom_schema.cosid_namespace");
        try (Connection connection = dataSource.getConnection(); java.sql.Statement statement = connection.createStatement()) {
            statement.execute("create schema custom_schema");
            for (String ddl : JdbcDialects.H2.schema(qualified)) {
                if (ddl.contains(qualified.lastOwnerIndex()) && !ddl.contains("create table")) {
                    continue;
                }
                statement.execute(ddl);
            }
            assertTrue(Jdbc.hasIndex(connection, JdbcTables.DEFAULT.slot(), JdbcStore.LAST_OWNER_INDEX_COLUMNS));
            assertFalse(Jdbc.hasIndex(connection, qualified.slot(), JdbcStore.LAST_OWNER_INDEX_COLUMNS),
                "qualified lookup checks custom_schema, not public");

            AtomicInteger capturedTimeout = new AtomicInteger(-1);
            Connection tracking = (Connection) java.lang.reflect.Proxy.newProxyInstance(JdbcSupportTest.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    Object res;
                    try {
                        res = method.invoke(connection, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if ("createStatement".equals(method.getName()) && res instanceof java.sql.Statement stmt) {
                        return java.lang.reflect.Proxy.newProxyInstance(JdbcSupportTest.class.getClassLoader(),
                            new Class<?>[] {java.sql.Statement.class}, (sp, sm, sa) -> {
                                if ("setQueryTimeout".equals(sm.getName())) {
                                    capturedTimeout.set((Integer) sa[0]);
                                }
                                try {
                                    return sm.invoke(stmt, sa);
                                } catch (java.lang.reflect.InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
                    }
                    return res;
                });
            JdbcStore.addMissingIndex(tracking, JdbcDialects.H2, qualified, 7);
            assertEquals(7, capturedTimeout.get());
            assertTrue(Jdbc.hasIndex(connection, qualified.slot(), JdbcStore.LAST_OWNER_INDEX_COLUMNS));
        }
    }
}
