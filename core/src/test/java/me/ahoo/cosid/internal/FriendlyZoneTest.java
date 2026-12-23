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
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.CosIdException;
import me.ahoo.cosid.codec.PartsCodec;
import me.ahoo.cosid.runtime.CodecSpec;
import me.ahoo.cosid.runtime.CosIdRuntime;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.MachineSpec;
import me.ahoo.cosid.runtime.PartsCodecSpec;
import me.ahoo.cosid.runtime.RuntimeOptions;
import me.ahoo.cosid.runtime.RuntimeSpec;
import me.ahoo.cosid.store.tck.ManualClock;
import me.ahoo.cosid.time.Layout;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Friendly text in a zone that sets its clocks back: refused for cosid80, whose id is only that text, and warned about
 * for snowflake (FriendlyOverlapTest shows the repeated text). The clock is in 2024 or earlier, so the transitions these
 * tests expect are history, not a forecast of the JDK's time zone data.
 */
class FriendlyZoneTest {
    private static final Instant SUMMER_2024 = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant WINTER_2024 = Instant.parse("2024-12-22T00:00:00Z");
    /** With the Unix epoch, for a clock before the epoch of the presets. */
    private static final Layout LAYOUT = new Layout(Instant.EPOCH, ChronoUnit.MILLIS, 41, 10, 12, 0);

    /**
     * The plan sees the zone of its own host only (FriendlyOverlapTest shows what the offset of one host does to another), so
     * the condition stands before the offset: nobody reads the offset without it.
     */
    private static String wayOut(String zone, String offset) {
        return "Set a fixed offset as the zone of the friendly codec, the same on every instance and not behind any host that issued ids, or it repeats"
            + " their texts: for hosts in [" + zone + "] that is \"" + offset + "\". If no zone was set, each host used its own system zone:"
            + " take the easternmost offset that any of them has in the year, \"+00:00\" (UTC) rather than \"-04:00\"";
    }

    private static GeneratorSpec cosId80(ZoneId zone) {
        return GeneratorSpec.CosId80.builder().codec(new PartsCodecSpec.Friendly(zone)).build();
    }

    private static GeneratorSpec snowflake(ZoneId zone, CodecSpec... decorations) {
        List<CodecSpec> codec = new ArrayList<>(List.of(new CodecSpec.Friendly(zone, true)));
        codec.addAll(List.of(decorations));
        return GeneratorSpec.Snowflake.builder().layout(LAYOUT).codec(codec).build();
    }

    private static RuntimeSpec spec(GeneratorSpec generator) {
        return RuntimeSpec.builder("app").machine(MachineSpec.Static.builder(1).build()).generator("token", generator).build();
    }

    private static RuntimeOptions at(Instant now) {
        return RuntimeOptions.builder().time(new ManualClock(now.toEpochMilli())).build();
    }

    private static RuntimePlan plan(GeneratorSpec generator, Instant now) {
        return RuntimePlan.of(spec(generator), at(now), new StoreProviders(List.of()));
    }

    private static String problem(GeneratorSpec generator, Instant now) {
        return assertThrows(CosIdException.class, () -> plan(generator, now)).getMessage();
    }

