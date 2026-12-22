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

import me.ahoo.cosid.store.StoreTimeoutException;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.sql.DataSource;

/**
 * What the range and slot stores share: the data source, the dialect, the tables and the timeout. Each operation
 * borrows one connection and gives it back as it found it.
 */
final class Jdbc {
    /** How often a statement the database chose as a deadlock victim runs again. */
    static final int RETRIES = 5;
    /** Spring's data source that hands out the connection of the caller's transaction, by name: the store knows no Spring. */
    private static final String TRANSACTION_AWARE = "org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy";
    final DataSource dataSource;
    final JdbcDialect dialect;
    final JdbcTables tables;
    final int queryTimeoutSeconds;
    final Duration timeout;
    final FetchPlan fetchPlan;

    Jdbc(DataSource dataSource, JdbcDialect dialect, JdbcTables tables, Duration timeout) {
        this(dataSource, dialect, tables, timeout, FetchPlan.STATEMENT);
    }

    Jdbc(DataSource dataSource, JdbcDialect dialect, JdbcTables tables, Duration timeout, FetchPlan fetchPlan) {
        this.dataSource = requireNotTransactionAware(dataSource);
        this.dialect = dialect;
        this.tables = tables;
        this.timeout = timeout;
        this.fetchPlan = fetchPlan;
        this.queryTimeoutSeconds = queryTimeoutSeconds(timeout);
    }

    /**
     * Refuses Spring's {@code TransactionAwareDataSourceProxy}, itself or behind a wrapper that says so: in a transaction
     * of the caller its connection is the caller's. Switching that to auto-commit would commit the caller's transaction
     * half way, and leaving it alone would let the caller's rollback take back ids already issued.
     */
    private static DataSource requireNotTransactionAware(DataSource dataSource) {
        if (isTransactionAware(dataSource)) {
            throw new IllegalArgumentException("The DataSource " + dataSource.getClass().getName() + " is or wraps a " + TRANSACTION_AWARE
                + ", which joins the caller's transaction, while the store commits its own writes: give it the target DataSource instead");
        }
        return dataSource;
    }

    private static boolean isTransactionAware(DataSource dataSource) {
        for (Class<?> type = dataSource.getClass(); type != null; type = type.getSuperclass()) {
            if (TRANSACTION_AWARE.equals(type.getName())) {
                return true;
            }
        }
        try {
            Class<?> type = Class.forName(TRANSACTION_AWARE, false, dataSource.getClass().getClassLoader());
            return dataSource.isWrapperFor(type) && type.isInstance(dataSource.unwrap(type));
        } catch (ClassNotFoundException | SQLException | RuntimeException | Error e) {
            // No Spring JDBC around, or a data source that cannot tell what it wraps: one before JDBC 4 has no such method, and
            // a stub may throw any Error (Kotlin's TODO()).
            return false;
        }
    }

