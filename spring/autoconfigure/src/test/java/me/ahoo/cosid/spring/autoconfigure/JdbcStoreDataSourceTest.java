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

package me.ahoo.cosid.spring.autoconfigure;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.IdGenerator;
import me.ahoo.cosid.lease.AcquireResult;
import me.ahoo.cosid.lease.Owner;
import me.ahoo.cosid.runtime.RuntimeSpec;
import me.ahoo.cosid.store.jdbc.JdbcStore;
import me.ahoo.cosid.store.jdbc.JdbcStoreException;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * The JDBC store on the data sources of a Spring application: it commits its own writes, whatever transaction a caller
 * has open and in whatever mode the pool hands its connections out.
 */
class JdbcStoreDataSourceTest {
    private static final ApplicationContextRunner RUNNER = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CosIdAutoConfiguration.class))
        .withPropertyValues("cosid.namespace=app", "cosid.stores.db.type=jdbc", "cosid.stores.db.options.initSchema=true",
            "cosid.generators.order.strategy=segment", "cosid.generators.order.store=db");

    /** H2 as a pool of {@code spring.datasource.hikari.auto-commit=false} hands it out. */
    private static DataSource manualCommit() {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:data-source-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return new DelegatingDataSource(h2) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                connection.setAutoCommit(false);
                return connection;
            }
        };
    }

    /** A number, as a connection of its own sees it. */
    private static long committed(DataSource database, String sql) throws SQLException {
        try (Connection connection = database.getConnection(); ResultSet rs = connection.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static TransactionTemplate transactions(DataSource database) throws SQLException {
        try (Connection connection = database.getConnection()) {
            connection.createStatement().execute("create table orders (id bigint)");
            connection.commit();
        }
        return new TransactionTemplate(new DataSourceTransactionManager(database));
    }

    @Test
    void aGeneratorLeavesTheTransactionOfItsCallerAlone() throws SQLException {
        DataSource database = manualCommit();
        DataSource aware = new TransactionAwareDataSourceProxy(database);
        TransactionTemplate transactions = transactions(database);
        RUNNER.withBean("dataSource", DataSource.class, () -> aware).run(context -> {
            assertNull(context.getStartupFailure());
            IdGenerator order = context.getBean("order", IdGenerator.class);
            long issued = transactions.execute(status -> {
                new JdbcTemplate(aware).update("insert into orders values (1)");
                // The first id reserves its range on this thread.
                long id = order.generate();
                try {
                    assertEquals(0, committed(database, "select count(*) from orders"), "not committed half way");
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
                status.setRollbackOnly();
                return id;
            });
            assertEquals(0, committed(database, "select count(*) from orders"), "rolled back");
            assertThat("the range stays reserved", committed(database, "select next_value from cosid_range"), greaterThan(issued));
        });
    }

    @Test
    void theStoreGetsTheTargetOfATransactionAwareProxy() throws SQLException {
        DataSource database = manualCommit();
        DataSource aware = new TransactionAwareDataSourceProxy(new TransactionAwareDataSourceProxy(database));
        TransactionTemplate transactions = transactions(database);
        for (String[] choice : new String[][] {{}, {"cosid.stores.db.client=dataSource"}}) {
            RUNNER.withBean("dataSource", DataSource.class, () -> aware).withPropertyValues(choice).run(context -> {
                assertNull(context.getStartupFailure());
                Object client = CosIdStoreClients.resolve(context.getBean(RuntimeSpec.class), context.getBean(CosIdProperties.class),
                    context.getSourceApplicationContext().getBeanFactory(), "test").get("db");
                assertSame(database, client);
            });
        }
        // What a transaction of the caller cannot take back: a lease acquired and a key sealed in it.
        JdbcStore store = JdbcStore.of(database, Duration.ofSeconds(5));
        AcquireResult acquired = transactions.execute(status -> {
            status.setRollbackOnly();
            assertTrue(store.ranges().seal("sealed"));
            return store.slots().acquire("ns", new Owner("a", UUID.randomUUID()), 2, Duration.ofSeconds(30), Duration.ofSeconds(1), 0, OptionalInt.empty());
        });
        assertEquals(((AcquireResult.Acquired) acquired).lease().slot(), committed(database, "select slot from cosid_slot where owner_key = 'a'"));
        assertEquals(1, committed(database, "select count(*) from cosid_range where range_key = 'sealed' and sealed"));
    }

    @Test
    void aTransactionAwareProxyIsUnwrappedWithoutLookingItsClassUp() {
        // As in a native image, where a class without a hint is not found by its name.
        DataSource database = manualCommit();
        DataSource aware = new TransactionAwareDataSourceProxy(database);
        RUNNER.withClassLoader(new FilteredClassLoader(TransactionAwareDataSourceProxy.class))
            .withBean("dataSource", DataSource.class, () -> aware).run(context -> {
                assertNull(context.getStartupFailure());
                assertSame(database, CosIdStoreClients.resolve(context.getBean(RuntimeSpec.class), context.getBean(CosIdProperties.class),
                    context.getSourceApplicationContext().getBeanFactory(), "test").get("db"));
            });
    }

    @Test
    void aLazyProxyThatDeclaresAnotherModeThanItsPoolFailsTheOperation() throws SQLException {
        DataSource database = manualCommit();
        try (JdbcStore store = JdbcStore.of(database, Duration.ofSeconds(5))) {
            store.initSchema();
        }
        LazyConnectionDataSourceProxy lazy = new LazyConnectionDataSourceProxy();
        lazy.setTargetDataSource(database);
        lazy.setDefaultAutoCommit(true);
        JdbcStore store = JdbcStore.of(lazy, Duration.ofSeconds(5));
        assertThrows(JdbcStoreException.class, () -> store.ranges().seal("sealed"));
        assertEquals(0, committed(database, "select count(*) from cosid_range"));
    }

    @Test
    void aTransactionAwareProxyTheContextCannotUnwrapIsRefused() {
        DataSource database = manualCommit();
        DataSource aware = new TransactionAwareDataSourceProxy(database);
        DataSource behindAnother = new LazyConnectionDataSourceProxy(aware);
        for (DataSource refused : List.of(aware, behindAnother)) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcStore.of(refused, Duration.ofSeconds(5)));
            assertThat(failure.getMessage(), containsString(TransactionAwareDataSourceProxy.class.getName()));
        }
        RUNNER.withBean("dataSource", DataSource.class, () -> behindAnother).run(context -> {
            Throwable root = context.getStartupFailure();
            while (root.getCause() != null) {
                root = root.getCause();
            }
            assertThat(root.getMessage(), containsString("give it the target DataSource"));
        });
    }

    @Test
    void aLeaseIsCommittedOnAPoolOfAutoCommitFalse() throws SQLException {
        // Behind a proxy of Spring's that joins no transaction by itself, which the store gets as it is.
        DataSource lazy = new LazyConnectionDataSourceProxy(manualCommit());
        RUNNER.withBean("dataSource", DataSource.class, () -> lazy)
            .withPropertyValues("cosid.machine.leased.store=db", "cosid.generators.id.strategy=snowflake").run(context -> {
                assertNull(context.getStartupFailure());
                assertThat(context.getBean("id", IdGenerator.class).generate(), greaterThan(0L));
                assertEquals(1, committed(lazy, "select count(*) from cosid_slot where owner_key is not null"));
            });
    }
}
