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
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;

import me.ahoo.cosid.codec.PartsCodec;
import me.ahoo.cosid.runtime.CodecSpec;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.PartsCodecSpec;
import me.ahoo.cosid.runtime.RuntimeSpec;
import me.ahoo.cosid.spring.autoconfigure.CosIdProperties;
import me.ahoo.cosid.spring.autoconfigure.CosIdSpecs;
import me.ahoo.cosid.time.IdParts;
import me.ahoo.cosid.time.Layout;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Friendly text in a zone that sets its clocks back: 5.0 refuses it for the CosIdGenerator, whose text is the id, so
 * {@code config} writes a fixed offset in which no text of 4.x comes again. The clock is in 2025 or earlier, so the changes
 * these tests expect are history, not a forecast of the JDK's time zone data: an update of it dropped the later ones of
 * Africa/Casablanca, and the zone is then rightly kept.
 */
class FriendlyZoneConversionTest {
    private static final Instant WINTER = Instant.parse("2024-12-22T12:00:00Z");
    private static final Instant SUMMER = Instant.parse("2024-07-01T12:00:00Z");

    @TempDir
    Path dir;

    private static ConfigConverter.Conversion convert(Instant now, String zone, String yaml) {
        return new ConfigConverter(ZoneId.of(zone), Clock.fixed(now, ZoneOffset.UTC)).convert(FlatConfig.ofYaml(yaml), null);
    }

    private static String cosid80(String zone) {
        return "cosid:\n  namespace: app\n  generator: { enabled: true, type: friendly" + (zone == null ? "" : ", zone-id: \"" + zone + "\"") + " }\n";
    }

    @SuppressWarnings("unchecked")
    private static Object zoneOf(ConfigConverter.Conversion conversion, String generator) {
        Map<String, Object> generators = (Map<String, Object>) ((Map<String, Object>) conversion.model().get("cosid")).get("generators");
        List<Map<String, Map<String, Object>>> codec = (List<Map<String, Map<String, Object>>>) ((Map<String, Object>) generators.get(generator)).get("codec");
        return codec.getFirst().get("friendly").get("zone");
    }

