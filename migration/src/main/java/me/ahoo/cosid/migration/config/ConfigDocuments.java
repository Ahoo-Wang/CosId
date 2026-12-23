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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * The documents of one Spring configuration file ({@code ---} in YAML, {@code #---} in {@code .properties}) and which of
 * them apply. A document with {@code spring.config.activate.on-profile}, or the older {@code spring.profiles}, applies
 * while the active profiles match it, as Spring Boot decides it. The active profiles are what the operator names
 * ({@code --profile}): a file does not tell what production runs with, and a document of another profile merged in gives
 * the machine id, the epoch or the namespace of that profile.
 */
final class ConfigDocuments {
    /** The profile Spring takes as active when none is: {@code --profile default} says that production runs without one. */
    private static final String NO_PROFILE = "default";
    private static final String GROUP = "spring.profiles.group";
    private static final String OPERATORS = "()&|!";
    /** A setting that takes a list: {@code name}, {@code name[]} (both split at commas) or its item {@code name[0]}. */
    private static final Pattern LIST_KEY = Pattern.compile("(.*?)(?:\\[(\\d*)])?");
    /** What only the deployment fills in, {@code ${..}}, or the build: {@code @..@} of Maven's resource filtering. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{|@[^@\\s]+@");

    private ConfigDocuments() {
    }

    /**
     * One document.
     *
     * @param values            the settings by canonical key
     * @param ignoredDottedKeys see {@link FlatConfig#ignoredDottedKeys()}
     */
    record Document(Map<String, String> values, Set<String> ignoredDottedKeys) {
        /** The profile expressions of its condition, any of which activates it; empty for none. */
        List<String> onProfile() {
            List<String> expressions = list(values, "spring.config.activate.on-profile");
            return expressions.isEmpty() ? list(values, "spring.profiles") : expressions;
        }

        /** The cloud platform of its condition, or empty. */
        String onCloudPlatform() {
            return String.join(", ", list(values, "spring.config.activate.on-cloud-platform"));
        }

        boolean conditional() {
            return !onProfile().isEmpty() || !onCloudPlatform().isEmpty();
        }

        /** Whether it depends on more than the profiles: on the platform, or on a placeholder. */
        boolean undecidable() {
            return !onCloudPlatform().isEmpty() || onProfile().stream().anyMatch(ConfigDocuments::unresolved);
        }

        /** Whether it says which profiles are active. */
        boolean ofProfiles() {
            return values.keySet().stream().anyMatch(key -> uniform(key).startsWith("spring.profiles."));
        }

        /** Whether it sets a key this tool reads: any of {@code cosid}, in every spelling Spring binds. */
        boolean relevant() {
            return values.keySet().stream().anyMatch(Document::ofCosid) || ignoredDottedKeys.stream().anyMatch(Document::ofCosid);
        }

        private static boolean ofCosid(String key) {
            return "cosid".equals(uniform(key.split("[.\\[]", 2)[0]));
        }

        private String condition() {
            List<String> conditions = new ArrayList<>();
            if (!onProfile().isEmpty()) {
                conditions.add("on-profile " + String.join(", ", onProfile()));
            }
            if (!onCloudPlatform().isEmpty()) {
                conditions.add("on-cloud-platform " + onCloudPlatform());
            }
            return conditions.isEmpty() ? "" : " (" + String.join(", ", conditions) + ")";
        }
    }

    /**
     * Merges the documents that apply, in file order: later ones win.
     *
     * @param source    the name of the file, for messages
     * @param documents its documents
     * @param profiles  the active profiles; empty when the operator named none
     * @return the configuration
     * @throws MigrationAbortedException if it depends on something not known here whether a document that sets a key this
     *                                   tool reads applies: a profile nobody named, the cloud platform, a placeholder, in its
     *                                   condition or in the profiles the file itself activates
     * @throws IllegalArgumentException  if a profile is no name of one profile
     */
    static FlatConfig merge(String source, List<Document> documents, List<String> profiles) {
        for (String profile : profiles) {
            // "a,b" would be a profile no document names, and the documents of both would be left out.
            if (profile.isBlank() || !profile.equals(profile.trim()) || new StringTokenizer(profile, OPERATORS + ", ", true).countTokens() != 1) {
                throw new IllegalArgumentException("--profile takes the name of one profile and can be repeated: [" + profile + "]");
            }
        }
        final Set<String> active = active(documents, profiles);
        List<String> merged = new ArrayList<>();
        List<String> leftOut = new ArrayList<>();
        List<String> undecided = new ArrayList<>();
        // The document with a condition that set each cosid key last, and the keys two such documents set to different values.
        Map<String, Integer> setBy = new TreeMap<>();
        Set<Integer> contradicting = new TreeSet<>();
        Set<String> contradicted = new TreeSet<>();
        // Those the active profiles decide about, as far as it matters.
        final List<String> depending = IntStream.range(0, documents.size())
            .filter(i -> !documents.get(i).onProfile().isEmpty() && documents.get(i).relevant()).mapToObj(i -> label(documents, i)).toList();
        Map<String, String> values = new TreeMap<>();
        Set<String> ignoredDottedKeys = new TreeSet<>();
        for (int i = 0; i < documents.size(); i++) {
            Document document = documents.get(i);
            String label = label(documents, i);
            if (document.conditional()) {
                if (profiles.isEmpty() && !document.onProfile().isEmpty()) {
                    continue;
                }
                if (document.undecidable()) {
                    // A profile that does not match leaves it out on every platform.
                    boolean out = document.onProfile().stream().noneMatch(ConfigDocuments::unresolved) && !matches(source, document, active);
                    boolean matters = document.relevant() || !depending.isEmpty() && document.onProfile().isEmpty() && document.ofProfiles();
                    (out || !matters ? leftOut : undecided).add(label);
                    continue;
                }
                if (!matches(source, document, active)) {
                    leftOut.add(label);
                    continue;
                }
                for (Map.Entry<String, String> setting : document.values().entrySet()) {
                    Integer earlier = Document.ofCosid(setting.getKey()) ? setBy.put(setting.getKey(), i) : null;
                    if (earlier != null && !documents.get(earlier).onProfile().equals(document.onProfile())
                        && !setting.getValue().equals(documents.get(earlier).values().get(setting.getKey()))) {
                        contradicting.addAll(List.of(earlier, i));
                        contradicted.add(setting.getKey());
                    }
                }
            }
            merged.add(label);
            requireOneSpelling(source, values, document.values());
            values.putAll(document.values());
            ignoredDottedKeys.addAll(document.ignoredDottedKeys());
        }
        if (profiles.isEmpty() && !depending.isEmpty()) {
            List<String> own = setting(documents, "spring.profiles.active").orElse(List.of());
            throw new MigrationAbortedException(source + ": " + String.join(", ", depending) + (depending.size() == 1 ? " sets" : " set")
                + " cosid.* keys for some profiles only. Name the profiles that are active together in one 4.x process of production, --profile <name>"
                + " (repeatable), or --profile default when it runs without one, on every command that reads the file. Deployments with different"
                + " profiles need a run of config each: named together, the last document wins for all of them"
                + (own.isEmpty() ? "" : ". The file has spring.profiles.active = " + String.join(",", own) + ", which a deployment can override"));
        }
        if (!undecided.isEmpty()) {
            throw new MigrationAbortedException(source + ": " + String.join(", ", undecided) + (undecided.size() == 1 ? " sets" : " set")
                + " cosid.* keys, or the profiles other documents with such keys depend on, and whether this applies depends on where 4.x runs, which this"
                + " tool cannot tell. Pass a copy of the file in which the documents that apply in production have no such condition, and without the others");
        }
        if (!depending.isEmpty() && active.stream().anyMatch(ConfigDocuments::unresolved)) {
            throw new MigrationAbortedException(source + ": the active profiles are " + active + ", with a placeholder this tool cannot resolve, and "
                + String.join(", ", depending) + (depending.size() == 1 ? " sets" : " set") + " cosid.* keys for some profiles only. If the placeholder is in"
                + " spring.profiles.active or spring.profiles.default and production names its profiles, name them instead of default, --profile <name>"
                + " (repeatable). Otherwise pass a copy of the file with the value production has in place of the placeholder: for one of the build,"
                + " @..@, that is the file in the built jar");
        }
        List<String> notes = new ArrayList<>();
        if (!profiles.isEmpty() && documents.stream().anyMatch(Document::conditional)) {
            notes.add(source + " with the profiles " + active + ": merged " + (merged.isEmpty() ? "nothing" : String.join(", ", merged))
                + (leftOut.isEmpty() ? "" : "; left out " + String.join(", ", leftOut)));
        }
        if (new TreeSet<>(profiles).size() > 1 && !contradicted.isEmpty()) {
            notes.add(source + ": " + String.join(", ", contradicting.stream().map(i -> label(documents, i)).toList()) + " set " + contradicted
                + " to different values, and the last one wins, as in one 4.x process with all of the profiles " + profiles + ". If no process has them"
                + " all, name those of one deployment only, and run config for each deployment, with its own --profile and --output");
        }
        Set<String> mentioned = new TreeSet<>(Set.of(NO_PROFILE));
        documents.forEach(document -> document.onProfile().forEach(expression -> mentioned.addAll(tokens(expression))));
        profiles.stream().filter(profile -> !mentioned.contains(profile) && group(documents, profile).isEmpty()).distinct()
            .forEach(profile -> notes.add("--profile " + profile + ": no document of " + source + " names this profile, check its spelling"));
        return new FlatConfig(values, ignoredDottedKeys, notes);
    }

    /**
     * Refuses a document that spells a map entry differently from an earlier merged document. Spring Boot compares such names
     * without case, dashes and underscores, so {@code trade-id} and {@code tradeId} are one entry: merged as two, the base value
     * and the overriding one both survive, and the converted file binds the wrong one (#1547). Spellings within one document
     * are not refused here.
     *
     * @param source   the name of the file, for messages
     * @param earlier  the values of the documents merged so far
     * @param document the values of the document to merge next
     * @throws MigrationAbortedException if the document spells an entry differently from an earlier one
     */
    private static void requireOneSpelling(String source, Map<String, String> earlier, Map<String, String> document) {
        Map<String, Set<String>> spellingsOf = new TreeMap<>();
        for (String key : earlier.keySet()) {
            FlatConfig.entryOf(key).ifPresent(entry -> spellingsOf.computeIfAbsent(uniform(entry), k -> new TreeSet<>()).add(entry));
        }
        for (String key : document.keySet()) {
            Optional<String> entry = FlatConfig.entryOf(key);
            if (entry.isEmpty()) {
                continue;
            }
            for (String spelling : spellingsOf.getOrDefault(uniform(entry.get()), Set.of())) {
                if (!spelling.equals(entry.get())) {
                    throw new MigrationAbortedException(source + ": " + spelling + " and " + entry.get() + " name one entry in Spring Boot, which"
                        + " compares names without case, dashes and underscores, but are spelled differently in two documents. Use one spelling"
                        + " for the entry in every document, the one production uses");
                }
            }
        }
    }

    private static boolean unresolved(String text) {
        return PLACEHOLDER.matcher(text).find();
    }

    private static String label(List<Document> documents, int index) {
        return "document " + (index + 1) + documents.get(index).condition();
    }

    /** The profiles a document is matched with: those named, the ones the file includes, and the members of their groups. */
    private static Set<String> active(List<Document> documents, List<String> profiles) {
        // Spring refuses these keys in a document with on-profile; with on-cloud-platform merge refuses it, where it matters.
        List<String> included = documents.stream().filter(document -> !document.conditional())
            .flatMap(document -> list(document.values(), "spring.profiles.include").stream()).toList();
        Deque<String> open = new ArrayDeque<>(profiles);
        if (Set.of(NO_PROFILE).containsAll(profiles)) {
            // Production names none: those of the file are active then, and only while there is none at all the default ones.
            List<String> own = setting(documents, "spring.profiles.active").orElse(List.of());
            open = new ArrayDeque<>(own.isEmpty() && included.isEmpty() ? setting(documents, "spring.profiles.default").orElse(List.of(NO_PROFILE)) : own);
        }
        open.addAll(included);
        Set<String> active = new LinkedHashSet<>();
        while (!open.isEmpty()) {
            String profile = open.poll();
            if (active.add(profile)) {
                open.addAll(group(documents, profile));
            }
        }
        return active;
    }

    /** A setting of the file, which any of the deployment overrides: the last document without a condition decides, even to none. */
    private static Optional<List<String>> setting(List<Document> documents, String name) {
        return documents.stream().filter(document -> !document.conditional() && document.values().keySet().stream().anyMatch(key -> names(key, name)))
            .reduce((earlier, later) -> later).map(document -> list(document.values(), name));
    }

    /** The members of the group of a profile, as the last document without a condition that has it says. */
    private static List<String> group(List<Document> documents, String profile) {
        List<String> members = List.of();
        // A dotted name has brackets in YAML and may have none in .properties.
        List<String> names = List.of(GROUP + "." + profile, FlatConfig.childKey(GROUP, profile));
        for (Document document : documents) {
            Map<String, String> own = new TreeMap<>(document.values());
            own.keySet().removeIf(key -> names.stream().noneMatch(name -> key.equals(name) || key.startsWith(name + "[")));
            if (!document.conditional() && !own.isEmpty()) {
                members = list(own, GROUP + "." + profile);
            }
        }
        return members;
    }

    /**
     * The items of a setting, whatever its spelling, as Spring binds them: a text is split at commas, an item of a list is
     * taken whole, and items count only without a text.
     */
    private static List<String> list(Map<String, String> values, String name) {
        List<String> items = new ArrayList<>();
        for (Map.Entry<String, String> setting : values.entrySet()) {
            Matcher list = LIST_KEY.matcher(setting.getKey());
            if (!names(setting.getKey(), name) || !list.matches()) {
                continue;
            }
            String index = list.group(2);
            if (index != null && !index.isEmpty()) {
                items.add(setting.getValue());
                continue;
            }
            List<String> split = Arrays.stream(setting.getValue().split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
            if (index == null) {
                return split;
            }
            items.addAll(split);
        }
        return items;
    }

    /** Whether a key is a setting, or an item of it. */
    private static boolean names(String key, String name) {
        Matcher list = LIST_KEY.matcher(key);
        return list.matches() && uniform(list.group(1)).equals(uniform(name));
    }

    /** A key as Spring compares names: without case, dashes and underscores. */
    private static String uniform(String key) {
        return key.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}.]", "");
    }

    private static boolean matches(String source, Document document, Set<String> active) {
        boolean matches = document.onProfile().isEmpty();
        for (String expression : document.onProfile()) {
            try {
                matches |= matches(expression, active);
            } catch (IllegalArgumentException e) {
                throw new MigrationAbortedException(source + ": " + e.getMessage() + ", Spring refuses it");
            }
        }
        return matches;
    }

    /**
     * Whether active profiles match an expression such as {@code prod & !(eu | us)}, as Spring's {@code Profiles.of} does.
     *
     * @throws IllegalArgumentException if Spring refuses the expression, such as {@code a & b | c} without parentheses
     */
    static boolean matches(String expression, Collection<String> active) {
        return matches(expression, tokens(expression).iterator(), '\0', active);
    }

    /** One level of an expression: up to its end, the closing parenthesis of {@code (}, or the one operand of {@code !}. */
    private static boolean matches(String expression, Iterator<String> tokens, char level, Collection<String> active) {
        List<Boolean> operands = new ArrayList<>();
        char operator = '\0';
        while (tokens.hasNext()) {
            String token = tokens.next();
            switch (token) {
                case "&", "|" -> {
                    if (operator != '\0' && operator != token.charAt(0)) {
                        throw malformed(expression);
                    }
                    operator = token.charAt(0);
                }
                case "!" -> operands.add(!matches(expression, tokens, '!', active));
                case ")" -> {
                    boolean closed = combine(expression, operands, operator);
                    if (level == '(') {
                        return closed;
                    }
                    operands = new ArrayList<>(List.of(closed));
                    operator = '\0';
                }
                default -> {
                    boolean operand = "(".equals(token) ? matches(expression, tokens, '(', active) : active.contains(token);
                    if (level == '!') {
                        return operand;
                    }
                    operands.add(operand);
                }
            }
        }
        return combine(expression, operands, operator);
    }

    private static boolean combine(String expression, List<Boolean> operands, char operator) {
        if (operands.isEmpty()) {
            throw malformed(expression);
        }
        return operator == '&' ? !operands.contains(false) : operands.contains(true);
    }

    private static IllegalArgumentException malformed(String expression) {
        return new IllegalArgumentException("malformed profile expression [" + expression + "]");
    }

    private static List<String> tokens(String expression) {
        List<String> tokens = new ArrayList<>();
        StringTokenizer tokenizer = new StringTokenizer(expression, OPERATORS, true);
        while (tokenizer.hasMoreTokens()) {
            String token = tokenizer.nextToken().trim();
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    /**
     * Splits a {@code .properties} text as Spring Boot does: at a line {@code #---} or {@code !---}, unless the line
     * before it is a comment of the same character, and not when a comment follows before the next property: Spring then
     * goes on with the document before.
     *
     * @param text the text
     * @return the properties of each document, without its comments
     */
    static List<String> splitProperties(String text) {
        Deque<String> documents = new ArrayDeque<>();
        StringBuilder document = new StringBuilder();
        char lastComment = '\0';
        boolean continued = false;
        for (String line : text.lines().toList()) {
            String content = line.replaceFirst("^[ \\t\\f]+", "");
            char first = content.isEmpty() ? '\0' : content.charAt(0);
            if (!continued && (first == '#' || first == '!')) {
                if (first != lastComment && line.matches("[#!]---[ \\t\\f]*")) {
                    if (!document.isEmpty()) {
                        documents.add(document.toString());
                        document.setLength(0);
                    }
                } else {
                    if (document.isEmpty() && !documents.isEmpty()) {
                        document.append(documents.removeLast());
                    }
                    lastComment = first;
                }
                continue;
            }
            lastComment = '\0';
            if (continued || !content.isEmpty()) {
                document.append(line).append('\n');
                // An odd number of backslashes at its end joins the next line to it, whatever that one starts with.
                continued = (line.length() - line.replaceFirst("\\\\+$", "").length()) % 2 != 0;
            }
        }
        if (!document.isEmpty()) {
            documents.add(document.toString());
        }
        return List.copyOf(documents);
    }
}
