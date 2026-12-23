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

import me.ahoo.cosid.migration.LayoutCheck;
import me.ahoo.cosid.segment.Period;
import me.ahoo.cosid.time.Layout;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;

/**
 * What the migration needs from a 4.x {@code cosid.*} configuration ({@code --layout-config}, {@code config --input}):
 * the generators and their 5.0 names, the time-based layouts (M3), the machine bits and the group patterns of grouped
 * segments, with the 4.x defaults of {@code cosid-spring-boot-starter} 4.1.
 */
public final class Legacy4x {
    /** The 4.x name of the shared generator ({@code IdGeneratorProvider.SHARE}). */
    public static final String SHARE = "__share__";
    /** The 5.0 name of the shared generator. */
    public static final String DEFAULT = "default";
    /** The 5.0 name of the segment share when the snowflake share is also enabled and keeps {@link #DEFAULT}. */
    public static final String SEGMENT_SHARE = "segment-share";
    public static final long COSID_EPOCH = 1577203200000L;
    public static final int DEFAULT_MACHINE_BIT = 10;
    /** The 5.0 named machine of the shared {@code cosid.generator.namespace} (D37). */
    public static final String GENERATOR_MACHINE = "generator";
    private static final String SEGMENT_SHARE_KEY = "cosid.segment.share";
    /** The periods of 5.0, finest first. */
    private static final List<String> PERIODS = List.of("YEAR_MONTH_DAY", "YEAR_MONTH", "YEAR");
    /** The days a group pattern is tried on: leap years, and every way a week lies across a new year. */
    private static final LocalDate FIRST_DAY = LocalDate.of(2020, 1, 1);
    private static final LocalDate END_DAY = LocalDate.of(2032, 1, 1);
    /**
     * The locales a group pattern is tried in, since 4.x wrote the key in its JVM's default one: the one 5.0 and {@code plan}
     * read it in, and two with the same names of months and days but other weeks (from Sunday, and ISO's from Monday).
     */
    private static final List<Locale> LOCALES = List.of(Locale.ROOT, Locale.US, Locale.UK);
    private final FlatConfig config;

    public Legacy4x(FlatConfig config) {
        this.config = config;
    }

    public FlatConfig config() {
        return config;
    }

    public String namespace() {
        return config.get("cosid.namespace", "cosid");
    }

    public boolean snowflakeEnabled() {
        return config.bool("cosid.snowflake.enabled", false);
    }

    public boolean segmentEnabled() {
        return config.bool("cosid.segment.enabled", false);
    }

    public boolean cosidEnabled() {
        return config.bool("cosid.generator.enabled", false);
    }

    /**
     * The namespace of its own the 4.x {@code CosIdGenerator} distributes its machine id in
     * ({@code cosid.generator.namespace}): one namespace across services keeps their 80-bit ids apart. 4.x takes
     * {@link #namespace()} when it is blank.
     *
     * @return the namespace when set and other than {@link #namespace()}, enabled generator or not
     */
    public Optional<String> generatorNamespace() {
        String namespace = config.get("cosid.generator.namespace");
        return namespace == null || namespace.isBlank() || namespace.equals(namespace()) ? Optional.empty() : Optional.of(namespace);
    }

    /**
     * The shared namespace of an enabled {@code CosIdGenerator}: its machine ids are shared across services, so it
     * becomes the named machine {@value #GENERATOR_MACHINE} of 5.0 (D37, api-freeze.md §2.7), migrated once on its own.
     *
     * @return the namespace when the generator is enabled and has one of its own
     */
    public Optional<String> sharedGeneratorNamespace() {
        return cosidEnabled() ? generatorNamespace() : Optional.empty();
    }

