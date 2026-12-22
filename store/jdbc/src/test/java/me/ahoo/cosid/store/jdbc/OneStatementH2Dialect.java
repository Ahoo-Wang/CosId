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

import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.OptionalLong;

/**
 * H2 with a reserve of one statement that writes and returns the new value, the shape of the PostgreSQL and SQL Server
 * dialects: nothing but the connection's mode commits it. Everything else is {@link JdbcDialects#H2}.
 */
final class OneStatementH2Dialect implements JdbcDialect {
    private final JdbcDialect h2 = JdbcDialects.H2;

    @Override
    public String name() {
        return "one-statement-h2";
    }

    @Override
    public boolean supports(DatabaseMetaData metaData) {
        return false;
    }

    @Override
    public List<String> schema(JdbcTables tables) {
        return h2.schema(tables);
    }

    @Override
    public String nowMillis() {
        return h2.nowMillis();
    }

    @Override
    public OptionalLong reserve(JdbcSession session, String key, long size, long initialOffset) throws SQLException {
        try (PreparedStatement merge = session.prepare("select next_value from final table (merge into " + session.tables().range() + " r"
            + " using (values (cast(? as varchar(255)))) k(range_key) on r.range_key = k.range_key"
            + " when matched and not r.sealed and r.next_value <= ? then update set next_value = r.next_value + ?"
            + " when not matched then insert (range_key, next_value) values (k.range_key, ?))")) {
            merge.setString(1, key);
            merge.setLong(2, Long.MAX_VALUE - size);
            merge.setLong(3, size);
            merge.setLong(4, initialOffset + size);
            try (ResultSet rs = merge.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        }
    }

    @Override
    public void provisionSlots(JdbcSession session, String namespace, int limit) throws SQLException {
        h2.provisionSlots(session, namespace, limit);
    }
}
