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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.lease.AcquireResult;
import me.ahoo.cosid.lease.Owner;
import me.ahoo.cosid.lease.SlotLease;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/**
 * Slot store behaviour the contract does not reach, on H2.
 */
class JdbcSlotLeaseStoreTest {
    @Test
    void createsTheSlotRowsAFirstUserLeftMissing() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:slots-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        JdbcStore store = new JdbcStore(dataSource, JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(5));
        store.initSchema();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement insert = connection.prepareStatement("insert into cosid_namespace (namespace, slot_limit, tolerance_ms) values ('orphan', 4, 1000)")) {
            insert.executeUpdate();
        }
        AcquireResult result = store.slots().acquire("orphan", new Owner("host", UUID.randomUUID()), 4, Duration.ofSeconds(30), Duration.ofSeconds(1),
            0,
            OptionalInt.empty());
        assertEquals(0, assertInstanceOf(AcquireResult.Acquired.class, result).lease().slot(), "the waiting user created the rows itself");
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.createStatement().executeQuery("select count(*) from cosid_slot where namespace = 'orphan'")) {
            rs.next();
            assertEquals(4, rs.getInt(1));
        }
    }

    @Test
    void renewShortCircuitsAfterVerifyingNoOpUpdateUnderAffectedRows() {
        DriverManagerDataSource raw = new DriverManagerDataSource("jdbc:h2:mem:slots-renew-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        AtomicInteger renewUpdates = new AtomicInteger();
        DataSource affectedRows = withAffectedRowsRenew(raw, renewUpdates);
        JdbcStore store = new JdbcStore(affectedRows, JdbcDialects.H2, JdbcTables.DEFAULT, Duration.ofSeconds(1));
        store.initSchema();

        SlotLease lease = assertInstanceOf(AcquireResult.Acquired.class,
            store.slots().acquire("renew-noop", new Owner("host", UUID.randomUUID()), 2, Duration.ofSeconds(60), Duration.ofSeconds(1), 0,
                OptionalInt.empty())).lease();

        Optional<SlotLease> renewed = store.slots().renew(lease, Duration.ofMillis(1), Duration.ofSeconds(1));
        assertTrue(renewed.isPresent(), "verified no-op renew succeeds without spinning");
        assertEquals(lease.expiresAt(), renewed.get().expiresAt());
        assertEquals(lease.ceiling(), renewed.get().ceiling());
        assertEquals(1, renewUpdates.get(), "does not issue a second no-op update after current() verifies ownership");

        assertTrue(store.slots().release(lease, lease.ceiling()));
        assertEquals(Optional.empty(), store.slots().renew(lease, Duration.ofMillis(1), Duration.ofSeconds(1)),
            "iteration 1 still verifies ownership against the database");
    }

    /** Wraps {@code delegate} so a renew UPDATE that writes the same expires_at and ceiling_ms returns 0, as MySQL/MariaDB useAffectedRows=true does. */
    private static DataSource withAffectedRowsRenew(DataSource delegate, AtomicInteger renewUpdates) {
        return (DataSource) Proxy.newProxyInstance(JdbcSlotLeaseStoreTest.class.getClassLoader(), new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
                Object result = invoke(delegate, method, args);
                if ("getConnection".equals(method.getName()) && result instanceof Connection connection) {
                    return wrapConnection(connection, renewUpdates);
                }
                return result;
            });
    }

    private static Connection wrapConnection(Connection delegate, AtomicInteger renewUpdates) {
        return (Connection) Proxy.newProxyInstance(JdbcSlotLeaseStoreTest.class.getClassLoader(), new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                Object result = invoke(delegate, method, args);
                if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String sql
                    && sql.startsWith("update ") && sql.contains("set expires_at = ?, ceiling_ms = ?, next_floor_ms = ?")
                    && result instanceof PreparedStatement statement) {
                    return wrapRenewStatement(statement, renewUpdates);
                }
                return result;
            });
    }

    private static PreparedStatement wrapRenewStatement(PreparedStatement delegate, AtomicInteger renewUpdates) {
        long[] longs = new long[10];
        return (PreparedStatement) Proxy.newProxyInstance(JdbcSlotLeaseStoreTest.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
                if ("setLong".equals(method.getName()) && args != null && args.length == 2) {
                    int index = (Integer) args[0];
                    if (index >= 0 && index < longs.length) {
                        longs[index] = (Long) args[1];
                    }
                }
                Object result = invoke(delegate, method, args);
                if ("executeUpdate".equals(method.getName())) {
                    renewUpdates.incrementAndGet();
                    if (longs[1] == longs[8] && longs[2] == longs[9]) {
                        return 0;
                    }
                }
                return result;
            });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