    /**
     * Why the 4.x {@code CosIdGenerator} bits cannot be kept by 5.0 cosid80: its time and sequence bits do not fit the
     * {@code long} the 5.0 sequencer packs them in ({@code timeBits + seqBits <= 63}), or all its bits fit a long, which
     * 5.0 cosid80 refuses (#1473).
     *
     * @return the reason, empty when they fit or the generator is disabled
     */
    public Optional<String> cosidLayoutProblem() {
        if (!cosidEnabled()) {
            return Optional.empty();
        }
        int timeBits = (int) config.number("cosid.generator.timestamp-bit", 44);
        int seqBits = (int) config.number("cosid.generator.sequence-bit", 16);
        int totalBits = cosidLayout().totalBits();
        if (totalBits <= Layout.LONG_BITS) {
            return Optional.of("cosid.generator.timestamp-bit + machine-bit + sequence-bit = " + totalBits + " fit a long: 5.0 cosid80 refuses a"
                + " layout of at most " + Layout.LONG_BITS + " bits, and a snowflake would not keep the 4.x text, which encodes each part on its"
                + " own. Convert this generator by hand: widen the layout past " + Layout.LONG_BITS + " bits for a cosid80 (the text changes"
                + " width), or move it to a snowflake (its ids and text change)");
        }
        if (timeBits + seqBits <= Layout.LONG_BITS) {
            return Optional.empty();
        }
        return Optional.of("cosid.generator.timestamp-bit (" + timeBits + ") + sequence-bit (" + seqBits + ") = " + (timeBits + seqBits)
            + " exceeds " + Layout.LONG_BITS + ": 5.0 cosid80 packs the time and the sequence in a long and refuses the layout. Lower one of them"
            + " (fewer time bits end the ids earlier, fewer sequence bits issue fewer ids per millisecond) and check the id space with plan (M3)");
    }

    /**
     * Whether {@code cosid.generator.sequence-reset-threshold} exceeds the sequence range (4.x does not check it): the
     * layout takes the largest sequence instead, which behaves the same, as 4.x never resets then either.
     *
     * @return true if clamped
     */
    public boolean cosidThresholdClamped() {
        int sequenceBit = (int) config.number("cosid.generator.sequence-bit", 16);
        return config.number("cosid.generator.sequence-reset-threshold", 0) > ~(-1L << sequenceBit);
    }

    public boolean machineEnabled() {
        return config.bool("cosid.machine.enabled", false);
    }

    public int machineBit() {
        return (int) config.number("cosid.machine.machine-bit", DEFAULT_MACHINE_BIT);
    }

    boolean snowflakeShare() {
        return snowflakeEnabled() && config.bool("cosid.snowflake.share.enabled", true);
    }

    boolean segmentShare() {
        return segmentEnabled() && config.bool("cosid.segment.share.enabled", true);
    }

    /**
     * The 5.0 name of the segment share.
     *
     * @return {@code default}, or {@code segment-share} when the snowflake share takes {@code default}
     */
    public String segmentShareName() {
        return snowflakeShare() ? SEGMENT_SHARE : DEFAULT;
    }

    /**
     * The renames of 4.x segment names the key mapping needs: {@code __share__} to the segment share's 5.0 name.
     *
     * @return the renames
     */
    public Map<String, String> renames() {
        return Map.of(SHARE, segmentShareName());
    }

    /**
     * The 5.0 generator that continues a 4.x segment.
     *
     * @param sourceName the 4.x segment name
     * @param renames    the renames of the apply result; null for none
     * @return the generator name
     */
    public String generatorOf(String sourceName, Map<String, String> renames) {
        String renamed = renames == null ? null : renames.get(sourceName);
        return renamed != null ? renamed : renames().getOrDefault(sourceName, sourceName);
    }

    /**
     * The snowflake generators: 5.0 name to the canonical key prefix of their 4.x definition.
     *
     * @return the generators, share first
     */
    public Map<String, String> snowflakes() {
        Map<String, String> generators = new LinkedHashMap<>();
        if (snowflakeShare()) {
            generators.put(DEFAULT, "cosid.snowflake.share");
        }
        if (snowflakeEnabled()) {
            for (String name : config.names("cosid.snowflake.provider")) {
                generators.put(name, FlatConfig.childKey("cosid.snowflake.provider", name));
            }
        }
        return generators;
    }

