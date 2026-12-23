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

package me.ahoo.cosid.codec;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import me.ahoo.cosid.time.IdParts;
import me.ahoo.cosid.time.Layout;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Why a runtime refuses a cosid80 with friendly text in a zone that sets its clocks back, and why it recommends the
 * largest offset of the zone (03-core-model.md §1). The text format itself is a contract with 4.x and does not change:
 * these tests describe it, on the codecs alone.
 */
class FriendlyOverlapTest {
    private static final Duration DAY = Duration.ofDays(1);
    private static final int HOURS_OF_2025 = 365 * 24;

    private static IdParts parts(Layout layout, String instant) {
        return new IdParts(Instant.parse(instant).toEpochMilli() - layout.epoch().toEpochMilli(), 1, 1791);
    }

    private static long snowflake(String instant) {
        return Layout.SNOWFLAKE_MS.pack(parts(Layout.SNOWFLAKE_MS, instant).time(), 1, 7);
    }

    @Test
    void twoIdsOfTheRepeatedHourHaveOneText() {
        ZoneId newYork = ZoneId.of("America/New_York");
        PartsCodec cosId80 = PartsCodec.friendly(Layout.COSID_80, newYork);
        IdParts first = parts(Layout.COSID_80, "2026-11-01T05:14:35.606Z");
        IdParts second = parts(Layout.COSID_80, "2026-11-01T06:14:35.606Z");
        assertThat(first, is(not(second)));
        assertThat(cosId80.encode(first), is("20261101011435606-0000001-01791"));
        assertThat(cosId80.encode(second), is(cosId80.encode(first)));

        // A snowflake keeps two numbers; only their texts are one.
        long firstId = snowflake("2026-11-01T05:14:35.606Z");
        long secondId = snowflake("2026-11-01T06:14:35.606Z");
        Friendly friendly = Friendly.of(Layout.SNOWFLAKE_MS, newYork, true);
        assertThat(firstId, is(not(secondId)));
        assertThat(friendly.encode(firstId), is("20261101011435606-0001-0007"));
        assertThat(friendly.encode(secondId), is(friendly.encode(firstId)));

        // Half an hour on Lord Howe Island; a fixed offset keeps them apart.
        IdParts early = parts(Layout.COSID_80, "2026-04-04T14:40:00Z");
        IdParts late = parts(Layout.COSID_80, "2026-04-04T15:10:00Z");
        PartsCodec lordHowe = PartsCodec.friendly(Layout.COSID_80, ZoneId.of("Australia/Lord_Howe"));
        assertThat(lordHowe.encode(late), is(lordHowe.encode(early)));
        PartsCodec fixed = PartsCodec.friendly(Layout.COSID_80, ZoneOffset.ofHours(11));
        assertThat(fixed.encode(late), is(not(fixed.encode(early))));
    }

    /** The largest offset is never behind the zone, so no text comes back, whenever in the year the setting changes. */
    @Test
    void changingToTheLargestOffsetOfTheZoneRepeatsNoText() {
        Map<String, String> largest = Map.of("Europe/Berlin", "+02:00", "America/New_York", "-04:00", "Australia/Lord_Howe", "+11:00",
            "Africa/Casablanca", "+01:00");
        largest.forEach((zone, offset) -> assertThat(zone, repeatedTexts(ZoneId.of(zone), ZoneId.of(offset)), is(0)));
    }

    /** UTC is behind a zone east of it all year, and the smaller offset of a zone is behind it in summer. */
    @Test
    void changingToASmallerOffsetRepeatsTexts() {
        ZoneId berlin = ZoneId.of("Europe/Berlin");
        assertThat(repeatedTexts(berlin, ZoneOffset.UTC), is(HOURS_OF_2025));
        // The 210 days of summer time, 30 March to 26 October 2025.
        assertThat(repeatedTexts(berlin, ZoneOffset.ofHours(1)), is(210 * 24));
        // West of UTC the digits move ahead.
        assertThat(repeatedTexts(ZoneId.of("America/New_York"), ZoneOffset.UTC), is(0));
    }

