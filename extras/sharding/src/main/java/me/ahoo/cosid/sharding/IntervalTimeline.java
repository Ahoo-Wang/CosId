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

package me.ahoo.cosid.sharding;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Timeline-based interval sharding algorithm.
 *
 * <p>Distributes IDs across time-based intervals, where each interval
 * maps to a specific node. The intervals are calculated based on a
 * configured step size (e.g., daily, monthly).
 *
 * <p><img src="../doc-files/CosIdIntervalShardingAlgorithm.png" alt="CosIdIntervalShardingAlgorithm"></p>
 *
 * @author ahoo wang
 */
public class IntervalTimeline implements Sharding<LocalDateTime> {

    private final ShardingRange<LocalDateTime> effectiveInterval;
    private final IntervalStep step;
    private final Interval startInterval;
    private final Interval[] effectiveIntervals;
    private final String logicNamePrefix;
    private final DateTimeFormatter suffixFormatter;
    private final ExactCollection<String> effectiveNodes;

    /**
     * Creates an IntervalTimeline sharding algorithm.
     *
     * @param logicNamePrefix the prefix for node names
     * @param effectiveInterval the effective time range
     * @param step the interval step configuration
     * @param suffixFormatter formatter for interval suffixes
     */
    public IntervalTimeline(String logicNamePrefix, ShardingRange<LocalDateTime> effectiveInterval, IntervalStep step, DateTimeFormatter suffixFormatter) {
        this.effectiveInterval = effectiveInterval;
        this.step = step;
        this.logicNamePrefix = logicNamePrefix;
        this.suffixFormatter = suffixFormatter;
        this.effectiveIntervals = initIntervals(effectiveInterval, step, logicNamePrefix, suffixFormatter);
        if (this.effectiveIntervals.length == 0) {
            throw new IllegalArgumentException("The effective interval " + effectiveInterval + " holds no time.");
        }
        this.startInterval = this.effectiveIntervals[0];
        this.effectiveNodes = initEffectiveNodes(this.effectiveIntervals);
    }

    private static Interval[] initIntervals(ShardingRange<LocalDateTime> effectiveInterval, IntervalStep step, String logicNamePrefix, DateTimeFormatter suffixFormatter) {
        // The first and the last valid time (a LocalDateTime counts nanoseconds): an open endpoint on the start of an
        // interval excludes that whole interval, which holds no valid time.
        LocalDateTime first = effectiveInterval.lowerEndpoint();
        if (BoundType.OPEN.equals(effectiveInterval.lowerBoundType())) {
            first = first.plusNanos(1);
        }
        LocalDateTime last = effectiveInterval.upperEndpoint();
        if (BoundType.OPEN.equals(effectiveInterval.upperBoundType())) {
            last = last.minusNanos(1);
        }
        List<Interval> intervalList = new ArrayList<>();
        if (first.isAfter(last)) {
            return new Interval[0];
        }
        LocalDateTime lower = step.floorUnit(first);
        LocalDateTime upper = step.floorUnit(last);
        while (!lower.isAfter(upper)) {
            String nodeName = logicNamePrefix + lower.format(suffixFormatter);
            intervalList.add(new Interval(lower, nodeName));
            lower = step.next(lower);
        }
        return intervalList.toArray(new Interval[0]);
    }

    private static ExactCollection<String> initEffectiveNodes(Interval[] effectiveIntervals) {
        ExactCollection<String> effectiveNodes = new ExactCollection<>(effectiveIntervals.length);
        for (int i = 0; i < effectiveIntervals.length; i++) {
            effectiveNodes.add(i, effectiveIntervals[i].getNode());
        }
        return effectiveNodes;
    }

    /**
     * Gets the number of intervals.
     *
     * @return the number of intervals
     */
    public int size() {
        return effectiveIntervals.length;
    }

    /**
     * Checks if the given time is within the effective interval.
     *
     * @param time the time to check
     * @return true if within effective interval
     */
    public boolean contains(LocalDateTime time) {
        return effectiveInterval.contains(time);
    }

    /**
     * Gets the start interval.
     *
     * @return the start interval
     */
    public Interval getStartInterval() {
        return startInterval;
    }

    @Override
    public Collection<String> getEffectiveNodes() {
        return effectiveNodes;
    }

    @Override
    public String sharding(LocalDateTime shardingValue) {
        if (!contains(shardingValue)) {
            throw new IllegalArgumentException("Sharding value:[" + shardingValue + "]: out of bounds:[" + effectiveInterval + "].");
        }
        int offset = step.offsetUnit(startInterval.getLower(), shardingValue);
        return effectiveIntervals[offset].getNode();
    }

    @Override
    public Collection<String> sharding(ShardingRange<LocalDateTime> shardingValue) {

        if (shardingValue.isEmpty()) {
            return ExactCollection.empty();
        }
        if (!effectiveInterval.isConnected(shardingValue)) {
            return ExactCollection.empty();
        }
        if (ShardingRange.all().equals(shardingValue)) {
            return effectiveNodes;
        }

        int maxOffset = size() - 1;
        int lowerOffset = 0;
        int upperOffset = maxOffset;
        if (shardingValue.hasLowerBound()) {
            LocalDateTime lowerEndpoint = shardingValue.lowerEndpoint();
            if (!lowerEndpoint.isBefore(startInterval.getLower())) {
                lowerOffset = step.offsetUnit(startInterval.getLower(), lowerEndpoint);
            }
        }

        if (shardingValue.hasUpperBound()) {
            LocalDateTime upperEndpoint = shardingValue.upperEndpoint();
            if (!upperEndpoint.isAfter(effectiveInterval.upperEndpoint())) {
                // The open upper endpoint of the effective interval may start an interval it excludes: the last one.
                upperOffset = Math.min(step.offsetUnit(startInterval.getLower(), upperEndpoint), maxOffset);
                Interval lastInterval = effectiveIntervals[upperOffset];
                if (BoundType.OPEN.equals(shardingValue.upperBoundType())
                    && lastInterval.getLower().equals(upperEndpoint)) {
                    if (upperOffset == 0) {
                        return ExactCollection.empty();
                    }
                    upperOffset = upperOffset - 1;
                }
            }
        }

        if (lowerOffset > upperOffset) {
            return ExactCollection.empty();
        }

        Interval lastInterval = effectiveIntervals[upperOffset];

        if (lowerOffset == upperOffset) {
            return new ExactCollection<>(lastInterval.getNode());
        }

        if (lowerOffset == 0 && upperOffset == maxOffset) {
            return effectiveNodes;
        }

        final int nodeSize = upperOffset - lowerOffset + 1;

        ExactCollection<String> nodes = new ExactCollection<>(nodeSize);

        int idx = 0;
        while (lowerOffset <= upperOffset) {
            Interval interval = effectiveIntervals[lowerOffset];
            nodes.add(idx, interval.getNode());
            lowerOffset++;
            idx++;
        }
        return nodes;
    }

    /**
     * Represents a time interval with an associated node name.
     */
    public static class Interval {

        private final LocalDateTime lower;
        private final String node;

        /**
         * Creates an interval.
         *
         * @param lower the lower bound of the interval
         * @param node the associated node name
         */
        public Interval(LocalDateTime lower, String node) {
            this.lower = lower;
            this.node = node;
        }

        /**
         * Gets the lower bound.
         *
         * @return the lower bound
         */
        public LocalDateTime getLower() {
            return lower;
        }

        /**
         * Gets the node name.
         *
         * @return the node name
         */
        public String getNode() {
            return node;
        }
    }
}