    /**
     * {@code queryTimeout} has whole seconds: a timeout is rounded up. The timeout is positive, as {@code StoreConfig}
     * requires (R1-spi-04).
     */
    static int queryTimeoutSeconds(Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        long seconds = timeout.toSeconds() + (timeout.getNano() > 0 ? 1 : 0);
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    <T> T run(String operation, SessionWork<T> work) {
        return run(operation, null, -1, work);
    }

    /**
     * Runs {@code work} on a borrowed connection in auto-commit mode. The operation, {@code verb subject[/slot]}, names it
     * in errors only, so it is built only when one occurs (R1-jdbc-03).
     *
     * @param subject the key or namespace, or null
     * @param slot    the slot, or -1
     */
    <T> T run(String verb, String subject, int slot, SessionWork<T> work) {
        for (int attempt = 1; ; attempt++) {
            Connection connection = connection(verb, subject, slot);
            try (connection) {
                JdbcSession session = new JdbcSession(connection, tables, queryTimeoutSeconds);
                return connection.getAutoCommit() ? runCommitting(session, verb, subject, slot, work) : runSwitched(session, verb, subject, slot, work);
            } catch (SQLException e) {
                if (attempt < RETRIES && dialect.isRetryable(e)) {
                    continue;
                }
                if (dialect.isTimeout(e)) {
                    throw new StoreTimeoutException(operation(verb, subject, slot) + " timed out on " + dialect.name() + " after " + timeout, e);
                }
                throw new JdbcStoreException(operation(verb, subject, slot) + " failed on " + dialect.name(), e);
            }
        }
    }

    /**
     * Runs {@code work} on a connection in auto-commit mode, and fails when it left that mode meanwhile. A (JTA) connection
     * may join the caller's transaction only with its first statement, and a lazy one shows the mode of the physical
     * connection only then: the writes are not committed, so what they reserved must not be handed out. Nothing was, so
     * whatever becomes of them costs at most a gap.
     */
    private <T> T runCommitting(JdbcSession session, String verb, String subject, int slot, SessionWork<T> work) throws SQLException {
        T result = work.run(session);
        if (!session.connection().getAutoCommit()) {
            throw notAutoCommit(verb, subject, slot, new SQLException("auto-commit was on before the first statement and is off after it"));
        }
        return result;
    }

    /**
     * Runs {@code work} on a connection handed out with auto-commit off, as a pool of {@code autoCommit=false} does:
     * switches it to auto-commit for the work, and back. Otherwise the pool rolls the writes back when the connection is
     * closed, after their ids were handed out. A commit at the end would not do: the work relies on auto-commit, since its
     * compare-and-set loops read what others wrote meanwhile, a duplicate key must not abort a transaction it shares with
     * the statements after it (PostgreSQL), and {@link JdbcSession#transaction} opens its own.
     *
     * <p>A failure to switch back fails the operation although the work is committed, as in {@code transaction}: the caller
     * takes it for a lost response, whose retry costs at most a gap.
     */
    private <T> T runSwitched(JdbcSession session, String verb, String subject, int slot, SessionWork<T> work) throws SQLException {
        Connection connection = session.connection();
        try {
            connection.setAutoCommit(true);
        } catch (SQLException e) {
            throw notAutoCommit(verb, subject, slot, e);
        }
        Throwable failure = null;
        try {
            if (!connection.getAutoCommit()) {
                throw notAutoCommit(verb, subject, slot, new SQLException("setAutoCommit(true) had no effect"));
            }
            return runCommitting(session, verb, subject, slot, work);
        } catch (SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                connection.setAutoCommit(false);
            } catch (SQLException e) {
                if (failure == null) {
                    throw e;
                }
                failure.addSuppressed(e);
            }
        }
    }

    /**
     * The failure of a connection that does not take auto-commit, or does not keep it. Not an {@link SQLException}, so that
     * {@link #run} does not try again: a connection of a (JTA) transaction of the caller refuses it every time.
     */
    private JdbcStoreException notAutoCommit(String verb, String subject, int slot, SQLException cause) {
        return new JdbcStoreException(operation(verb, subject, slot) + " failed on " + dialect.name() + ": the connection is not in auto-commit mode,"
            + " so the store cannot commit its own writes. If the DataSource joins the caller's (JTA or Spring) transaction,"
            + " give the store a plain DataSource", cause);
    }

    static String operation(String verb, String subject, int slot) {
        if (subject == null) {
            return verb;
        }
        return slot < 0 ? verb + " " + subject : verb + " " + subject + "/" + slot;
    }

    /**
     * Borrows a connection. A pool that hands none out in time ({@link SQLTransientConnectionException}, a timeout,
     * or a connection exception of SQL state class {@code 08}) is a store timeout like a statement timeout.
     */
    private Connection connection(String verb, String subject, int slot) {
        try {
            return dataSource.getConnection();
        } catch (SQLException e) {
            if (isConnectionTimeout(e)) {
                throw new StoreTimeoutException(operation(verb, subject, slot) + " got no " + dialect.name() + " connection", e);
            }
            throw new JdbcStoreException(operation(verb, subject, slot) + " got no " + dialect.name() + " connection", e);
        }
    }

    boolean isConnectionTimeout(SQLException e) {
        String state = e.getSQLState();
        return e instanceof SQLTransientConnectionException || dialect.isTimeout(e) || state != null && state.startsWith("08");
    }

    /**
     * When an operation of several statements started now has to give up: {@code timeout} from now.
     */
    long deadline() {
        return System.nanoTime() + timeout.toNanos();
    }

    /**
     * Throws {@link StoreTimeoutException} once {@code deadline} has passed: a loop of statements that keeps losing
     * races, or a wait for another client, ends within the store timeout like a single statement does.
     */
    void checkDeadline(long deadline, String verb, String subject, int slot) {
        if (deadline != Long.MAX_VALUE && System.nanoTime() - deadline > 0) {
            throw new StoreTimeoutException(operation(verb, subject, slot) + " did not complete on " + dialect.name() + " within " + timeout);
        }
    }