    /**
     * The segment generators: 5.0 name to the canonical key prefix of their 4.x definition.
     *
     * @return the generators, share first
     */
    public Map<String, String> segments() {
        Map<String, String> generators = new LinkedHashMap<>();
        eachSegment((name, prefix) -> generators.put(prefix.equals(SEGMENT_SHARE_KEY) ? segmentShareName() : name, prefix));
        return generators;
    }

    /**
     * Every segment definition, share first, as 4.x counts it. Unlike in {@link #segments()} none hides another: a provider
     * named {@code default} takes the 5.0 name of the share, whose counter 4.x keeps all the same.
     *
     * @param definition takes the 4.x segment name and the canonical key prefix of the definition
     */
    void eachSegment(BiConsumer<String, String> definition) {
        if (segmentShare()) {
            definition.accept(SHARE, SEGMENT_SHARE_KEY);
        }
        if (segmentEnabled()) {
            for (String name : config.names("cosid.segment.provider")) {
                definition.accept(name, FlatConfig.childKey("cosid.segment.provider", name));
            }
        }
    }

    /**
     * Whether a snowflake definition counts seconds.
     *
     * @param prefix the key prefix of the definition
     * @return true for {@code timestamp-unit: second}
     */
    public boolean seconds(String prefix) {
        return "second".equals(config.get(prefix + ".timestamp-unit", "millisecond").toLowerCase(Locale.ROOT));
    }

    /**
     * The layout of a 4.x snowflake definition.
     *
     * @param prefix the key prefix of the definition
     * @return the layout
     */
    public Layout snowflakeLayout(String prefix) {
        long epoch = config.number(prefix + ".epoch", 0);
        if (epoch <= 0) {
            epoch = config.number("cosid.snowflake.epoch", COSID_EPOCH);
        }
        // 4.x reads any epoch other than the default in the id's unit: seconds for timestamp-unit second.
        if (seconds(prefix) && epoch != COSID_EPOCH) {
            epoch = Math.multiplyExact(epoch, 1000L);
        }
        int machineBit = (int) config.number(prefix + ".machine-bit", machineBit());
        int sequenceBit = (int) config.number(prefix + ".sequence-bit", 12);
        long threshold = config.number(prefix + ".sequence-reset-threshold", Layout.defaultSeqResetThreshold(sequenceBit));
        return new Layout(Instant.ofEpochMilli(epoch), seconds(prefix) ? ChronoUnit.SECONDS : ChronoUnit.MILLIS,
            (int) config.number(prefix + ".timestamp-bit", 41), machineBit, sequenceBit, threshold);
    }

    /**
     * The layout of the 4.x {@code CosIdGenerator} (80 bits, Unix epoch).
     *
     * @return the layout
     */
    public Layout cosidLayout() {
        int sequenceBit = (int) config.number("cosid.generator.sequence-bit", 16);
        long threshold = Math.min(config.number("cosid.generator.sequence-reset-threshold", Layout.defaultSeqResetThreshold(sequenceBit)), ~(-1L << sequenceBit));
        return new Layout(Instant.EPOCH, ChronoUnit.MILLIS, (int) config.number("cosid.generator.timestamp-bit", 44),
            (int) config.number("cosid.generator.machine-bit", 20), sequenceBit, threshold);
    }

    /**
     * The 5.0 generator name of the 4.x {@code CosIdGenerator}: {@code cosid}, or {@code cosid80} when a snowflake or
     * segment generator already takes {@code cosid}.
     *
     * @return {@code cosid} or {@code cosid80}
     */
    public String cosidGeneratorName() {
        return snowflakes().containsKey("cosid") || segments().containsKey("cosid") ? "cosid80" : "cosid";
    }

