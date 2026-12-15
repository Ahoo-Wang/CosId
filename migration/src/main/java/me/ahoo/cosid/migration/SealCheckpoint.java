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

package me.ahoo.cosid.migration;

import java.util.Map;

/**
 * The seal checkpoint written alongside {@code apply-result.json} as {@code apply} seals each 4.x segment, so a rerun
 * after an interruption skips only segments that this exact plan's earlier run actually sealed (never inferring a prior
 * seal from the 4.x counter value alone).
 *
 * @param format     {@value #FORMAT}
 * @param planSha256 the SHA-256 of the plan file being applied
 * @param namespace  the namespace of the plan
 * @param seals      4.x key ({@code {sourceNamespace}.{sourceName}}) to its recorded seal
 */
public record SealCheckpoint(String format, String planSha256, String namespace, Map<String, Entry> seals) {
    public static final String FORMAT = "cosid-migration-seals/1";

    public SealCheckpoint {
        seals = seals == null ? Map.of() : Map.copyOf(seals);
    }

    /**
     * One recorded 4.x segment seal.
     *
     * @param sourceNamespace the 4.x namespace
     * @param sourceName      the 4.x segment name
     * @param lastMaxId       the largest value 4.x reserved before the seal ({@code sealedAt - sealGap})
     * @param sealGap         the gap added by the seal
     * @param sealedAt        the 4.x value returned by the atomic seal
     */
    public record Entry(String sourceNamespace, String sourceName, long lastMaxId, long sealGap, long sealedAt) {
    }
}
