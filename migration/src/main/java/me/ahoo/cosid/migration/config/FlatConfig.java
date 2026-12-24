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

import me.ahoo.cosid.migration.MigrationAbortedException;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Spring configuration file (YAML or {@code .properties}) as flat keys in Spring's canonical form: lower case,
 * kebab-case ({@code machineBit}, {@code machine_bit} and {@code machine-bit} are the same key), list items as
 * {@code [i]}. The names of map entries ({@code provider.<name>}, {@code generators.<name>}) are kept as written; a
 * dotted name stays one segment, bracketed ({@code provider.[orders.Order]}), so it survives the dot split. Only a
 * bracketed dotted key is a dotted name: a dotted YAML key without brackets under a map binds to no entry at all in
 * Spring's map binding, so it is ignored (see {@link #ignoredDottedKeys()}) instead of inventing a generator.
 * The documents of a file are merged in order, those with a condition only when the named profiles match it
 * ({@link ConfigDocuments}).
 */
public final class FlatConfig {
    private static final ObjectMapper YAML = new YAMLMapper(new YAMLFactory());
    private static final Pattern SIMPLE_DURATION = Pattern.compile("([+-]?\\d+)([a-zA-Z]{0,2})");
    /** The names whose misreading makes a counter that services share look like the service's own, found in every spelling. */
    private static final Set<String> ANY_SPELLING = Set.of("namespace", "share");
    private static final Set<String> MAP_PARENTS = Set.of("cosid.segment.provider", "cosid.snowflake.provider", "cosid.generators", "cosid.stores");
    /** Its entries are profile names, kept as written too, but a dotted one is no mistake there. */
    private static final String PROFILE_GROUPS = "spring.profiles.group";
    private final Map<String, String> values;
    /** The dotted YAML keys without brackets under a map that were ignored, as written, in order. */
    private final Set<String> ignoredDottedKeys;
    private final List<String> notes;

    FlatConfig(Map<String, String> values) {
        this(values, Set.of(), List.of());
    }

    FlatConfig(Map<String, String> values, Set<String> ignoredDottedKeys, List<String> notes) {
        this.values = new TreeMap<>(values);
        this.ignoredDottedKeys = Collections.unmodifiableSet(new LinkedHashSet<>(ignoredDottedKeys));
        this.notes = List.copyOf(notes);
    }