    /**
     * Runs {@code work}, again when it fails with a duplicate key: two first uses of one key raced, and the loser
     * finds the row on the next try.
     */
    <T> T retryingDuplicates(JdbcSession.SqlWork<T> work) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.run();
            } catch (SQLException e) {
                if (attempt < RETRIES && dialect.isDuplicateKey(e)) {
                    continue;
                }
                throw e;
            }
        }
    }

    /**
     * The columns of a table as {@link DatabaseMetaData#getColumns} shows them, lower case; empty when it shows no such
     * table. A schema-qualified name ({@code s.t}) matches the table of that schema (or catalog: MySQL's databases);
     * an unqualified one the table of the current schema, or of any schema of the current catalog when the current
     * schema has none (a PostgreSQL {@code search_path} beyond its first schema). Names compare ignoring case: the
     * databases fold unquoted identifiers to upper (H2) or lower case (PostgreSQL).
     */
    static Set<String> columns(Connection connection, String table) throws SQLException {
        int dot = table.indexOf('.');
        String qualifier = dot < 0 ? null : table.substring(0, dot);
        String schema = qualifier == null ? connection.getSchema() : null;
        String name = table.substring(dot + 1);
        DatabaseMetaData metaData = connection.getMetaData();
        String pattern = foldIdentifier(metaData, name);
        Set<String> inSchema = new HashSet<>();
        Set<String> elsewhere = new HashSet<>();
        try (ResultSet rs = metaData.getColumns(qualifier == null ? connection.getCatalog() : null, null, pattern, null)) {
            while (rs.next()) {
                // The name is a pattern: "_" matches any character.
                if (!name.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                String column = rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                String tableSchema = rs.getString("TABLE_SCHEM");
                if (qualifier != null) {
                    if (qualifier.equalsIgnoreCase(tableSchema) || qualifier.equalsIgnoreCase(rs.getString("TABLE_CAT"))) {
                        inSchema.add(column);
                    }
                } else if (schema != null && schema.equalsIgnoreCase(tableSchema)) {
                    inSchema.add(column);
                } else {
                    elsewhere.add(column);
                }
            }
        }
        return qualifier != null || !inSchema.isEmpty() ? inSchema : elsewhere;
    }

    /**
     * Whether a table has an index whose leading columns are these, in this order, as
     * {@link DatabaseMetaData#getIndexInfo} shows it; the table is found as {@link #columns} finds it.
     */
    static boolean hasIndex(Connection connection, String table, List<String> leading) throws SQLException {
        int dot = table.indexOf('.');
        String qualifier = dot < 0 ? null : table.substring(0, dot);
        String schema = qualifier == null ? connection.getSchema() : null;
        String name = table.substring(dot + 1);
        DatabaseMetaData metaData = connection.getMetaData();
        String stored = foldIdentifier(metaData, name);
        Map<String, Map<Integer, String>> inSchema = new HashMap<>();
        Map<String, Map<Integer, String>> elsewhere = new HashMap<>();
        try (ResultSet rs = indexInfo(connection, metaData, qualifier, stored)) {
            while (rs.next()) {
                String column = rs.getString("COLUMN_NAME");
                if (column == null || !name.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                String tableSchema = rs.getString("TABLE_SCHEM");
                String index = tableSchema + "." + rs.getString("INDEX_NAME");
                Map<String, Map<Integer, String>> into;
                if (qualifier != null) {
                    if (!qualifier.equalsIgnoreCase(tableSchema) && !qualifier.equalsIgnoreCase(rs.getString("TABLE_CAT"))) {
                        continue;
                    }
                    into = inSchema;
                } else {
                    into = schema != null && schema.equalsIgnoreCase(tableSchema) ? inSchema : elsewhere;
                }
                into.computeIfAbsent(index, k -> new TreeMap<>()).put((int) rs.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
            }
        }
        for (Map<Integer, String> columns : (qualifier != null || !inSchema.isEmpty() ? inSchema : elsewhere).values()) {
            List<String> ordered = new ArrayList<>(columns.values());
            if (ordered.size() >= leading.size() && ordered.subList(0, leading.size()).equals(leading)) {
                return true;
            }
        }
        return false;
    }

    private static ResultSet indexInfo(Connection connection, DatabaseMetaData metaData, String qualifier, String stored) throws SQLException {
        if (qualifier == null) {
            return metaData.getIndexInfo(connection.getCatalog(), null, stored, false, true);
        }
        String storedQualifier = foldIdentifier(metaData, qualifier);
        String catalog = metaData.supportsSchemasInTableDefinitions() ? connection.getCatalog() : storedQualifier;
        return metaData.getIndexInfo(catalog, storedQualifier, stored, false, true);
    }

    private static String foldIdentifier(DatabaseMetaData metaData, String identifier) throws SQLException {
        if (metaData.storesUpperCaseIdentifiers()) {
            return identifier.toUpperCase(Locale.ROOT);
        }
        if (metaData.storesLowerCaseIdentifiers()) {
            return identifier.toLowerCase(Locale.ROOT);
        }
        return identifier;
    }

    @FunctionalInterface
    interface SessionWork<T> {
        T run(JdbcSession session) throws SQLException;
    }
}
