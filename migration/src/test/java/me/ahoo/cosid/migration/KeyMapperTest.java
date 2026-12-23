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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import me.ahoo.cosid.store.StoreKeys;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

class KeyMapperTest {
    private final KeyMapper mapper = new KeyMapper("app", Map.of("legacy", "renamed"), Map.of("dashed", "yyyy-MM-dd", "short", "yyMM", "year2", "yy"));

    @Test
    void plainSegmentsKeepTheirName() {
        KeyMapper.Mapping mapping = mapper.map("order");
        assertThat(mapping.mapped(), is(true));
        assertThat(mapping.targetKey(), is("app/order"));
        assertThat(mapping.period(), nullValue());
        assertThat(mapper.map("a.b").targetKey(), is("app/a.b"));
    }

    @Test
    void theShareIsTheDefaultGeneratorAndRenamesApply() {
        assertThat(mapper.map("__share__").targetKey(), is("app/default"));
        assertThat(mapper.map("legacy").targetKey(), is("app/renamed"));
        assertThat(new KeyMapper("app", Map.of("__share__", "segment-share"), Map.of()).map("__share__").targetKey(), is("app/segment-share"));
    }

    @Test
    void groupKeysOfThePresetsMapToPeriodKeys() {
        assertThat(mapper.map("bill@2026").targetKey(), is("app/bill/2026"));
        assertThat(mapper.map("bill@2026").period(), is("YEAR"));
        assertThat(mapper.map("bill@202610").period(), is("YEAR_MONTH"));
        assertThat(mapper.map("bill@20261026").targetKey(), is("app/bill/20261026"));
        assertThat(mapper.map("bill@20261026").period(), is("YEAR_MONTH_DAY"));
    }

    @Test
    void otherGroupKeysNeedTheirPattern() {
        assertThat(mapper.map("bill@20261332").mapped(), is(false));
        assertThat(mapper.map("bill@26-10").problem(), containsString("--group-pattern bill="));
        assertThat(mapper.map("dashed@2026-10-26").targetKey(), is("app/dashed/20261026"));
        assertThat(mapper.map("short@2610").targetKey(), is("app/short/202610"));
        assertThat(mapper.map("year2@26").targetKey(), is("app/year2/2026"));
        assertThat(mapper.map("dashed@20261026").mapped(), is(false));
    }

    // 2612 is December 2026 in yyMM and no year; as [app/order/2612] it is a key 5.0 never opens.
    @Test
    void aKeyWithoutAPatternIsAPeriodOnlyInAYearOfCosId() {
        for (String groupKey : new String[] {"2612", "261211", "26121109", "2012", "2100", "210001", "21000101", "0000"}) {
            KeyMapper.Mapping mapping = mapper.map("bill@" + groupKey);
            assertThat(groupKey, mapping.mapped(), is(false));
            assertThat(mapping.problem(), containsString("; name its 4.x pattern with --group-pattern bill=<pattern>"));
        }
        assertThat(mapper.map("bill@2612").problem(), containsString("group key [2612] reads as a period of the year 2612, outside 2013 to 2099"));
        // A named pattern is taken at its word, whatever the year.
        assertThat(new KeyMapper("app", Map.of(), Map.of("bill", "yyyy")).map("bill@2612").targetKey(), is("app/bill/2612"));
        assertThat(new KeyMapper("app", Map.of(), Map.of("bill", "yyyyMMdd")).map("bill@21000101").targetKey(), is("app/bill/21000101"));
    }

    @Test
    void noKeyOfATwoDigitYearLooksLikeAPeriod() {
        List<String> taken = new ArrayList<>();
        for (int yy = 0; yy <= 99; yy++) {
            for (int month = 1; month <= 12; month++) {
                String yyMM = String.format(Locale.ROOT, "%02d%02d", yy, month);
                addIfTaken(yyMM, taken);
                for (int day = 1; day <= 31; day++) {
                    String yyMMdd = yyMM + String.format(Locale.ROOT, "%02d", day);
                    addIfTaken(yyMMdd, taken);
                    for (int hour = 0; hour < 24; hour++) {
                        addIfTaken(yyMMdd + (char) ('0' + hour / 10) + (char) ('0' + hour % 10), taken);
                    }
                }
            }
        }
        assertThat(taken, empty());
    }

    private static void addIfTaken(String groupKey, List<String> taken) {
        try {
            KeyMapper.guess(groupKey);
            taken.add(groupKey);
        } catch (IllegalArgumentException refused) {
            // As it should be.
        }
    }