    /**
     * Every time-based layout: 5.0 generator name to the 4.x layout.
     *
     * @return the layouts
     */
    public Map<String, Layout> layouts() {
        Map<String, Layout> layouts = new LinkedHashMap<>();
        snowflakes().forEach((name, prefix) -> layouts.put(name, snowflakeLayout(prefix)));
        if (cosidEnabled()) {
            layouts.put(cosidGeneratorName(), cosidLayout());
        }
        return layouts;
    }

    /**
     * The {@code group.by} of a grouped segment definition, as a period preset. 4.x does not count by it but by the group
     * key: see {@link #countedPeriod(String)}.
     *
     * @param prefix the key prefix of the definition
     * @return {@code YEAR}, {@code YEAR_MONTH} or {@code YEAR_MONTH_DAY}; null when not grouped
     */
    public String period(String prefix) {
        String by = config.get(prefix + ".group.by", "never").toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (by) {
            case "YEAR", "YEAR_MONTH", "YEAR_MONTH_DAY" -> by;
            default -> null;
        };
    }

    /**
     * The 5.0 period a grouped segment definition counts by: the one that changes exactly when the 4.x group key does,
     * which is what {@code group.pattern} writes of the date {@code group.by} gives it. {@code by: year_month_day}
     * with the pattern {@code yyyyMM} counts per month. A key has to mean the same day, month or year in every locale: the
     * number of a week or of its days ({@code YYYY-'W'ww-e}) does not, nor does a month by its first letter.
     *
     * @param prefix the key prefix of the definition
     * @return {@code YEAR}, {@code YEAR_MONTH} or {@code YEAR_MONTH_DAY}; null when not grouped, or when 5.0 has no such
     *     period ({@link #groupProblem(String)})
     */
    public String countedPeriod(String prefix) {
        String by = period(prefix);
        String pattern = config.text(prefix + ".group.pattern");
        if (by == null || pattern == null) {
            return by;
        }
        try {
            return countedPeriod(by, pattern, LOCALES);
        } catch (IllegalArgumentException | DateTimeException unwritable) {
            return null;
        }
    }

    private static String countedPeriod(String by, String pattern, List<Locale> locales) {
        List<Map<LocalDate, String>> written = new ArrayList<>();
        for (Locale locale : locales) {
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern(pattern, locale);
            Map<LocalDate, String> groupKeys = new LinkedHashMap<>();
            FIRST_DAY.datesUntil(END_DAY).forEach(day -> groupKeys.put(day, formatter.format(dateOf(by, day))));
            written.add(groupKeys);
        }
        for (String period : PERIODS.subList(PERIODS.indexOf(by), PERIODS.size())) {
            Map<String, String> periodOfKey = new HashMap<>();
            boolean same = true;
            for (Map<LocalDate, String> groupKeys : written) {
                Map<String, String> keyOfPeriod = new HashMap<>();
                for (Map.Entry<LocalDate, String> day : groupKeys.entrySet()) {
                    String name = keyOf(period, day.getKey());
                    String known = keyOfPeriod.putIfAbsent(name, day.getValue());
                    String owner = periodOfKey.putIfAbsent(day.getValue(), name);
                    same &= (known == null || known.equals(day.getValue())) && (owner == null || owner.equals(name));
                }
            }
            if (same) {
                return period;
            }
        }
        return null;
    }

    /** What 4.x formats for a day: a {@link Year}, {@link YearMonth} or {@link LocalDate}. */
    private static TemporalAccessor dateOf(String by, LocalDate day) {
        return switch (by) {
            case "YEAR" -> Year.from(day);
            case "YEAR_MONTH" -> YearMonth.from(day);
            default -> day;
        };
    }

    private static String keyOf(String period, LocalDate day) {
        Period preset = switch (period) {
            case "YEAR" -> Period.YEAR;
            case "YEAR_MONTH" -> Period.YEAR_MONTH;
            default -> Period.YEAR_MONTH_DAY;
        };
        return preset.keyOf(day.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);
    }

