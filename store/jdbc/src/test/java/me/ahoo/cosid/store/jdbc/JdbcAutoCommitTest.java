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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.lease.AcquireResult;
import me.ahoo.cosid.lease.Owner;
import me.ahoo.cosid.lease.SlotLease;
import me.ahoo.cosid.segment.Range;
import me.ahoo.cosid.store.StoreConfig;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The store commits its own writes whatever mode a connection is handed out in, gives the connection back in that mode,
 * and refuses the data sources it cannot do so on. The contracts run on such a pool in {@code *ManualCommit*Test}.
 */
class JdbcAutoCommitTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Duration TTL = Duration.ofSeconds(60);
    private static final Duration TOLERANCE = Duration.ofSeconds(1);

    /** A database of its own, with the schema. */
    private static DataSource database() {
        DataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:auto-commit-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        store(dataSource).initSchema();
        return dataSource;
    }

    /** With a reserve of one statement, which only the mode of the connection commits. */
    private static JdbcStore store(DataSource dataSource) {
        return new JdbcStore(dataSource, new OneStatementH2Dialect(), JdbcTables.DEFAULT, TIMEOUT);
    }

    private static HikariDataSource manualCommitPool(DataSource database) {
        HikariConfig config = new HikariConfig();
        config.setDataSource(database);
        config.setAutoCommit(false);
        config.setMaximumPoolSize(2);
        return new HikariDataSource(config);
    }

    private static SlotLease acquire(JdbcStore store, String ownerKey) {
        AcquireResult result = store.slots().acquire("ns", new Owner(ownerKey, UUID.randomUUID()), 4, TTL, TOLERANCE, 0, OptionalInt.empty());
        return assertInstanceOf(AcquireResult.Acquired.class, result).lease();
    }

    /** The first column of the first row, as a connection of its own sees it. */
    private static Object committed(DataSource database, String sql) throws SQLException {
        try (Connection connection = database.getConnection(); ResultSet rs = connection.createStatement().executeQuery(sql)) {
            return rs.next() ? rs.getObject(1) : null;
        }
    }

    @Test
    void everyWriteIsCommittedOnAPoolOfAutoCommitFalse() throws SQLException {
        DataSource database = new DriverManagerDataSource("jdbc:h2:mem:auto-commit-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        try (HikariDataSource pool = manualCommitPool(database)) {
            JdbcStore store = store(pool);
            store.initSchema();
            assertEquals(new Range(0, 10), store.ranges().reserve("order", 10, 0));
            assertEquals(10L, committed(database, "select next_value from cosid_range where range_key = 'order'"));
            assertTrue(store.ranges().seal("order"));
            assertEquals(true, committed(database, "select sealed from cosid_range where range_key = 'order'"));

            SlotLease lease = acquire(store, "a");
            assertEquals(4L, committed(database, "select count(*) from cosid_slot"), "the namespace's slots are provisioned");
            assertEquals("a", committed(database, "select owner_key from cosid_slot where slot = " + lease.slot()));
            SlotLease renewed = store.slots().renew(lease, TTL.multipliedBy(2), TOLERANCE).orElseThrow();
            assertNotEquals(lease.expiresAt(), renewed.expiresAt());
            assertEquals(renewed.expiresAt(), committed(database, "select expires_at from cosid_slot where slot = " + lease.slot()));
            assertTrue(store.slots().release(renewed, 0));
            assertEquals(null, committed(database, "select owner_key from cosid_slot where slot = " + lease.slot()));
        }
    }

    @Test
    void twoStoresOnPoolsOfAutoCommitFalseShareNothing() {
        DataSource database = database();
        try (HikariDataSource firstPool = manualCommitPool(database); HikariDataSource secondPool = manualCommitPool(database)) {
            JdbcStore first = store(firstPool);
            JdbcStore second = store(secondPool);
            assertEquals(new Range(0, 10), first.ranges().reserve("order", 10, 0));
            assertEquals(new Range(10, 20), second.ranges().reserve("order", 10, 0));
            assertEquals(new Range(20, 30), first.ranges().reserve("order", 10, 0));
            // The slot rows exist, as after an earlier run on an auto-commit pool.
            assertTrue(store(database).slots().release(acquire(store(database), "earlier"), 0));
            assertNotEquals(acquire(first, "a").slot(), acquire(second, "b").slot());
        }
    }

    @Test
    void theConnectionIsGivenBackInTheModeItWasHandedOutIn() {
        Handed manual = new Handed(database(), false);
        JdbcStore store = store(manual.dataSource());
        store.ranges().reserve("order", 10, 0);
        // A transaction of the store's own inside the switched connection.
        new JdbcStore(manual.dataSource(), JdbcDialects.H2, JdbcTables.DEFAULT, TIMEOUT).ranges().reserve("order", 10, 0);
        assertEquals(List.of(false, false), manual.closedIn);

        Jdbc jdbc = new Jdbc(manual.dataSource(), JdbcDialects.H2, JdbcTables.DEFAULT, TIMEOUT);
        SQLException broken = new SQLException("syntax", "42000");
        assertSame(broken, assertThrows(JdbcStoreException.class, () -> jdbc.run("broken", session -> {
            throw broken;
        })).getCause());
        IllegalStateException bug = new IllegalStateException("bug");
        assertSame(bug, assertThrows(IllegalStateException.class, () -> jdbc.run("bug", session -> {
            throw bug;
        })));
        assertEquals(List.of(false, false, false, false), manual.closedIn, "also after a failure");
    }

    @Test
    void anAutoCommitConnectionIsNotSwitched() {
        // D21: a reserve costs two getAutoCommit() on the usual pool, before and after its statement.
        Handed auto = new Handed(database(), true);
        store(auto.dataSource()).ranges().reserve("order", 10, 0);
        assertEquals(List.of("getAutoCommit", "getAutoCommit"), auto.modeCalls);
        assertEquals(List.of(true), auto.closedIn);
    }

    @Test
    void aConnectionThatRefusesAutoCommitFailsTheOperationOnceAndWritesNothing() throws SQLException {
        DataSource database = database();
        // As of a JTA transaction; the SQL state would make the store run a failed statement again.
        SQLException refusal = new SQLException("in a global transaction", "40001");
        Handed refusing = new Handed(database, false);
        refusing.onSwitch = refusal;
        JdbcStoreException failure = assertThrows(JdbcStoreException.class, () -> store(refusing.dataSource()).ranges().reserve("order", 10, 0));
        assertSame(refusal, failure.getCause());
        assertThat(failure.getMessage(), containsString("reserve order failed on one-statement-h2"));
        assertThat(failure.getMessage(), containsString("give the store a plain DataSource"));
        assertEquals(List.of(false), refusing.closedIn, "one attempt");

        Handed ignoring = new Handed(database, false);
        ignoring.ignoresSwitch = true;
        failure = assertThrows(JdbcStoreException.class, () -> store(ignoring.dataSource()).ranges().reserve("order", 10, 0));
        assertThat(failure.getMessage(), containsString("setAutoCommit(true) had no effect"));
        assertThat(failure.getMessage(), containsString("give the store a plain DataSource"));
        assertEquals(List.of(false), ignoring.closedIn, "one attempt");

        assertEquals(0L, committed(database, "select count(*) from cosid_range"));
    }

    @Test
    void aConnectionThatJoinsATransactionWithItsFirstStatementHandsOutNothing() throws SQLException {
        // As JTA pools enlist a connection: until a statement is prepared it reports, and takes, auto-commit.
        DataSource database = database();
        for (boolean autoCommit : new boolean[] {true, false}) {
            Handed joining = new Handed(database, autoCommit);
            joining.joinsATransaction = true;
            JdbcStore store = store(joining.dataSource());
            JdbcStoreException failure = assertThrows(JdbcStoreException.class, () -> store.ranges().reserve("order", 10, 0));
            assertThat(failure.getMessage(), containsString("reserve order failed on one-statement-h2"));
            assertThat(failure.getMessage(), containsString("give the store a plain DataSource"));
            assertThat(failure.getCause().getMessage(), containsString("is off after it"));
            assertEquals(List.of(false), joining.closedIn, "one attempt");
            assertThrows(JdbcStoreException.class, () -> store.ranges().seal("order"));
            assertThrows(JdbcStoreException.class, () -> acquire(store, "a"));
        }
        // The caller rolled back: had a range been handed out, the next reserve would issue it again.
        assertEquals(0L, committed(database, "select count(*) from cosid_range"));
        assertEquals(new Range(0, 10), store(database).ranges().reserve("order", 10, 0));
    }

    @Test
    void aFailureToSwitchBackCostsAGapAndNeverHidesTheFailureOfTheWork() {
        DataSource database = database();
        Handed handed = new Handed(database, false);
        handed.onSwitchBack = new SQLException("connection lost", "08006");
        JdbcStore store = store(handed.dataSource());
        assertSame(handed.onSwitchBack, assertThrows(JdbcStoreException.class, () -> store.ranges().reserve("order", 10, 0)).getCause());
        assertEquals(new Range(10, 20), store(database).ranges().reserve("order", 10, 0), "[0, 10) is committed and lost");

        IllegalStateException bug = new IllegalStateException("bug");
        Jdbc jdbc = new Jdbc(handed.dataSource(), JdbcDialects.H2, JdbcTables.DEFAULT, TIMEOUT);
        assertSame(bug, assertThrows(IllegalStateException.class, () -> jdbc.run("bug", session -> {
            throw bug;
        })));
        assertArrayEquals(new Throwable[] {handed.onSwitchBack}, bug.getSuppressed());
    }

    @Test
    void aTransactionAwareDataSourceIsRefused() {
        DataSource database = database();
        DataSource aware = new TransactionAwareDataSourceProxy(database);
        DataSource subclass = new TransactionAwareDataSourceProxy(database) {
        };
        // A wrapper of another library, which tells what it wraps.
        DataSource wrapped = proxy(DataSource.class, (proxy, method, args) -> invoke(aware, method, args));
        for (DataSource refused : List.of(aware, subclass, wrapped)) {
            for (IllegalArgumentException failure : List.of(
                assertThrows(IllegalArgumentException.class, () -> store(refused)),
                assertThrows(IllegalArgumentException.class, () -> JdbcStore.of(refused, TIMEOUT)),
                assertThrows(IllegalArgumentException.class, () -> new JdbcStoreProvider().open(StoreConfig.builder("db", "jdbc").client(refused).build())))) {
                assertThat(failure.getMessage(), containsString(refused.getClass().getName()));
                assertThat(failure.getMessage(), containsString("org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy"));
                assertThat(failure.getMessage(), containsString("give it the target DataSource"));
            }
        }
    }

    @Test
    void aDataSourceThatCannotTellWhatItWrapsIsAccepted() {
        DataSource database = database();
        for (Object answer : new Object[] {
            true, // for every type, while unwrap() gives something else
            new SQLException("not supported"),
            new UnsupportedOperationException("not supported"),
            new AbstractMethodError("a data source before JDBC 4"),
            new Error("not implemented")}) { // As of Kotlin's TODO().
            DataSource odd = proxy(DataSource.class, (proxy, method, args) -> switch (method.getName()) {
                case "isWrapperFor" -> {
                    if (answer instanceof Throwable failure) {
                        throw failure;
                    }
                    yield answer;
                }
                case "unwrap" -> database;
                default -> invoke(database, method, args);
            });
            assertDoesNotThrow(() -> store(odd).ranges().reserve("order", 10, 0), () -> "isWrapperFor: " + answer);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(JdbcAutoCommitTest.class.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** Hands out the connections of a database in a mode, and records what the store does with it. */
    private static final class Handed {
        /** The mode of each connection when it was closed. */
        final List<Boolean> closedIn = new ArrayList<>();
        /** The calls of {@code getAutoCommit} and {@code setAutoCommit}. */
        final List<String> modeCalls = new ArrayList<>();
        SQLException onSwitch;
        SQLException onSwitchBack;
        boolean ignoresSwitch;
        /** The first statement joins a transaction of the caller, who rolls it back. */
        boolean joinsATransaction;
        private final DataSource database;
        private final boolean autoCommit;

        Handed(DataSource database, boolean autoCommit) {
            this.database = database;
            this.autoCommit = autoCommit;
        }

        DataSource dataSource() {
            return proxy(DataSource.class, (proxy, method, args) -> "getConnection".equals(method.getName()) ? connection() : invoke(database, method, args));
        }

        private Connection connection() throws SQLException {
            Connection connection = database.getConnection();
            connection.setAutoCommit(autoCommit);
            return proxy(Connection.class, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getAutoCommit" -> modeCalls.add("getAutoCommit");
                    case "setAutoCommit" -> {
                        boolean mode = (Boolean) args[0];
                        modeCalls.add("setAutoCommit(" + mode + ")");
                        SQLException failure = mode ? onSwitch : onSwitchBack;
                        if (failure != null) {
                            throw failure;
                        }
                        if (ignoresSwitch) {
                            return null;
                        }
                    }
                    case "prepareStatement" -> {
                        if (joinsATransaction) {
                            connection.setAutoCommit(false);
                        }
                    }
                    case "close" -> closedIn.add(connection.getAutoCommit());
                    default -> {
                    }
                }
                return invoke(connection, method, args);
            });
        }
    }
}
