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

import java.time.Duration;

/**
 * Sizes reservations by a time budget (04-segment.md §2): {@code min(maxBatch, roundUpToStep(rate * lookahead))}, at
 * least {@code step}. The rate is measured over windows of at least {@code lookahead}, so a short burst never
 * extrapolates a sub-lookahead range into a full lookahead of traffic, and decays exponentially across idle windows.
 * Not thread-safe: the generator calls it under its switch lock.
 */
public final class BatchSizer {
    private final long step;
    private final long maxBatch;
    private final double lookaheadMillis;
    /** Smoothed values per millisecond from completed windows; 0 before the first full window. */
    private double committedRate;
    /** Effective values per millisecond; 0 before the first record. */
    private double rate;
    /** Values consumed in the current incomplete window. */
    private long windowValues;
    /** Milliseconds elapsed in the current incomplete window. */
    private long windowElapsedMillis;
    private long batch;

    /**
     * A sizer that starts at {@code step}.
     *
     * @param step      the smallest reservation
     * @param maxBatch  the largest reservation, a multiple of {@code step}
     * @param lookahead how long the values at hand should last
     */
    public BatchSizer(long step, long maxBatch, Duration lookahead) {
        this.step = step;
        this.maxBatch = maxBatch;
        this.lookaheadMillis = lookahead.getSeconds() * 1_000.0 + lookahead.getNano() / 1_000_000.0;
        this.batch = step;
    }

    /**
     * The size of the next reservation.
     *
     * @return between {@code step} and {@code maxBatch}, a multiple of {@code step}
     */
    public long batch() {
        return batch;
    }

    public double rate() {
        return rate;
    }

    /**
     * The values the lookahead needs at the estimated rate, capped by {@code maxBatch}.
     *
     * @return {@code min(maxBatch, rate * lookahead)}, 0 before the first estimate
     */
    public long budget() {
        double budget = rate * lookaheadMillis;
        return budget >= maxBatch ? maxBatch : (long) budget;
    }

    /**
     * Records that {@code values} were used up in {@code elapsedMillis}.
     *
     * @param values        the number of values consumed
     * @param elapsedMillis how long it lasted; negative values count as zero
     * @return the previous batch size if the batch changed, otherwise {@code -1}
     */
    public long record(long values, long elapsedMillis) {
        if (lookaheadMillis <= 0.0) {
            return -1L;
        }
        long consumed = Math.max(0L, values);
        long elapsed = Math.max(0L, elapsedMillis);
        if (consumed == 0L && elapsed == 0L) {
            return -1L;
        }
        windowValues = saturatedAdd(windowValues, consumed);
        windowElapsedMillis = saturatedAdd(windowElapsedMillis, elapsed);
        if (windowElapsedMillis >= lookaheadMillis) {
            double sample = windowValues / (double) windowElapsedMillis;
            if (committedRate == 0.0) {
                committedRate = sample;
            } else {
                double decay = Math.pow(0.5, windowElapsedMillis / lookaheadMillis);
                committedRate = committedRate * decay + sample * (1.0 - decay);
            }
            windowValues = 0L;
            windowElapsedMillis = 0L;
            rate = committedRate;
        } else {
            double windowRate = windowValues / lookaheadMillis;
            rate = committedRate == 0.0 ? windowRate : Math.max(committedRate, (committedRate + windowRate) / 2.0);
        }
        long previous = batch;
        batch = sizeOf(rate * lookaheadMillis);
        return batch == previous ? -1L : previous;
    }

    private long sizeOf(double budget) {
        if (!(budget > step)) {
            return step;
        }
        if (budget >= maxBatch) {
            return maxBatch;
        }
        long steps = (long) Math.ceil(budget / step);
        return steps > maxBatch / step ? maxBatch : steps * step;
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }
}