    /**
     * Why 5.0 has no period that counts as a grouped segment definition did: its pattern leaves out the year, tells a week
     * or a quarter, or tells no date at all, so that 4.x never began again; or its keys mean another day in another locale;
     * or it tells more than {@code group.by} has, which 4.x cannot write.
     *
     * @param prefix the key prefix of the definition
     * @return the reason, empty when there is such a period or the definition is not grouped
     */
    public Optional<String> groupProblem(String prefix) {
        String by = period(prefix);
        if (by == null || countedPeriod(prefix) != null) {
            return Optional.empty();
        }
        String pattern = config.text(prefix + ".group.pattern");
        String setting = prefix + ".group.pattern = " + pattern + " (group.by = " + config.get(prefix + ".group.by") + "): ";
        boolean oneLocale;
        try {
            oneLocale = countedPeriod(by, pattern, List.of(Locale.ROOT)) != null;
        } catch (IllegalArgumentException | DateTimeException e) {
            return Optional.of(setting + "4.x cannot write it, so this generator never ran: " + e.getMessage() + ". Correct the definition or take it out");
        }
        if (oneLocale) {
            return Optional.of(setting + "the same key means another day or month in another locale, by the first day of its weeks or the first letter of its"
                + " months, and 4.x wrote it in the default locale of its JVM: a count could go to a wrong period, and 5.0 would begin again in the right one"
                + " and issue its ids again. Take the definition out of the 4.x configuration and write its generator by hand, with initial-offset past every"
                + " id 4.x issued");
        }
        // The week's year taken for the calendar's: read as the latter each key stands for one day or month, and 5.0 goes on after it.
        String calendar = pattern.replace('Y', 'y');
        if (!calendar.equals(pattern) && countedPeriod(by, calendar, LOCALES) != null) {
            return Optional.of(setting + "Y is the year of the week, on some days around New Year another than the calendar's, so 5.0 has no period that"
                + " counts as 4.x did. Write " + calendar + " in a copy of the file and give that copy to plan, apply and config: 5.0 then goes on after"
                + " every key 4.x wrote. Do not migrate in the week of New Year, while 4.x writes the other year");
        }
        return Optional.of(setting + "4.x counts once per key the pattern writes, and those keys do not change just when the year, the month or the day"
            + " does, the periods 5.0 has: 5.0 would begin again within a count of 4.x and issue its ids again. Take the definition out of the 4.x"
            + " configuration and write its generator by hand, with initial-offset past every id 4.x issued: a plain segment for a count that never"
            + " begins again, or a Period of your own, in code, for one per week or quarter");
    }

    /**
     * The group patterns of the grouped segments: 5.0 generator name to the 4.x pattern.
     *
     * @return the patterns
     */
    public Map<String, String> groupPatterns() {
        Map<String, String> patterns = new LinkedHashMap<>();
        segments().forEach((name, prefix) -> groupPattern(prefix).ifPresent(pattern -> patterns.put(name, pattern)));
        return patterns;
    }

    /**
     * The group patterns of the grouped segments kept in one namespace of their own, for the plan of that namespace itself.
     *
     * @param namespace the 4.x namespace
     * @return the patterns by 4.x segment name: the 5.0 names are those of that namespace, not of this service
     */
    public Map<String, String> groupPatternsIn(String namespace) {
        Map<String, String> patterns = new LinkedHashMap<>();
        eachSegment((name, prefix) -> {
            if (ownNamespace(prefix).filter(namespace::equals).isPresent()) {
                groupPattern(prefix).ifPresent(pattern -> patterns.put(name, pattern));
            }
        });
        return patterns;
    }

    /**
     * The {@link #groupProblem(String)} of each segment kept in one namespace of its own, as {@link #groupPatternsIn(String)}.
     *
     * @param namespace the 4.x namespace
     * @return the reasons
     */
    public List<String> groupProblemsIn(String namespace) {
        List<String> problems = new ArrayList<>();
        eachSegment((name, prefix) -> {
            if (ownNamespace(prefix).filter(namespace::equals).isPresent()) {
                groupProblem(prefix).ifPresent(problems::add);
            }
        });
        return problems;
    }