    /**
     * A runtime knows the zone of its own host only, and without a zone set each host writes its own. So the offset must be
     * the largest of all hosts, and the same on all of them, even where no zone repeats an hour.
     */
    @Test
    void theOffsetOfOneHostRepeatsTextsOfAnotherAheadOfIt() {
        // The offset a host in New York is told, for one that ran in UTC.
        assertThat(repeatedTexts(ZoneOffset.UTC, ZoneOffset.ofHours(-4)), is(HOURS_OF_2025));
        // A slot that passes from a host in Shanghai to one in UTC.
        assertThat(repeatedTexts(ZoneId.of("Asia/Shanghai"), ZoneOffset.UTC), is(HOURS_OF_2025));
        // Hosts in New York and Los Angeles: the easternmost offset, not the one with the larger number.
        for (String zone : List.of("America/New_York", "America/Los_Angeles")) {
            assertThat(zone, repeatedTexts(ZoneId.of(zone), ZoneOffset.ofHours(-4)), is(0));
        }
        assertThat(repeatedTexts(ZoneId.of("America/New_York"), ZoneOffset.ofHours(-7)), is(HOURS_OF_2025));
    }

    /** So all instances change together: one that still has the zone must not take over the slot of one on the offset. */
    @Test
    void goingBackFromTheLargestOffsetToTheZoneRepeatsTextsInWinter() {
        // All of 2025 but the 210 days of summer time, when both write the same.
        assertThat(repeatedTexts(ZoneOffset.ofHours(2), ZoneId.of("Europe/Berlin")), is(HOURS_OF_2025 - 210 * 24));
    }

    /** The largest offset is ahead of the zone in winter: a text the zone wrote then is another id in it. */
    @Test
    void aTextWrittenBeforeTheChangeNeedsTheOldZone() {
        Friendly zone = Friendly.of(Layout.SNOWFLAKE_MS, ZoneId.of("Europe/Berlin"), true);
        Friendly largest = Friendly.of(Layout.SNOWFLAKE_MS, ZoneOffset.ofHours(2), true);
        long winter = snowflake("2026-12-22T10:00:00Z");
        assertThat(zone.decode(zone.encode(winter)), is(winter));
        assertThat(largest.decode(zone.encode(winter)), is(snowflake("2026-12-22T09:00:00Z")));
        long summer = snowflake("2026-06-22T10:00:00Z");
        assertThat(largest.decode(zone.encode(summer)), is(summer));
    }

    /** The hours of 2025 at which a change from {@code before} to {@code after} writes a text of the day before again. */
    private static int repeatedTexts(ZoneId before, ZoneId after) {
        PartsCodec old = PartsCodec.friendly(Layout.COSID_80, before);
        PartsCodec changed = PartsCodec.friendly(Layout.COSID_80, after);
        Instant start = Instant.parse("2025-01-01T00:00:00Z");
        int hours = 0;
        for (int hour = 0; hour < HOURS_OF_2025; hour++) {
            Instant change = start.plus(Duration.ofHours(hour));
            Set<String> texts = texts(old, change.minus(DAY), change);
            texts.retainAll(texts(changed, change, change.plus(DAY)));
            hours += texts.isEmpty() ? 0 : 1;
        }
        return hours;
    }

    /** The texts of one node and one sequence every half an hour in {@code [from, until)}. */
    private static Set<String> texts(PartsCodec codec, Instant from, Instant until) {
        Set<String> texts = new HashSet<>();
        for (Instant at = from; at.isBefore(until); at = at.plus(Duration.ofMinutes(30))) {
            texts.add(codec.encode(new IdParts(at.toEpochMilli(), 1, 1791)));
        }
        return texts;
    }
}