    private static List<String> warnings(Supplier<?> action) {
        Logger logger = (Logger) LoggerFactory.getLogger(RuntimePlan.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.get();
            return appender.list.stream().filter(event -> event.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
        }
    }

    @ParameterizedTest
    @CsvSource({
        // The next time the clocks go back, and the largest offset: not the one of the day.
        "America/New_York, 2024-06-01T00:00:00Z, 2024-11-03T02:00, 2024-11-03T01:00, -04:00",
        "America/New_York, 2024-12-22T00:00:00Z, 2025-11-02T02:00, 2025-11-02T01:00, -04:00",
        "Europe/Berlin, 2024-06-01T00:00:00Z, 2024-10-27T03:00, 2024-10-27T02:00, +02:00",
        "Europe/Berlin, 2024-12-22T00:00:00Z, 2025-10-26T03:00, 2025-10-26T02:00, +02:00",
        // Half an hour.
        "Australia/Lord_Howe, 2024-06-01T00:00:00Z, 2025-04-06T02:00, 2025-04-06T01:30, +11:00",
        // Behind for Ramadan only, and listed date by date instead of by a rule.
        "Africa/Casablanca, 2024-06-01T00:00:00Z, 2025-02-23T03:00, 2025-02-23T02:00, +01:00",
        // During Ramadan: the largest offset is in the listed changes only, neither in a rule nor the one of the day.
        "Africa/Casablanca, 2024-03-20T00:00:00Z, 2025-02-23T03:00, 2025-02-23T02:00, +01:00",
        // The last time, at a change of the standard time.
        "Europe/Moscow, 2014-10-25T21:59:59.999Z, 2014-10-26T02:00, 2014-10-26T01:00, +04:00",
        // Within the hour that repeats: what this hour issues can equal what the last one issued.
        "Europe/Moscow, 2014-10-25T22:00:00Z, 2014-10-26T02:00, 2014-10-26T01:00, +04:00",
        "Europe/Moscow, 2014-10-25T22:59:59.999Z, 2014-10-26T02:00, 2014-10-26T01:00, +04:00"})
    void aCosId80IsRefusedInAZoneThatSetsItsClocksBack(String zone, Instant now, String from, String to, String offset) {
        assertThat(problem(cosId80(ZoneId.of(zone)), now), allOf(
            containsString("generator [token]: a cosid80 id is only its text, but friendly text has no offset"),
            containsString("the zone [" + zone + "] (the system zone, if you set none)"),
            containsString("from " + from + " to " + to + ". " + wayOut(zone, offset))));
        // The way out starts, and the warning for snowflake names the same.
        plan(cosId80(ZoneId.of(offset)), now);
        assertThat(warnings(() -> plan(snowflake(ZoneId.of(zone)), now)), contains(allOf(
            containsString("Generator [token]: friendly text has no offset"),
            containsString("the zone [" + zone + "] (the system zone, if you set none)"),
            containsString("from " + from + " to " + to + ". " + wayOut(zone, offset)),
            containsString("The numeric ids stay unique, but an id kept only as text does not, as in a String field with @CosId"),
            containsString("Read texts written before the change with the old zone"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Z", "+00:00", "Asia/Shanghai", "+02:00", "-04:00", "Etc/GMT-2", "Europe/Moscow"})
    void aZoneThatNeverSetsItsClocksBackAgainIsTaken(String zone) {
        for (Instant now : List.of(SUMMER_2024, WINTER_2024)) {
            assertThat(plan(cosId80(ZoneId.of(zone)), now).generators().getFirst().codec() instanceof PartsCodec, is(true));
            assertThat(warnings(() -> plan(snowflake(ZoneId.of(zone)), now)), is(empty()));
        }
    }

    @Test
    void aZoneIsTakenOnceItsLastRepeatedHourIsOver() {
        // The hour from 01:00 repeats until 23:00Z; 2014 was the last time in Moscow.
        plan(cosId80(ZoneId.of("Europe/Moscow")), Instant.parse("2014-10-25T23:00:00Z"));
    }

    @Test
    void otherCodecsOfACosId80AndDisabledGeneratorsAreNotLookedAt() {
        ZoneId berlin = ZoneId.of("Europe/Berlin");
        plan(GeneratorSpec.CosId80.builder().build(), SUMMER_2024);
        // An application's own codec is its own business.
        plan(GeneratorSpec.CosId80.builder().codec(new PartsCodecSpec.Instance(PartsCodec.friendly(Layout.COSID_80, berlin))).build(), SUMMER_2024);
        plan(new GeneratorSpec.Disabled(cosId80(berlin)), SUMMER_2024);
        assertThat(warnings(() -> plan(new GeneratorSpec.Disabled(snowflake(berlin)), SUMMER_2024)), is(empty()));
    }

    @Test
    void theProblemIsListedWithTheOthers() {
        RuntimeSpec spec = RuntimeSpec.builder("app").generator("berlin", cosId80(ZoneId.of("Europe/Berlin")))
            .generator("utc", cosId80(ZoneOffset.UTC)).build();
        String message = assertThrows(CosIdException.class, () -> RuntimePlan.of(spec, at(SUMMER_2024), new StoreProviders(List.of()))).getMessage();
        assertThat(message, containsString("generator [berlin]: a cosid80 id is only its text"));
        assertThat(message, not(containsString("generator [utc]")));
        assertThat(message, containsString("need a machine slot, but the spec has no machine"));
    }

    @Test
    void aSnowflakeStartsWithOneWarning() {
        List<String> warnings = warnings(() -> {
            try (CosIdRuntime runtime = CosIdRuntime.start(
                spec(snowflake(ZoneId.of("America/New_York"), new CodecSpec.Prefix("T-"))), at(SUMMER_2024))) {
                String text = runtime.stringGenerator("token").generate();
                assertThat(text, containsString("T-20240531200000000-0001-"));
                return text;
            }
        });
        assertThat(warnings.toString(), warnings.size(), is(1));
    }

    @Test
    void aCosId80DoesNotStart() {
        CosIdException refused = assertThrows(CosIdException.class,
            () -> CosIdRuntime.start(spec(cosId80(ZoneId.of("America/New_York"))), at(SUMMER_2024)).close());
        assertThat(refused.getMessage(), containsString("the zone [America/New_York]"));
    }
}