    @Test
    void everyPresetKeyOfThoseYearsIsAPeriod() {
        for (LocalDate day = LocalDate.of(2013, 1, 1); day.getYear() < 2100; day = day.plusDays(1)) {
            String key = day.format(DateTimeFormatter.BASIC_ISO_DATE);
            assertThat(KeyMapper.guess(key)[0], is("YEAR_MONTH_DAY"));
            assertThat(KeyMapper.guess(key.substring(0, 6))[0], is("YEAR_MONTH"));
            assertThat(KeyMapper.guess(key.substring(0, 4))[0], is("YEAR"));
        }
    }

    // #1457: the granularity is what the parsed key holds, never a letter inside quoted text.
    @Test
    void quotedTextInAPatternIsNoField() {
        KeyMapper quoted = new KeyMapper("app", Map.of(), Map.of("year", "yyyy'-period'", "mark", "yyyy'M'", "month", "yyyyMM'd'", "day", "yyyy-MM-dd"));
        KeyMapper.Mapping year = quoted.map("year@2026-period");
        assertThat(year.problem(), nullValue());
        assertThat(year.targetKey(), is("app/year/2026"));
        assertThat(year.period(), is("YEAR"));
        assertThat(quoted.map("mark@2026M").targetKey(), is("app/mark/2026"));
        assertThat(quoted.map("month@202611d").targetKey(), is("app/month/202611"));
        assertThat(quoted.map("month@202611d").period(), is("YEAR_MONTH"));
        assertThat(quoted.map("day@2026-11-08").targetKey(), is("app/day/20261108"));
    }

    // #1480: 4.x formatted text in its JVM's default format locale; --group-locale names it.
    @Test
    void textOfAPatternReadsInTheGroupLocale() {
        Map<String, String> patterns = Map.of("order", "yyyy-MMM");
        assertThat(new KeyMapper("app", Map.of(), patterns).map("order@2026-Nov").targetKey(), is("app/order/202611"));
        assertThat(new KeyMapper("app", Map.of(), patterns, Locale.ENGLISH).map("order@2026-Nov").targetKey(), is("app/order/202611"));
        assertThat(new KeyMapper("app", Map.of(), patterns, Locale.FRANCE).map("order@2026-nov.").targetKey(), is("app/order/202611"));
        KeyMapper.Mapping root = new KeyMapper("app", Map.of(), patterns).map("order@2026-nov.");
        assertThat(root.mapped(), is(false));
        assertThat(root.problem(), containsString("does not read with the 4.x pattern [yyyy-MMM] in the root locale"));
        assertThat(root.problem(), containsString("--group-locale <tag>"));
        // Numbers read alike in every locale.
        assertThat(new KeyMapper("app", Map.of(), Map.of("order", "yyyy-MM"), Locale.FRANCE).map("order@2026-11").targetKey(), is("app/order/202611"));
    }

    @Test
    void namesWith5ForbiddenCharactersAreNotMigrated() {
        assertThat(mapper.map("a/b").mapped(), is(false));
        assertThat(mapper.map("@2026").mapped(), is(false));
        // R1-spi-02: names and keys that some 5.0 backend cannot store.
        assertThat(mapper.map("order item").problem(), containsString("the name must not contain whitespace; use --rename"));
        assertThat(mapper.map("..").mapped(), is(false));
        String longName = "n".repeat(StoreKeys.MAX_KEY_LENGTH);
        assertThat(mapper.map(longName).problem(), containsString("is longer than 255 characters"));
        assertThat(mapper.map("n".repeat(StoreKeys.MAX_KEY_LENGTH - "app/".length())).mapped(), is(true));
    }

    @Test
    void planRefusesANamespace5Cannot() {
        Migration.PlanOptions options = new Migration.PlanOptions(StoreLocation.parse("jdbc:h2:mem:x", Map.of()), StoreLocation.parse("jdbc:h2:mem:y", Map.of()),
            null, null, "{cosid}", null, null, null, java.time.Duration.ofSeconds(1), java.time.Duration.ZERO, Map.of(), Map.of(),
            java.nio.file.Path.of("plan.json"));
        MigrationAbortedException refused = org.junit.jupiter.api.Assertions.assertThrows(MigrationAbortedException.class,
            () -> new Migration(System.out).plan(options));
        assertThat(refused.getMessage(), containsString("--namespace: namespace [{cosid}] must be 1 to 100"));
    }
}
