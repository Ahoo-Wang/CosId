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

import me.ahoo.cosid.segment.RangeStore;
import me.ahoo.cosid.store.tck.RangeStoreContract;

/**
 * The range contract over a pool of {@code autoCommit=false} with a reserve of one statement, as every dialect but H2's
 * has one ({@link OneStatementH2Dialect}): H2's own runs in a transaction it commits itself.
 */
class H2OneStatementManualCommitRangeStoreContractTest extends RangeStoreContract {
    @Override
    protected RangeStore newStore() {
        return new JdbcStore(TestDatabase.H2.manualCommitDataSource(), new OneStatementH2Dialect(), JdbcTables.DEFAULT, TestDatabase.TIMEOUT).ranges();
    }
}
