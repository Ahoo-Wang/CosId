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

import me.ahoo.cosid.migration.config.Legacy4x;
import me.ahoo.cosid.segment.Period;
import me.ahoo.cosid.store.StoreKeys;

import java.time.DateTimeException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Maps 4.x segment names to 5.0 range keys (09 §4.1): {@code {name}} to {@code {namespace}/{name}}, and a grouped
 * {@code {name}@{groupKey}} to {@code {namespace}/{name}/{period}}. A group key must be a 5.0 period preset
 * ({@code yyyy}, {@code yyyyMM}, {@code yyyyMMdd}) of a year 4.x can have written, or the operator names the 4.x
 * pattern it was formatted with ({@code --group-pattern name=pattern}, or {@code group.pattern} of
 * {@code --layout-config}), from which it is reformatted to the preset of the same granularity.
 */
public final class KeyMapper {
    /**
     * The years a group key is taken for a preset in when nobody named its pattern. A key of {@code yyMM},
     * {@code yyMMdd} or {@code yyMMddHH} never reads as one of them: that takes {@code yy} = 20, and the two digits after
     * it, the month, would be 13 to 99. Any other {@code yy} gives a year out of the range, as 2612 for December 2026.
     */
    private static final int FIRST_YEAR = 2013;
    private static final int LAST_YEAR = 2099;
    private static final Map<String, Period> PRESETS = Map.of("YEAR", Period.YEAR, "YEAR_MONTH", Period.YEAR_MONTH, "YEAR_MONTH_DAY", Period.YEAR_MONTH_DAY);
    private final String namespace;
    private final Map<String, String> renames;
    private final Map<String, String> groupPatterns;
    private final Locale groupLocale;

    /**
     * A mapper of group keys formatted in {@link Locale#ROOT}.
     *
     * @param namespace     the namespace
     * @param renames       4.x name to 5.0 generator name; {@code __share__} maps to {@code default} unless named here
     * @param groupPatterns 5.0 generator name to the 4.x pattern of its group keys
     */
    public KeyMapper(String namespace, Map<String, String> renames, Map<String, String> groupPatterns) {
        this(namespace, renames, groupPatterns, Locale.ROOT);
    }

    /**
     * A mapper.
     *
     * @param namespace     the namespace
     * @param renames       4.x name to 5.0 generator name; {@code __share__} maps to {@code default} unless named here
     * @param groupPatterns 5.0 generator name to the 4.x pattern of its group keys
     * @param groupLocale   the locale 4.x formatted the group keys in, its JVM's default format locale, for the text of a
     *                      pattern such as {@code MMM} ({@code --group-locale}); numbers read alike in every locale, but for
     *                      those of weeks and their days, whose patterns {@code config} refuses unless the key holds the date
     *                      itself too ({@link Legacy4x#countedPeriod(String)})
     */
    public KeyMapper(String namespace, Map<String, String> renames, Map<String, String> groupPatterns, Locale groupLocale) {
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        Map<String, String> withShare = new HashMap<>();
        withShare.put(Legacy4x.SHARE, Legacy4x.DEFAULT);
        withShare.putAll(renames);
        this.renames = Map.copyOf(withShare);
        this.groupPatterns = Map.copyOf(groupPatterns);
        this.groupLocale = Objects.requireNonNull(groupLocale, "groupLocale");
    }

    /**
     * Maps one 4.x name.
     *
     * @param sourceName the 4.x name after {@code {namespace}.}
     * @return the mapping
     */
    public Mapping map(String sourceName) {
        int at = sourceName.indexOf('@');
        String base = at < 0 ? sourceName : sourceName.substring(0, at);
        String generator = renames.getOrDefault(base, base);
        // R1-spi-02: a 5.0 name and key every backend stores, or 5.0 refuses the generator at start-up.
        Optional<String> badName = StoreKeys.nameProblem(generator);
        if (badName.isPresent()) {
            return Mapping.unrecognized(sourceName, "5.0 generator [" + generator + "]: " + badName.get() + "; use --rename");
        }
        if (at < 0) {
            return portable(new Mapping(sourceName, generator, null, null, namespace + "/" + generator, null));
        }
        String groupKey = sourceName.substring(at + 1);
        String pattern = groupPatterns.containsKey(generator) ? groupPatterns.get(generator) : groupPatterns.get(base);
        try {
            String[] period = pattern == null ? guess(groupKey) : reformat(groupKey, pattern, groupLocale);
            return portable(new Mapping(sourceName, generator, period[0], period[1], namespace + "/" + generator + "/" + period[1], null));
        } catch (IllegalArgumentException | DateTimeException e) {
            if (pattern == null) {
                return Mapping.unrecognized(sourceName, "group key [" + groupKey + "] " + e.getMessage()
                    + "; name its 4.x pattern with --group-pattern " + generator + "=<pattern>");
            }
            // The pattern is named already (#1480): what may be missing is the locale of its text.
            return Mapping.unrecognized(sourceName, "group key [" + groupKey + "] does not read with the 4.x pattern [" + pattern + "] in the "
                + (Locale.ROOT.equals(groupLocale) ? "root" : groupLocale.toLanguageTag()) + " locale: " + e.getMessage()
                + "; check the pattern (--group-pattern " + generator + "=<pattern>), and for text such as MMM name the default format locale of"
                + " the 4.x JVM with --group-locale <tag>, such as fr-FR");
        }
    }

