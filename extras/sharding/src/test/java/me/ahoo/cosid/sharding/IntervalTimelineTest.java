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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.stream.Stream;

class IntervalTimelineTest {
    static final LocalDateTime LOWER_DATE_TIME = LocalDateTime.of(2021, 1, 15, 12, 30);
    static final LocalDateTime UPPER_DATE_TIME = LocalDateTime.of(2022, 1, 15, 12, 30);
    static final String LOGIC_NAME = "table";
    static final DateTimeFormatter SUFFIX_FORMATTER = DateTimeFormatter.ofPattern("_yyyyMM");
    static final ExactCollection<String> ALL_NODES = new ExactCollection<>(
        "table_202101", "table_202102", "table_202103", "table_202104", "table_202105",
        "table_202106", "table_202107", "table_202108", "table_202109", "table_202110",
        "table_202111", "table_202112", "table_202201"
    );

    private IntervalTimeline intervalTimeline;

    @BeforeEach
    void setUp() {
        intervalTimeline = new IntervalTimeline(
            LOGIC_NAME,
            ShardingRange.closed(LOWER_DATE_TIME, UPPER_DATE_TIME),
            IntervalStep.of(ChronoUnit.MONTHS),
            SUFFIX_FORMATTER
        );
    }

    static Stream<Arguments> shardingArgsProvider() {
        return Stream.of(
            arguments(LOWER_DATE_TIME, "table_202101"),
            arguments(LocalDateTime.of(2021, 2, 14, 22, 0), "table_202102"),
            arguments(LocalDateTime.of(2021, 10, 1, 0, 0), "table_202110"),
            arguments(UPPER_DATE_TIME, "table_202201")
        );
    }

    @ParameterizedTest
    @MethodSource("shardingArgsProvider")
    void shardingShouldRoutePointToFlooredMonthlyNode(LocalDateTime dateTime, String expected) {
        assertEquals(expected, intervalTimeline.sharding(dateTime));
    }

    @Test
    void shardingShouldRejectPointOutsideEffectiveInterval() {
        IllegalArgumentException error = assertThrows(
            IllegalArgumentException.class,
            () -> intervalTimeline.sharding(LOWER_DATE_TIME.minusNanos(1))
        );

        assertTrue(error.getMessage().contains("out of bounds"));
    }

