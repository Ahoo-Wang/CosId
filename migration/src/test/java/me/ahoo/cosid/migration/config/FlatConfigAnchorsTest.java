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

package me.ahoo.cosid.migration.config;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.MigrationAbortedException;

import org.junit.jupiter.api.Test;

/** A YAML merge key is refused rather than dropping the settings it inherits (#1543). */
class FlatConfigAnchorsTest {

    @Test
    void mergeKeyWithAliasIsRefused() {
        String yaml = """
            defaults: &ids
              epoch: 1546300800000
            cosid:
              snowflake:
                provider:
                  trade:
                    <<: *ids
            """;
        MigrationAbortedException e = assertThrows(MigrationAbortedException.class, () -> FlatConfig.ofYaml(yaml));
        assertThat(e.getMessage(), containsString("merge keys (<<)"));
    }

    @Test
    void directAliasReferenceIsRefused() {
        String yaml = """
            defaults: &epoch 1546300800000
            cosid:
              snowflake:
                provider:
                  trade:
                    epoch: *epoch
            """;
        MigrationAbortedException e = assertThrows(MigrationAbortedException.class, () -> FlatConfig.ofYaml(yaml));
        assertThat(e.getMessage(), containsString("aliases (*name)"));
    }
}
