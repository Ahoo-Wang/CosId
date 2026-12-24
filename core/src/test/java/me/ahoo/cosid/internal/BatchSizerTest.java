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

package me.ahoo.cosid.internal;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

import org.junit.jupiter.api.Test;

import java.time.Duration;

class BatchSizerTest {

    @Test
    void singleSubMillisecondRangeDoesNotExtrapolateToFullLookahead() {
        BatchSizer sizer = new BatchSizer(100, 1_048_600, Duration.ofSeconds(1));
        assertThat(sizer.batch(), is(100L));
        assertThat(sizer.budget(), is(0L));

        assertThat(sizer.record(100, 0), is(-1L));
        assertThat(sizer.batch(), is(100L));
        assertThat(sizer.budget(), is(100L));

        assertThat(sizer.record(100, 1), is(100L));
        assertThat(sizer.batch(), is(200L));
        assertThat(sizer.budget(), is(200L));
    }

    @Test
    void budgetIsCappedByMaxBatch() {
        BatchSizer sizer = new BatchSizer(100, 1_000, Duration.ofSeconds(1));
        sizer.record(100_000, 1_000);
        assertThat(sizer.batch(), is(1_000L));
        assertThat(sizer.budget(), is(1_000L));
    }

    @Test
    void sustainedHighRateRampsUpSmoothlyAndConverges() {
        BatchSizer sizer = new BatchSizer(100, 1_048_600, Duration.ofSeconds(1));
        long previous = sizer.batch();
        // Sustained 100 values/ms = 100_000/s: ramps up without overshooting, then converges to 100_000.
        long totalValues = 0;
        long totalMillis = 0;
        while (totalMillis < 5_000) {
            long size = sizer.batch();
            long elapsed = Math.max(1L, size / 100);
            sizer.record(size, elapsed);
            totalValues += size;
            totalMillis += elapsed;
            assertThat(sizer.batch(), lessThanOrEqualTo(100_000L));
            assertThat(sizer.batch(), greaterThanOrEqualTo(previous));
            previous = sizer.batch();
        }
        assertThat(totalValues, greaterThan(100_000L));
        assertThat(sizer.batch(), is(100_000L));
        assertThat(sizer.budget(), is(100_000L));
    }

    @Test
    void tightBurstAfterIdleDoesNotExplode() {
        BatchSizer sizer = new BatchSizer(100, 1_048_600, Duration.ofSeconds(1));
        // Quiet period: 100 values over 10 seconds -> 0.01/ms.
        sizer.record(100, 10_000);
        assertThat(sizer.batch(), is(100L));
        // Sudden tight burst of two ranges in <1ms.
        sizer.record(100, 0);
        assertThat(sizer.batch(), is(100L));
        sizer.record(100, 0);
        assertThat(sizer.batch(), lessThanOrEqualTo(200L));
        assertThat(sizer.budget(), lessThanOrEqualTo(200L));
    }

    @Test
    void idleWindowDecaysInflatedRateImmediately() {
        BatchSizer sizer = new BatchSizer(100, 10_000, Duration.ofSeconds(1));
        // Establish 10/ms = 10_000/s.
        sizer.record(10_000, 1_000);
        assertThat(sizer.batch(), is(10_000L));
        // Next 10_000 values take 60 seconds (60x lookahead) -> rate decays to ~0.167/ms.
        long previous = sizer.record(10_000, 60_000);
        assertThat(previous, is(10_000L));
        assertThat(sizer.batch(), is(200L));
        // Another slow range brings it back to the floor.
        sizer.record(200, 60_000);
        assertThat(sizer.batch(), is(100L));
    }

    @Test
    void zeroConsumedAcrossLongIdleDecaysRateToStep() {
        BatchSizer sizer = new BatchSizer(100, 10_000, Duration.ofSeconds(1));
        sizer.record(10_000, 1_000);
        assertThat(sizer.batch(), is(10_000L));

        long previous = sizer.record(0, 20_000);
        assertThat(previous, is(10_000L));
        assertThat(sizer.batch(), is(100L));
        assertThat(sizer.budget(), lessThan(100L));
    }

    @Test
    void slowdownConvergesSmoothly() {
        BatchSizer sizer = new BatchSizer(100, 100_000, Duration.ofSeconds(1));
        sizer.record(10_000, 1_000);
        assertThat(sizer.batch(), is(10_000L));
        // Traffic halves to 5/ms: 10_000 values take 2_000ms.
        sizer.record(10_000, 2_000);
        assertThat(sizer.batch(), lessThan(10_000L));
        assertThat(sizer.batch(), greaterThanOrEqualTo(5_000L));
        for (int i = 0; i < 10; i++) {
            long size = sizer.batch();
            sizer.record(size, size / 5);
        }
        // Budget converges asymptotically from above toward 5_000, so ceiling to step lands within one step.
        assertThat(sizer.budget(), lessThanOrEqualTo(5_010L));
        assertThat(sizer.budget(), greaterThanOrEqualTo(5_000L));
        assertThat(sizer.batch(), lessThanOrEqualTo(5_100L));
        assertThat(sizer.batch(), greaterThanOrEqualTo(5_000L));
    }

    @Test
    void zeroLookaheadNegativeElapsedSubMillisecondAndLargeValuesAreSafe() {
        BatchSizer disabled = new BatchSizer(100, 10_000, Duration.ZERO);
        assertThat(disabled.record(100, 0), is(-1L));
        assertThat(disabled.batch(), is(100L));
        assertThat(disabled.budget(), is(0L));

        BatchSizer regression = new BatchSizer(100, 10_000, Duration.ofSeconds(1));
        assertThat(regression.record(0, 0), is(-1L));
        assertThat(regression.record(100, -50), is(-1L));
        assertThat(regression.batch(), is(100L));
        assertThat(Double.isFinite(regression.rate()), is(true));

        BatchSizer subMillis = new BatchSizer(100, 10_000, Duration.ofNanos(500_000));
        subMillis.record(100, 0);
        assertThat(subMillis.batch(), is(100L));
        subMillis.record(1_000, 1);
        assertThat(subMillis.batch(), lessThanOrEqualTo(10_000L));
        assertThat(subMillis.budget(), lessThanOrEqualTo(10_000L));

        long hugeStep = Long.MAX_VALUE / 4;
        BatchSizer huge = new BatchSizer(hugeStep, hugeStep * 2, Duration.ofDays(365_000));
        huge.record(hugeStep, 0);
        huge.record(hugeStep, 0);
        huge.record(hugeStep, 0);
        assertThat(huge.batch(), lessThanOrEqualTo(hugeStep * 2));
        assertThat(huge.budget(), lessThanOrEqualTo(hugeStep * 2));
    }
}