    static Stream<Arguments> shardingRangeArgsProvider() {
        return Stream.of(
            arguments(ShardingRange.all(), ALL_NODES),
            arguments(ShardingRange.closed(LOWER_DATE_TIME, UPPER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.closed(LocalDateTime.of(2021, 1, 1, 0, 0), LocalDateTime.of(2021, 2, 1, 0, 0)), new ExactCollection<>("table_202101", "table_202102")),
            arguments(ShardingRange.closed(LOWER_DATE_TIME.minusMonths(1), UPPER_DATE_TIME.plusMonths(1)), ALL_NODES),
            arguments(ShardingRange.closed(LocalDateTime.of(2021, 12, 1, 0, 0), LocalDateTime.of(2022, 2, 1, 0, 0)), new ExactCollection<>("table_202112", "table_202201")),
            arguments(ShardingRange.closedOpen(LOWER_DATE_TIME, UPPER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.openClosed(LOWER_DATE_TIME, UPPER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.greaterThan(LOWER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.atLeast(LOWER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.greaterThan(UPPER_DATE_TIME), new ExactCollection<>("table_202201")),
            arguments(ShardingRange.atLeast(UPPER_DATE_TIME), new ExactCollection<>("table_202201")),
            arguments(ShardingRange.greaterThan(LocalDateTime.of(2021, 12, 5, 0, 0)), new ExactCollection<>("table_202112", "table_202201")),
            arguments(ShardingRange.atLeast(LocalDateTime.of(2021, 12, 5, 0, 0)), new ExactCollection<>("table_202112", "table_202201")),
            arguments(ShardingRange.lessThan(LOWER_DATE_TIME), new ExactCollection<>("table_202101")),
            arguments(ShardingRange.atMost(LOWER_DATE_TIME), new ExactCollection<>("table_202101")),
            arguments(ShardingRange.lessThan(UPPER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.atMost(UPPER_DATE_TIME), ALL_NODES),
            arguments(ShardingRange.lessThan(LocalDateTime.of(2021, 5, 5, 0, 0)), new ExactCollection<>("table_202101", "table_202102", "table_202103", "table_202104", "table_202105")),
            arguments(ShardingRange.atMost(LocalDateTime.of(2021, 5, 5, 0, 0)), new ExactCollection<>("table_202101", "table_202102", "table_202103", "table_202104", "table_202105")),
            arguments(ShardingRange.open(LOWER_DATE_TIME.minusMonths(2), LOWER_DATE_TIME.minusMonths(1)), ExactCollection.empty()),
            arguments(ShardingRange.open(UPPER_DATE_TIME.plusMonths(1), UPPER_DATE_TIME.plusMonths(2)), ExactCollection.empty()),
            arguments(ShardingRange.closedOpen(LocalDateTime.of(2021, 5, 10, 0, 0), LocalDateTime.of(2021, 5, 10, 0, 0)), ExactCollection.empty()),
            arguments(ShardingRange.closedOpen(LocalDateTime.of(2021, 5, 1, 0, 0), LocalDateTime.of(2021, 5, 1, 0, 0)), ExactCollection.empty()),
            arguments(ShardingRange.openClosed(LocalDateTime.of(2021, 5, 1, 0, 0), LocalDateTime.of(2021, 5, 1, 0, 0)), ExactCollection.empty())
        );
    }

    @ParameterizedTest
    @MethodSource("shardingRangeArgsProvider")
    void shardingRangeShouldReturnOnlyConnectedMonthlyNodes(ShardingRange<LocalDateTime> shardingValue, Collection<String> expected) {
        assertEquals(expected, intervalTimeline.sharding(shardingValue));
    }

    // #1440: an open upper endpoint on the start of a month excludes that month, which holds no valid time.
    @Test
    void anOpenUpperEndpointOnAnIntervalStartExcludesThatInterval() {
        LocalDateTime start = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime end = start.plusMonths(1);
        ShardingRange<LocalDateTime> interval = ShardingRange.closedOpen(start, end);
        IntervalTimeline timeline = new IntervalTimeline("t_", interval, IntervalStep.of(ChronoUnit.MONTHS),
            DateTimeFormatter.ofPattern("yyyyMM"));
        ExactCollection<String> january = new ExactCollection<>("t_202601");

        assertFalse(timeline.contains(end));
        assertEquals(1, timeline.size());
        assertEquals(january, timeline.getEffectiveNodes());
        assertEquals(january, timeline.sharding(ShardingRange.all()));
        assertEquals(january, timeline.sharding(interval));
        assertEquals(january, timeline.sharding(ShardingRange.closed(start, end)));
        assertEquals(january, timeline.sharding(ShardingRange.atLeast(start)));
        assertEquals(ExactCollection.empty(), timeline.sharding(ShardingRange.atLeast(end)));
        assertEquals("t_202601", timeline.sharding(end.minusNanos(1)));
    }

    @Test
    void aClosedOrMidIntervalUpperEndpointKeepsItsInterval() {
        LocalDateTime start = LocalDateTime.of(2026, 1, 1, 0, 0);
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMM");
        IntervalStep months = IntervalStep.of(ChronoUnit.MONTHS);
        ExactCollection<String> both = new ExactCollection<>("t_202601", "t_202602");

        assertEquals(both, new IntervalTimeline("t_", ShardingRange.closed(start, start.plusMonths(1)), months, formatter)
            .getEffectiveNodes());
        assertEquals(both, new IntervalTimeline("t_", ShardingRange.closedOpen(start, start.plusMonths(1).plusNanos(1)), months,
            formatter).getEffectiveNodes());
        assertEquals(new ExactCollection<>("t_202601"),
            new IntervalTimeline("t_", ShardingRange.open(start.minusNanos(1), start.plusMonths(1)), months, formatter)
                .getEffectiveNodes());
    }

    @Test
    void anEffectiveIntervalWithoutTimeIsRejected() {
        LocalDateTime start = LocalDateTime.of(2026, 1, 1, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> new IntervalTimeline("t_", ShardingRange.closedOpen(start, start),
            IntervalStep.of(ChronoUnit.MONTHS), DateTimeFormatter.ofPattern("yyyyMM")));
    }

    @Test
    void metadataShouldExposeFlooredStartIntervalAndAllEffectiveNodes() {
        assertEquals(13, intervalTimeline.size());
        assertEquals(LocalDateTime.of(2021, 1, 1, 0, 0), intervalTimeline.getStartInterval().getLower());
        assertEquals("table_202101", intervalTimeline.getStartInterval().getNode());
        assertEquals(ALL_NODES, intervalTimeline.getEffectiveNodes());
        assertTrue(intervalTimeline.contains(LOWER_DATE_TIME));
        assertFalse(intervalTimeline.contains(LOWER_DATE_TIME.minusNanos(1)));
    }
}
