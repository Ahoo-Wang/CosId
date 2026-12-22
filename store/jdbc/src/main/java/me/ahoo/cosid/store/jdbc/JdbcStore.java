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

import me.ahoo.cosid.lease.SlotLeaseStore;
import me.ahoo.cosid.segment.RangeStore;
import me.ahoo.cosid.store.Store;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * The JDBC store (06-stores.md §2.1): ranges and slot leases over a {@link DataSource}, which should be pooled. Every
 * statement carries the store timeout as its {@code queryTimeout}. Closing the store does not close the data source.
 *
 * <p>The store commits its own writes, also on a pool of {@code autoCommit=false}: it switches the connection to
 * auto-commit for each operation and back. The data source must therefore not join transactions of the caller: Spring's
 * {@code TransactionAwareDataSourceProxy} is refused, and an operation whose connection does not take auto-commit, or
 * loses it with a statement, fails with a {@link JdbcStoreException}. A JTA data source is not supported all the same: a
 * connection that goes on reporting auto-commit in a transaction it joined is not recognised, and ids can be issued twice.
 *
 * <p>The tables are those of the dialect's {@code schema-*.sql}; {@link #initSchema()} creates them when missing, and
 * adds {@code cosid_namespace.slot_offset} to a table of 5.0.0-alpha.1. Without it, such a table still serves
 * namespaces of slot offset 0.
 */
public final class JdbcStore implements Store {
    /** The columns of the slot table's index of an acquire's own rows (R1-jdbc-01). */
    static final List<String> LAST_OWNER_INDEX_COLUMNS = List.of("namespace", "last_owner_key");
    private final Jdbc jdbc;
    private final JdbcRangeStore ranges;
    private final JdbcSlotLeaseStore slots;

    /**
     * A store on a database of the given dialect.
     *
     * @param dataSource the data source
     * @param dialect    the dialect of its database
     * @param tables     the table names
     * @param timeout    the timeout of each statement, rounded up to seconds; positive
     * @throws IllegalArgumentException if the data source is or wraps a {@code TransactionAwareDataSourceProxy}
     */
    public JdbcStore(DataSource dataSource, JdbcDialect dialect, JdbcTables tables, Duration timeout) {
        this(dataSource, dialect, tables, timeout, FetchPlan.STATEMENT);
    }

    /**
     * A store on a database of the given dialect, reserving ranges with the given plan.
     *
     * @param dataSource the data source
     * @param dialect    the dialect of its database
     * @param tables     the table names
     * @param timeout    the timeout of each statement, rounded up to seconds; positive
     * @param fetchPlan  how a reserve reads the value it wrote ({@code options.fetchPlan}, R1-jdbc-06)
     * @throws IllegalArgumentException if the data source is or wraps a {@code TransactionAwareDataSourceProxy}
     */
    public JdbcStore(DataSource dataSource, JdbcDialect dialect, JdbcTables tables, Duration timeout, FetchPlan fetchPlan) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(tables, "tables");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(fetchPlan, "fetchPlan");
        this.jdbc = new Jdbc(dataSource, dialect, tables, timeout, fetchPlan);
        this.ranges = new JdbcRangeStore(jdbc);
        this.slots = new JdbcSlotLeaseStore(jdbc);
    }

    /**
     * A store on the default tables, with the dialect detected from the database ({@link JdbcDialects#detect}).
     *
     * @param dataSource the data source
     * @param timeout    the timeout of each statement; positive
     * @return the store
     * @throws JdbcStoreException       if the database cannot be reached
     * @throws IllegalArgumentException if no dialect supports the database, or the data source is or wraps a
     *                                  {@code TransactionAwareDataSourceProxy}
     */
    public static JdbcStore of(DataSource dataSource, Duration timeout) {
        return new JdbcStore(dataSource, detect(dataSource, JdbcDialects.classLoader()), JdbcTables.DEFAULT, timeout);
    }

    static JdbcDialect detect(DataSource dataSource, ClassLoader classLoader) {
        try (Connection connection = dataSource.getConnection()) {
            return JdbcDialects.detect(connection, classLoader);
        } catch (SQLException e) {
            throw new JdbcStoreException("Detecting the JDBC dialect failed", e);
        }
    }

    /**
     * The dialect of the database.
     *
     * @return the dialect
     */
    public JdbcDialect dialect() {
        return jdbc.dialect;
    }

    /**
     * The table names.
     *
     * @return the table names
     */
    public JdbcTables tables() {
        return jdbc.tables;
    }

    /**
     * Creates the tables that do not exist ({@code options.initSchema}); existing tables are left as they are, except
     * that a {@code cosid_namespace} of 5.0.0-alpha.1 gets the {@code slot_offset} column it lacks
     * ({@link JdbcDialect#addColumn}; its rows read 0, the column default).
     *
     * @throws JdbcStoreException if a statement fails
     */
    public void initSchema() {
        jdbc.run("init schema", session -> {
            for (String ddl : jdbc.dialect.schema(jdbc.tables)) {
                try (Statement statement = session.connection().createStatement()) {
                    statement.setQueryTimeout(jdbc.queryTimeoutSeconds);
                    statement.execute(ddl);
                }
            }
            slots.addMissingColumns(session);
            addMissingIndex(session.connection(), jdbc.dialect, jdbc.tables, jdbc.queryTimeoutSeconds);
            return null;
        });
    }

    /**
     * Adds the slot table's index on {@code (namespace, last_owner_key)} (R1-jdbc-01) when the table lacks it, as a
     * table of 5.0.0-alpha.1 does; {@code initSchema} runs it, and so does the migration tool on its target. Idempotent:
     * when a concurrent caller created the index first, the failure is ignored.
     *
     * @param connection a connection that may create indexes
     * @param dialect    the dialect
     * @param tables     the tables
     * @throws SQLException if creating the index fails and it still does not exist
     */
    public static void addMissingIndex(Connection connection, JdbcDialect dialect, JdbcTables tables) throws SQLException {
        addMissingIndex(connection, dialect, tables, 0);
    }

    static void addMissingIndex(Connection connection, JdbcDialect dialect, JdbcTables tables, int queryTimeoutSeconds) throws SQLException {
        if (Jdbc.hasIndex(connection, tables.slot(), LAST_OWNER_INDEX_COLUMNS)) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            if (queryTimeoutSeconds > 0) {
                statement.setQueryTimeout(queryTimeoutSeconds);
            }
            statement.execute(dialect.createIndex(tables.slot(), tables.lastOwnerIndex(), LAST_OWNER_INDEX_COLUMNS));
        } catch (SQLException e) {
            if (!Jdbc.hasIndex(connection, tables.slot(), LAST_OWNER_INDEX_COLUMNS)) {
                throw e;
            }
        }
    }

    @Override
    public RangeStore ranges() {
        return ranges;
    }

    @Override
    public SlotLeaseStore slots() {
        return slots;
    }

    @Override
    public void close() {
    }
}