    private Optional<String> groupPattern(String prefix) {
        // As written: the blanks of a pattern formatted every 4.x group key.
        String pattern = config.text(prefix + ".group.pattern");
        return period(prefix) == null || pattern == null || pattern.isEmpty() ? Optional.empty() : Optional.of(pattern);
    }

    /**
     * The 4.x namespaces other than {@link #namespace()} that definitions use ({@code provider.<name>.namespace}): their
     * segment keys are {@code {ownNs}.{name}}, and a snowflake's machine id is distributed in its own namespace too. The
     * {@link #generatorNamespace()} is one of them, for its machine records: T4 and the quiet period cover it, unless the
     * shared namespace was migrated with a slot offset (a rolling migration, api-freeze.md §2.7).
     *
     * @return namespace to the 4.x segment names kept there (empty for a namespace of machine records only)
     */
    public Map<String, Set<String>> extraNamespaces() {
        Map<String, Set<String>> extra = new TreeMap<>();
        generatorNamespace().ifPresent(namespace -> extra.computeIfAbsent(namespace, key -> new TreeSet<>()));
        snowflakes().forEach((name, prefix) -> ownNamespace(prefix).ifPresent(namespace -> extra.computeIfAbsent(namespace, key -> new TreeSet<>())));
        eachSegment((name, prefix) -> ownNamespace(prefix).ifPresent(namespace -> extra.computeIfAbsent(namespace, key -> new TreeSet<>()).add(name)));
        return extra;
    }

    /**
     * A namespace of its own that 4.x distributes the machine ids of time-based generators in, apart from
     * {@link #namespace()}: the shared {@code cosid.generator.namespace} of an enabled CosIdGenerator (D37) and the
     * namespace of a snowflake definition ({@code provider.<name>.namespace}, R2-parity-01). 5.0 gives each a named
     * machine ({@code cosid.machines.<machine>}), its namespace migrated once on its own (api-freeze.md §2.7).
     *
     * @param machine   the 5.0 machine name: {@value Legacy4x#GENERATOR_MACHINE} for the CosIdGenerator's
     * @param namespace the namespace
     * @param nodeBits  the fewest node bits of the generators on it: the slot offset and the slots fit them
     * @param owners    the 4.x definitions on it, as key prefixes ({@code cosid.generator},
     *                  {@code cosid.snowflake.provider.<name>})
     */
    public record MachineNamespace(String machine, String namespace, int nodeBits, List<String> owners) {
        /**
         * The 4.x keys that name the namespace, for messages: {@code cosid.generator.namespace = global}.
         *
         * @return the text
         */
        public String label() {
            return String.join(", ", owners.stream().map(owner -> owner + ".namespace").toList()) + " = " + namespace;
        }
    }

    /**
     * Every namespace of its own of the time-based generators, each a named machine of 5.0.
     *
     * @return namespace to its machine, the CosIdGenerator's first
     */
    public Map<String, MachineNamespace> machineNamespaces() {
        Map<String, MachineNamespace> namespaces = new LinkedHashMap<>();
        sharedGeneratorNamespace().ifPresent(namespace -> namespaces.put(namespace,
            new MachineNamespace(GENERATOR_MACHINE, namespace, cosidLayout().nodeBits(), List.of("cosid.generator"))));
        snowflakes().forEach((name, prefix) -> ownNamespace(prefix).ifPresent(namespace -> {
            int nodeBits = snowflakeLayout(prefix).nodeBits();
            MachineNamespace existing = namespaces.get(namespace);
            if (existing == null) {
                Set<String> taken = new TreeSet<>();
                namespaces.values().forEach(machine -> taken.add(machine.machine()));
                namespaces.put(namespace, new MachineNamespace(machineName(namespace, taken), namespace, nodeBits, List.of(prefix)));
            } else {
                List<String> owners = new ArrayList<>(existing.owners());
                owners.add(prefix);
                namespaces.put(namespace, new MachineNamespace(existing.machine(), namespace, Math.min(existing.nodeBits(), nodeBits), List.copyOf(owners)));
            }
        }));
        return namespaces;
    }