    /**
     * The entry name of an ignored dotted key: everything after its map parent ({@code orders.Order} of
     * {@code cosid.segment.provider.orders.Order}), so the report can tell the user the bracketed name to write.
     * Stripping after the last dot would give {@code Order}, the wrong name.
     */
    static String ignoredEntryName(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String parent : MAP_PARENTS) {
            if (lower.startsWith(parent + ".")) {
                return key.substring(parent.length() + 1);
            }
        }
        return key.substring(key.lastIndexOf('.') + 1);
    }

    /**
     * Loads a file with no profile named, as {@link #load(Path, List)}.
     *
     * @param file the file
     * @return the configuration
     */
    public static FlatConfig load(Path file) {
        return load(file, List.of());
    }

    /**
     * Loads a file: {@code .properties} as properties, anything else as YAML.
     *
     * @param file     the file
     * @param profiles the active profiles ({@code --profile}); empty when none was named
     * @return the documents that apply, merged
     * @throws me.ahoo.cosid.migration.MigrationAbortedException if it is not known here whether a document that sets a
     *                                                           {@code cosid} key applies
     */
    public static FlatConfig load(Path file, List<String> profiles) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            List<ConfigDocuments.Document> documents = file.toString().endsWith(".properties") ? propertiesDocuments(text) : yamlDocuments(String.valueOf(file.getFileName()), text);
            return ConfigDocuments.merge(String.valueOf(file.getFileName()), documents, profiles);
        } catch (IOException e) {
            throw new UncheckedIOException("Reading " + file + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Parses YAML text with no profile named.
     *
     * @param yaml the text
     * @return the configuration
     */
    public static FlatConfig ofYaml(String yaml) {
        try {
            return ConfigDocuments.merge("the YAML text", yamlDocuments("the YAML text", yaml), List.of());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<ConfigDocuments.Document> propertiesDocuments(String text) throws IOException {
        List<ConfigDocuments.Document> documents = new ArrayList<>();
        for (String part : ConfigDocuments.splitProperties(text)) {
            Properties properties = new Properties();
            properties.load(new StringReader(part));
            Map<String, String> values = new TreeMap<>();
            for (String name : properties.stringPropertyNames()) {
                // As Spring reads it: Properties drops the blanks before a value, the ones after it are part of it.
                values.put(canonical(name), properties.getProperty(name));
            }
            documents.add(new ConfigDocuments.Document(values, Set.of()));
        }
        return documents;
    }

    /**
     * Refuses the YAML features the tree model does not resolve as Spring Boot does: anchors and aliases ({@code &x},
     * {@code *x}) and merge keys ({@code <<}). Their settings would be silently lost (#1543), so the operator must pass an
     * expanded copy of the file instead.
     */
    private static void refuseAnchorsAndMerges(String source, String text) throws IOException {
        try (YAMLParser parser = (YAMLParser) YAML.getFactory().createParser(text)) {
            while (parser.nextToken() != null) {
                if (parser.isCurrentAlias()) {
                    throw new MigrationAbortedException(source + ": YAML aliases (*name) are not expanded here, so the settings they"
                        + " share would be lost; pass an expanded copy of the file without anchors, aliases or merge keys");
                }
                if (parser.currentToken() == JsonToken.FIELD_NAME && "<<".equals(parser.currentName())) {
                    throw new MigrationAbortedException(source + ": YAML merge keys (<<) are not expanded here, so the settings they"
                        + " share would be lost; pass an expanded copy of the file without anchors, aliases or merge keys");
                }
            }
        }
    }

    private static List<ConfigDocuments.Document> yamlDocuments(String source, String text) throws IOException {
        refuseAnchorsAndMerges(source, text);
        List<ConfigDocuments.Document> documents = new ArrayList<>();
        var nodes = YAML.readerFor(JsonNode.class).readValues(text);
        while (nodes.hasNext()) {
            Map<String, String> values = new TreeMap<>();
            Set<String> ignoredDottedKeys = new TreeSet<>();
            flatten("", (JsonNode) nodes.next(), values, ignoredDottedKeys);
            if (!values.isEmpty() || !ignoredDottedKeys.isEmpty()) {
                documents.add(new ConfigDocuments.Document(values, ignoredDottedKeys));
            }
        }
        return documents;
    }

    private static void flatten(String prefix, JsonNode node, Map<String, String> values, Set<String> ignoredDottedKeys) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isObject()) {
            if (node.isEmpty() && !prefix.isEmpty()) {
                // "provider: { order: {} }" declares an entry with every default: keep its name.
                values.put(canonical(prefix), "");
            }
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                String key = field.getKey();
                // A YAML field key is atomic, but Spring's map binding does not read it that way: for
                // `Map<String, IdDefinition>` a dotted key without brackets reads `orders` + `Order.step`,
                // binds no property and creates no entry, so 4.x had no generator from it at all (#1446 review).
                // Ignore the whole entry instead of inventing a generator 4.x never ran; the converter reports it.
                // Only a bracketed key ("[orders.Order]") is a dotted name. The prefix is the raw YAML path, so
                // compare case-insensitively: `Segment:`/`Provider:` bind the same map under Spring's relaxed binding.
                if (key.indexOf('.') >= 0 && MAP_PARENTS.contains(prefix.toLowerCase(Locale.ROOT)) && !key.startsWith("[")) {
                    ignoredDottedKeys.add(prefix + "." + key);
                    continue;
                }
                String name = prefix.isEmpty() ? key : prefix + "." + key;
                flatten(name, field.getValue(), values, ignoredDottedKeys);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                flatten(prefix + "[" + i + "]", node.get(i), values, ignoredDottedKeys);
            }
        } else {
            // Verbatim (#1456): the blanks of a quoted YAML string are part of it, as of a prefix or a delimiter.
            values.put(canonical(prefix), node.asText());
        }
    }

    /**
     * The canonical form of a key: each part kebab-case and lower case, except the names of map entries. A bracketed
     * name that carries a dot stays bracketed and as written ({@code provider.[orders.Order]}); any other bracketed
     * name loses its brackets ({@code provider.[order]} becomes {@code provider.order}), and a list index stays
     * attached ({@code foo[0]}). A malformed bracket (unclosed, or empty) keeps its text, attached to the previous
     * part, instead of losing a character or producing a double dot. Without brackets a
     * dotted {@code .properties} key is nested maps, not a dotted name.
     *
     * @param key the key as written
     * @return the canonical key
     */
    static String canonical(String key) {
        StringBuilder canonical = new StringBuilder(key.length() + 8);
        String parent = "";
        for (String part : split(key)) {
            if (part.startsWith("[")) {
                if (!part.endsWith("]")) {
                    // Unclosed bracket: malformed input, keep the text as written instead of dropping its last
                    // character.
                    canonical.append(part);
                    parent = canonical.toString();
                    continue;
                }
                String inner = part.substring(1, part.length() - 1);
                if (inner.indexOf('.') >= 0) {
                    if (!canonical.isEmpty()) {
                        canonical.append('.');
                    }
                    canonical.append(part);
                } else if (inner.isEmpty() || (inner.chars().allMatch(Character::isDigit) && !keepsNames(parent))) {
                    // A list index, or empty brackets: attached to the previous part, as written.
                    canonical.append(part);
                } else {
                    if (!canonical.isEmpty()) {
                        canonical.append('.');
                    }
                    canonical.append(keepsNames(parent) ? inner : kebab(inner));
                }
            } else {
                String name = keepsNames(parent) ? part : kebab(part);
                if (!canonical.isEmpty()) {
                    canonical.append('.');
                }
                canonical.append(name);
            }
            parent = canonical.toString();
        }
        return canonical.toString();
    }

    private static boolean keepsNames(String parent) {
        return MAP_PARENTS.contains(parent) || PROFILE_GROUPS.equals(parent);
    }

    /**
     * Splits a key into segments on dots outside brackets: a plain run up to a dot or a bracket, or a bracketed group
     * ({@code [orders.Order]}, {@code [0]}) as one segment.
     */
    private static List<String> split(String key) {
        List<String> parts = new ArrayList<>();
        int i = 0;
        while (i < key.length()) {
            char c = key.charAt(i);
            if (c == '.') {
                i++;
            } else if (c == '[') {
                int close = key.indexOf(']', i);
                if (close < 0) {
                    parts.add(key.substring(i));
                    break;
                }
                parts.add(key.substring(i, close + 1));
                i = close + 1;
            } else {
                int end = i;
                while (end < key.length() && key.charAt(end) != '.' && key.charAt(end) != '[') {
                    end++;
                }
                parts.add(key.substring(i, end));
                i = end;
            }
        }
        return parts;
    }

    private static String kebab(String part) {
        StringBuilder kebab = new StringBuilder(part.length() + 4);
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && kebab.charAt(kebab.length() - 1) != '-') {
                    kebab.append('-');
                }
                kebab.append(Character.toLowerCase(c));
            } else if (c == '_') {
                kebab.append('-');
            } else {
                kebab.append(c);
            }
        }
        String name = kebab.toString().toLowerCase(Locale.ROOT);
        // Spring compares names without case and dashes: NAMESPACE, nameSpace and name_space all bind to namespace.
        String word = name.replace("-", "");
        return ANY_SPELLING.contains(word) ? word : name;
    }

    /**
     * A setting, without the blanks around it, as Spring converts a number, a boolean, an enum or a duration.
     *
     * @param key the canonical key
     * @return the value, or null
     */
    public String get(String key) {
        String value = values.get(key);
        return value == null ? null : value.trim();
    }

    /**
     * A setting or a default.
     *
     * @param key      the canonical key
     * @param fallback the default
     * @return the value
     */
    public String get(String key, String fallback) {
        String value = get(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    /**
     * A text as written, blanks included, as Spring binds a {@code String}: the text of an id, such as a prefix, a
     * suffix, a delimiter or a date pattern, whose blanks are part of every id (#1456).
     *
     * @param key the canonical key
     * @return the text, or null
     */
    public String text(String key) {
        return values.get(key);
    }

    /**
     * A boolean as Spring converts one (#1468): {@code true}, {@code on}, {@code yes}, {@code 1} and {@code false},
     * {@code off}, {@code no}, {@code 0}, in any case; any other text is an error, never read as false.
     *
     * @param key      the canonical key
     * @param fallback the value when the key is unset or empty
     * @return the value
     * @throws IllegalArgumentException if the value is no boolean
     */
    public boolean bool(String key, boolean fallback) {
        String value = get(key);
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "on", "yes", "1" -> true;
            case "false", "off", "no", "0" -> false;
            default -> throw new IllegalArgumentException(key + " = " + value + ": not a boolean (true, on, yes, 1, false, off, no, 0)");
        };
    }

    public long number(String key, long fallback) {
        String value = get(key);
        return value == null || value.isEmpty() ? fallback : Long.parseLong(value);
    }

    /**
     * A duration as Spring Boot converts one: ISO-8601 ({@code PT5S}), or a whole number with {@code ns}, {@code us},
     * {@code ms}, {@code s}, {@code m}, {@code h} or {@code d}, a bare number being milliseconds.
     *
     * @param key the canonical key
     * @return the duration, empty when the key is unset or empty
     * @throws IllegalArgumentException if the value is no duration
     */
    public Optional<Duration> duration(String key) {
        String value = get(key);
        if (value == null || value.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(parseDuration(value));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(key + " = " + value + ": " + e.getMessage(), e);
        }
    }

    /**
     * A duration as Spring Boot converts one, as {@link #duration(String)}.
     *
     * @param text the text
     * @return the duration
     * @throws IllegalArgumentException if the text is no duration
     */
    public static Duration parseDuration(String text) {
        String value = text.trim();
        try {
            if (value.toUpperCase(Locale.ROOT).startsWith("P") || value.toUpperCase(Locale.ROOT).startsWith("-P")) {
                return Duration.parse(value);
            }
            Matcher simple = SIMPLE_DURATION.matcher(value);
            if (!simple.matches()) {
                throw new IllegalArgumentException("not a duration: " + text);
            }
            long amount = Long.parseLong(simple.group(1));
            return switch (simple.group(2).toLowerCase(Locale.ROOT)) {
                case "ns" -> Duration.ofNanos(amount);
                case "us" -> Duration.ofNanos(Math.multiplyExact(amount, 1000L));
                case "", "ms" -> Duration.ofMillis(amount);
                case "s" -> Duration.ofSeconds(amount);
                case "m" -> Duration.ofMinutes(amount);
                case "h" -> Duration.ofHours(amount);
                case "d" -> Duration.ofDays(amount);
                default -> throw new IllegalArgumentException("not a duration unit: " + text);
            };
        } catch (ArithmeticException | DateTimeParseException | NumberFormatException e) {
            throw new IllegalArgumentException("not a duration: " + text, e);
        }
    }

    /**
     * The names of the entries of a map.
     *
     * @param parent the canonical key of the map
     * @return the entry names
     */
    public Set<String> names(String parent) {
        Set<String> names = new TreeSet<>();
        String prefix = parent + ".";
        for (String key : values.keySet()) {
            if (key.startsWith(prefix)) {
                names.add(firstSegment(key.substring(prefix.length())));
            }
        }
        return names;
    }

    /** The first segment of a canonical key suffix: a bracketed name without its brackets, or up to the next dot. */
    private static String firstSegment(String rest) {
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            return close < 0 ? rest.substring(1) : rest.substring(1, close);
        }
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    /**
     * The map entry a canonical key sets, as its map parent and the name as written ({@code cosid.snowflake.provider.trade-id}),
     * or empty for a key under no map and for a bracketed name, which Spring Boot compares as written, not relaxed.
     *
     * @param key the canonical key
     * @return the entry, or empty
     */
    static Optional<String> entryOf(String key) {
        for (String parent : MAP_PARENTS) {
            String prefix = parent + ".";
            if (key.startsWith(prefix) && !key.startsWith("[", prefix.length())) {
                return Optional.of(parent + "." + firstSegment(key.substring(prefix.length())));
            }
        }
        return Optional.empty();
    }

    /**
     * The canonical key prefix of a map entry: bracketed when the name carries a dot, so the name stays one segment.
     *
     * @param parent the canonical key of the map
     * @param name   the entry name
     * @return the canonical key prefix
     */
    static String childKey(String parent, String name) {
        return name.indexOf('.') >= 0 ? parent + ".[" + name + "]" : parent + "." + name;
    }

    /**
     * The keys under a prefix.
     *
     * @param prefix the canonical prefix, such as {@code cosid.machine.guarder}
     * @return the keys
     */
    public List<String> keys(String prefix) {
        return values.keySet().stream().filter(key -> key.equals(prefix) || key.startsWith(prefix + ".") || key.startsWith(prefix + "[")).toList();
    }

    /**
     * All keys.
     *
     * @return the keys
     */
    public Set<String> keys() {
        return values.keySet();
    }

    /**
     * The dotted YAML keys without brackets under a map that were ignored: a dotted key without brackets binds to
     * no map entry in Spring Boot binding, so it names no generator (#1446 review); the converter reports each one.
     *
     * @return the ignored keys, as written, in order
     */
    public Set<String> ignoredDottedKeys() {
        return ignoredDottedKeys;
    }

    /**
     * Which documents of the file were merged and which were left out, where some have a condition, and the named profiles
     * no document mentions: for the reports, since every value depends on it.
     *
     * @return the lines, empty for a file without conditions
     */
    public List<String> notes() {
        return notes;
    }
}