    /** The converted file as a 5.0 application binds it. */
    private RuntimeSpec bind(ConfigConverter.Conversion conversion) throws IOException {
        Path file = dir.resolve("application-5.yaml");
        conversion.write(file);
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("5", new FileSystemResource(file)).forEach(environment.getPropertySources()::addFirst);
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("COSID_SLOT", "5")));
        return CosIdSpecs.toSpec(Binder.get(environment).bindOrCreate(CosIdProperties.PREFIX, Bindable.of(CosIdProperties.class)), ZoneId.of("UTC"));
    }

    // Sydney and Lord Howe: +11:00 without quotes is the number 660 to a YAML 1.1 reader.
    @ParameterizedTest
    @CsvSource({"Europe/Berlin,+02:00", "America/New_York,-04:00", "Australia/Lord_Howe,+11:00", "Australia/Sydney,+11:00", "Africa/Casablanca,+01:00",
        "Europe/Dublin,+01:00", "America/St_Johns,-02:30"})
    void theCosIdGeneratorGetsTheLargestOffsetOfItsZone(String zone, String offset) throws IOException {
        for (Instant now : List.of(WINTER, SUMMER)) {
            ConfigConverter.Conversion conversion = convert(now, "UTC", cosid80(zone));
            assertThat(zoneOf(conversion, "cosid"), is(offset));
            assertThat(conversion.problems(), is(List.of()));
            assertThat(conversion.report(), hasItem(allOf(containsString("cosid.generator.type = friendly: its zone " + zone + " sets its clocks back"),
                containsString("written as the fixed offset " + offset + ", the largest it has"), containsString("ahead of the wall clock"))));
            GeneratorSpec.CosId80 bound = (GeneratorSpec.CosId80) bind(conversion).generators().get("cosid");
            assertThat(bound.codec(), is(new PartsCodecSpec.Friendly(ZoneId.of(offset), true)));
            // The zone of the server, where the configuration names none.
            conversion = convert(now, zone, cosid80(null));
            assertThat(zoneOf(conversion, "cosid"), is(offset));
            assertThat(conversion.report(), hasItem(containsString("its zone " + zone + " (the server's default, --zone) sets its clocks back")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Shanghai", "Asia/Tokyo", "America/Sao_Paulo", "+08:00", "+11:00", "GMT+8", "${TZ}"})
    void aZoneThatNeverGoesBackStays(String zone) {
        ConfigConverter.Conversion conversion = convert(WINTER, "UTC", cosid80(zone));
        assertThat(zoneOf(conversion, "cosid"), is(zone));
        assertThat(conversion.report(), not(hasItem(containsString("clocks back"))));
    }

    // Without a zone-id 4.x wrote in the zone of its servers, which this machine need not share, whatever its clocks do.
    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Shanghai", "Europe/Berlin"})
    void aZoneTakenForTheServersIsReported(String zone) {
        String line = "without cosid.generator.zone-id 4.x wrote the local time of its servers";
        assertThat(convert(WINTER, zone, cosid80(null)).report(), hasItem(allOf(containsString(line), containsString("the zone taken for theirs is " + zone + " "),
            containsString("convert again with --zone <their zone>"))));
        assertThat(convert(WINTER, "UTC", cosid80(zone)).report(), not(hasItem(containsString(line))));
    }

    // Said in spring, it named the autumn of the year after.
    @ParameterizedTest
    @CsvSource({"Europe/Berlin,2024-12-22T12:00:00Z,2025-10-26T01:00:00Z", "Europe/Berlin,2025-03-01T00:00:00Z,2025-10-26T01:00:00Z",
        "Europe/Berlin,2025-07-01T00:00:00Z,2025-10-26T01:00:00Z", "Europe/Berlin,2025-10-26T01:30:00Z,2025-10-26T01:00:00Z",
        "Europe/Berlin,2025-10-26T02:00:00Z,2026-10-25T01:00:00Z", "America/New_York,2025-03-01T00:00:00Z,2025-11-02T06:00:00Z",
        "Australia/Sydney,2025-01-01T00:00:00Z,2025-04-05T16:00:00Z", "Australia/Sydney,2025-05-01T00:00:00Z,2026-04-04T16:00:00Z"})
    void theReportNamesTheNextTimeTheClocksGoBack(String zone, String now, String back) {
        String snowflake = "cosid:\n  namespace: app\n  snowflake: { enabled: true, zone-id: " + zone
            + ", share: { converter: { type: snowflake_friendly } } }\n";
        for (String yaml : List.of(cosid80(zone), snowflake)) {
            assertThat(convert(Instant.parse(now), "UTC", yaml).report(), hasItem(containsString(zone + " sets its clocks back, next at " + back)));
        }
    }

    @Test
    void theClockDecidesWhatIsPast() {
        // Brazil gave up summer time in 2019: its last clocks went back on 2019-02-17T02:00Z, from -02:00 to -03:00.
        String zone = "America/Sao_Paulo";
        assertThat(zoneOf(convert(Instant.parse("2018-06-01T00:00:00Z"), "UTC", cosid80(zone)), "cosid"), is("-02:00"));
        // In the hour that comes twice, and with the offset just given up still the larger one.
        assertThat(zoneOf(convert(Instant.parse("2019-02-17T02:30:00Z"), "UTC", cosid80(zone)), "cosid"), is("-02:00"));
        assertThat(zoneOf(convert(Instant.parse("2019-02-17T03:00:00Z"), "UTC", cosid80(zone)), "cosid"), is(zone));
    }

    // Whenever 5.0 takes over, the local digits move forward: no text of the offset is one the zone wrote before.
    @ParameterizedTest
    @ValueSource(strings = {"Europe/Berlin", "America/New_York", "Australia/Lord_Howe", "Africa/Casablanca", "Europe/Dublin", "America/St_Johns"})
    void noTextOfTheOffsetIsOneTheZoneWroteBefore(String zone) {
        Layout layout = Layout.COSID_80;
        PartsCodec legacy = PartsCodec.friendly(layout, ZoneId.of(zone));
        for (Instant change = SUMMER; change.isBefore(SUMMER.plus(Duration.ofDays(800))); change = change.plus(Duration.ofMinutes(30))) {
            PartsCodec written = PartsCodec.friendly(layout, ZoneId.of(String.valueOf(zoneOf(convert(change, "UTC", cosid80(zone)), "cosid"))));
            String first = written.encode(new IdParts(change.toEpochMilli(), 0, 0));
            for (long before = 1; before < Duration.ofHours(3).toMillis(); before += 600_000) {
                assertThat("at " + change, legacy.encode(new IdParts(change.toEpochMilli() - before, 0, 0)), lessThan(first));
            }
        }
    }

    // Back in its own zone 4.x is an hour behind the texts 5.0 wrote in winter: the guide has it started in the offset.
    @Test
    void aRollbackKeepsTheOffset() {
        Layout layout = Layout.COSID_80;
        ConfigConverter.Conversion conversion = convert(WINTER, "UTC", cosid80("Europe/Berlin"));
        PartsCodec written = PartsCodec.friendly(layout, ZoneId.of(String.valueOf(zoneOf(conversion, "cosid"))));
        IdParts of5 = new IdParts(WINTER.toEpochMilli(), 7, 9);
        IdParts hourLater = new IdParts(WINTER.plus(Duration.ofHours(1)).toEpochMilli(), 7, 9);
        assertThat(PartsCodec.friendly(layout, ZoneId.of("Europe/Berlin")).encode(hourLater), is(written.encode(of5)));
        assertThat(conversion.report(), hasItem(containsString("go back to 4.x, set its cosid.generator.zone-id to +02:00 first (in quotes in YAML, without them in"
            + " .properties)")));
    }

    @Test
    void utcWouldWriteTextsOfAnEasternZoneAgain() {
        Layout layout = Layout.COSID_80;
        IdParts of4x = new IdParts(SUMMER.toEpochMilli(), 7, 9);
        IdParts twoHoursLater = new IdParts(SUMMER.plus(Duration.ofHours(2)).toEpochMilli(), 7, 9);
        assertThat(PartsCodec.friendly(layout, ZoneOffset.UTC).encode(twoHoursLater), is(PartsCodec.friendly(layout, ZoneId.of("Europe/Berlin")).encode(of4x)));
    }

    @Test
    void aSnowflakeKeepsItsZoneAndIsReported() throws IOException {
        String yaml = "cosid:\n  namespace: app\n  snowflake:\n    enabled: true\n%s    share: { converter: { type: snowflake_friendly } }\n";
        for (String zone : List.of("Europe/Berlin", "Australia/Sydney")) {
            for (ConfigConverter.Conversion conversion : List.of(convert(WINTER, "UTC", yaml.formatted("    zone-id: " + zone + "\n")),
                convert(WINTER, zone, yaml.formatted("")))) {
                assertThat(zoneOf(conversion, "default"), is(zone));
                assertThat(conversion.report(), hasItem(allOf(containsString("the numeric id stays unique"),
                    containsString("the fixed offset " + ("Europe/Berlin".equals(zone) ? "+02:00" : "+11:00") + ", the largest it has, and read texts written"
                        + " before with the old zone: with the new one, some decode to other ids"),
                    containsString("cosid.snowflake.share.converter: " + zone + " sets its clocks back, next at 2025-"))));
                assertThat(((GeneratorSpec.Snowflake) bind(conversion).generators().get("default")).codec(),
                    is(List.of(new CodecSpec.Friendly(ZoneId.of(zone), false))));
            }
        }
        assertThat(convert(WINTER, "UTC", yaml.formatted("    zone-id: Asia/Shanghai\n")).report(), not(hasItem(containsString("clocks back"))));
    }
}