    private static Mapping portable(Mapping mapping) {
        return StoreKeys.keyProblem("5.0 range key", mapping.targetKey())
            .map(problem -> Mapping.unrecognized(mapping.sourceName(), problem + "; use --rename"))
            .orElse(mapping);
    }

    /**
     * The preset of a group key whose pattern nobody named: no key of {@code yyMM}, {@code yyMMdd} or {@code yyMMddHH} has
     * one. The first weeks of {@code yyyyww} and the quarters of {@code yyyyQQ} still read as months; {@code config} refuses
     * those patterns.
     */
    static String[] guess(String groupKey) {
        String[] period = preset(groupKey);
        int year = Integer.parseInt(groupKey.substring(0, 4));
        if (year < FIRST_YEAR || year > LAST_YEAR) {
            throw new IllegalArgumentException("reads as a period of the year " + year + ", outside " + FIRST_YEAR + " to " + LAST_YEAR
                + ": it is more likely written with another pattern, such as yyMM");
        }
        return period;
    }

    /** The preset whose strict format the group key has: by length, 4, 6 or 8 digits. */
    static String[] preset(String groupKey) {
        String name = switch (groupKey.length()) {
            case 4 -> "YEAR";
            case 6 -> "YEAR_MONTH";
            case 8 -> "YEAR_MONTH_DAY";
            default -> throw new IllegalArgumentException("is not a 5.0 period preset (yyyy, yyyyMM, yyyyMMdd)");
        };
        // endOf parses strictly: "20261332" is refused, not adjusted.
        PRESETS.get(name).endOf(groupKey, ZoneOffset.UTC);
        return new String[]{name, groupKey};
    }

    /** Parses a group key with its 4.x pattern in {@link Locale#ROOT}, as {@link #reformat(String, String, Locale)}. */
    static String[] reformat(String groupKey, String pattern) {
        return reformat(groupKey, pattern, Locale.ROOT);
    }

    /**
     * Parses a group key with its 4.x pattern and formats it as the preset of its granularity: the finest of day, month
     * and year the parsed key holds (#1457), not a letter of the pattern, which may be quoted text such as
     * {@code yyyy'-period'}.
     */
    static String[] reformat(String groupKey, String pattern, Locale locale) {
        TemporalAccessor parsed = DateTimeFormatter.ofPattern(pattern, locale).parse(groupKey);
        int year = parsed.get(ChronoField.YEAR);
        if (parsed.isSupported(ChronoField.DAY_OF_MONTH)) {
            return preset(String.format(Locale.ROOT, "%04d%02d%02d", year, parsed.get(ChronoField.MONTH_OF_YEAR), parsed.get(ChronoField.DAY_OF_MONTH)));
        }
        if (parsed.isSupported(ChronoField.MONTH_OF_YEAR)) {
            return preset(String.format(Locale.ROOT, "%04d%02d", year, parsed.get(ChronoField.MONTH_OF_YEAR)));
        }
        return preset(String.format(Locale.ROOT, "%04d", year));
    }

    /**
     * The 5.0 key of one 4.x name.
     *
     * @param sourceName the 4.x name
     * @param generator  the 5.0 generator name
     * @param period     the period preset of a grouped segment, null otherwise
     * @param periodKey  the 5.0 period key, null otherwise
     * @param targetKey  the 5.0 range key, null when not migrated
     * @param problem    why it is not migrated, null otherwise
     */
    public record Mapping(String sourceName, String generator, String period, String periodKey, String targetKey, String problem) {
        static Mapping unrecognized(String sourceName, String problem) {
            return new Mapping(sourceName, null, null, null, null, problem);
        }

        public boolean mapped() {
            return problem == null;
        }
    }
}