    /** The machine name of a namespace, a {@code cosid.machines} key that binds without brackets: letters, digits and {@code -}. */
    private static String machineName(String namespace, Set<String> taken) {
        String base = namespace.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
        if (base.isEmpty()) {
            base = "machine";
        }
        String name = base;
        // "default" is the default machine's, "generator" the CosIdGenerator's.
        for (int i = 2; taken.contains(name) || GENERATOR_MACHINE.equals(name) || "default".equals(name); i++) {
            name = base + "-" + i;
        }
        return name;
    }

    Optional<String> ownNamespace(String prefix) {
        String namespace = config.get(prefix + ".namespace");
        return namespace == null || namespace.isBlank() || namespace.equals(namespace()) ? Optional.empty() : Optional.of(namespace);
    }

    /**
     * What becomes of the segments 4.x counts in a namespace of their own, for messages. A 5.0 segment has no namespace
     * but the service's, and services share a 4.x counter through such a namespace: each would then count on its own.
     *
     * @param namespace the 4.x namespace of the segments
     * @param moved     each 4.x key and where 5.0 counts it, {@code shared.order -> shop/order}
     * @return the text, with what the operator does about it
     */
    public static String splitCounters(String namespace, List<String> moved) {
        return "segments of a namespace of their own, [" + namespace + "]: 5.0 counts them for this service alone (" + String.join(", ", moved)
            + "). Another service that takes ids from them can then issue the same ids, unless it has the same cosid.namespace and config converts"
            + " it with the same apply result. If there is no such service, say so with --confirm-exclusive " + namespace + ": apply refuses without"
            + " it, and so does config when the apply result does not record it. If there is one, take the definitions out of the migration of each"
            + " service and migrate [" + namespace + "] once on its own (migration guide, \"A segment counter several services share\")";
    }

    /**
     * The store type of the 4.x segments ({@code cosid.segment.distributor.type}, {@code redis} by default).
     *
     * @return the type, empty without segments
     */
    public Optional<String> segmentStoreType() {
        return segments().isEmpty() ? Optional.empty() : Optional.of(config.get("cosid.segment.distributor.type", "redis").toLowerCase(Locale.ROOT));
    }

    /**
     * The store type of the 4.x machine ids ({@code cosid.machine.distributor.type}), when it is a store.
     *
     * @return {@code jdbc}, {@code redis}, {@code mongo} or {@code zookeeper}; empty for manual, stateful_set, proxy or
     *     no machine
     */
    public Optional<String> machineStoreType() {
        if (!machineEnabled()) {
            return Optional.empty();
        }
        String type = config.get("cosid.machine.distributor.type", "manual").toLowerCase(Locale.ROOT);
        return Set.of("jdbc", "redis", "mongo", "zookeeper").contains(type) ? Optional.of(type) : Optional.empty();
    }

    /**
     * The 5.0 layout preset a layout is, if any, whatever its sequence reset threshold (that one is set apart).
     *
     * @param layout the layout
     * @return {@code SNOWFLAKE_MS}, {@code SNOWFLAKE_S}, {@code JS_SAFE_MS}, {@code JS_SAFE_S} or null
     */
    public static String preset(Layout layout) {
        Map<String, Layout> presets = new LinkedHashMap<>();
        presets.put("SNOWFLAKE_MS", Layout.SNOWFLAKE_MS);
        presets.put("SNOWFLAKE_S", Layout.SNOWFLAKE_S);
        presets.put("JS_SAFE_MS", Layout.JS_SAFE_MS);
        presets.put("JS_SAFE_S", Layout.JS_SAFE_S);
        for (Map.Entry<String, Layout> preset : presets.entrySet()) {
            if (LayoutCheck.sameIdSpace(preset.getValue(), layout)) {
                return preset.getKey();
            }
        }
        return null;
    }
}
