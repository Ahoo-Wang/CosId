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
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.MigrationAbortedException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.Profiles;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Which documents of a configuration file {@link FlatConfig} merges, compared with the Spring Boot on the class path that
 * loads the same file with the same profiles.
 */
class ProfileDocumentsTest {
    private static final List<String> KEYS = List.of("cosid.a", "cosid.b", "cosid.c");

    @TempDir
    Path dir;

    /** What an application reads that starts with {@code spring.profiles.active} set to the profiles, none for {@code default}. */
    private static Map<String, String> spring(Path file, List<String> profiles) {
        StandardEnvironment environment = new StandardEnvironment();
        Map<String, Object> commandLine = new HashMap<>(Map.of("spring.config.location", "file:" + file));
        if (!profiles.equals(List.of("default"))) {
            commandLine.put("spring.profiles.active", String.join(",", profiles));
        }
        environment.getPropertySources().addFirst(new MapPropertySource("command line", commandLine));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        Map<String, String> values = new HashMap<>();
        KEYS.forEach(key -> values.put(key, environment.getProperty(key)));
        return values;
    }

    private static Map<String, String> tool(Path file, List<String> profiles) {
        FlatConfig config = FlatConfig.load(file, profiles);
        Map<String, String> values = new HashMap<>();
        KEYS.forEach(key -> values.put(key, config.get(key)));
        return values;
    }

    private Path write(String name, String text) throws IOException {
        return Files.writeString(dir.resolve(name), text);
    }

    /**
     * A random expression every version of Spring reads alike: names, {@code !}, parentheses, and one operator per level.
     * Spring 7.1 refuses what 7.0 took, such as {@code |a}, and reads {@code !!a & b} another way.
     */
    private static String expression(Random random, int depth) {
        String operator = random.nextBoolean() ? " & " : "|";
        StringBuilder text = new StringBuilder(operand(random, depth));
        for (int more = random.nextInt(3); more > 0; more--) {
            text.append(operator).append(operand(random, depth));
        }
        return text.toString();
    }

    private static String operand(Random random, int depth) {
        return switch (random.nextInt(depth > 0 ? 6 : 3)) {
            case 0 -> "a";
            case 1 -> "b ";
            case 2 -> "c-d";
            case 3 -> "!" + operand(random, depth - 1).replaceFirst("^!+", "");
            default -> "( " + expression(random, depth - 1) + ")";
        };
    }

    @Test
    void expressionsMatchAsInSpring() {
        Random random = new Random(70);
        int matched = 0;
        for (int i = 0; i < 20_000; i++) {
            String expression = expression(random, 3);
            List<String> active = List.of(List.of("a"), List.of("b", "c-d"), List.of("default")).get(random.nextInt(3));
            boolean expected = Profiles.of(expression).matches(active::contains);
            assertThat("[" + expression + "] with " + active, ConfigDocuments.matches(expression, active), is(expected));
            matched += expected ? 1 : 0;
        }
        assertThat(matched, allOf(greaterThan(5000), lessThan(15_000)));
        for (String malformed : List.of("a & b | c", "a | (b & c) & d", "()", "!", "&", "", " ")) {
            assertThrows(IllegalArgumentException.class, () -> Profiles.of(malformed), malformed);
            assertThrows(IllegalArgumentException.class, () -> ConfigDocuments.matches(malformed, List.of("a")), malformed);
        }
    }

    @Test
    void propertiesFilesSplitAndMergeAsInSpring() throws IOException {
        List<String> lines = List.of("#---", "#---", "#---", "!---", "#--- ", " #---", "#----", "# note", "! note", "", "  ", "cosid.a=\\", "cosid.b=x\\\\",
            "  cosid.c = 7 ", "spring.config.activate.on-profile=dev", "spring.config.activate.on-profile=!dev", "%s", "%s");
        // One of them in a file: which of two spellings, or of two lists, wins is nothing Spring promises.
        List<String> spellings = List.of("spring.config.activate.on-profile=prod, qa", "spring.config.activate.on-profile[0]=prod & qa",
            "spring.config.activate.on-profile[]=dev,qa");
        Random random = new Random(131);
        int partial = 0;
        for (int i = 0; i < 400; i++) {
            StringBuilder text = new StringBuilder("cosid.a=0\n");
            for (int length = 3 + random.nextInt(12); length > 0; length--) {
                text.append(random.nextBoolean() ? lines.get(random.nextInt(lines.size())) : KEYS.get(random.nextInt(3)) + "=" + i + length)
                    .append(random.nextInt(8) == 0 ? "\r\n" : "\n");
            }
            Path file = write("application-" + i + ".properties", text.toString().replace("%s", spellings.get(i % 3)));
            for (List<String> profiles : List.of(List.of("default"), List.of("dev"), List.of("prod", "qa"))) {
                Map<String, String> expected = spring(file, profiles);
                // get() trims, as Spring does when it converts; the texts themselves keep their blanks.
                expected.replaceAll((key, value) -> value == null ? null : value.trim());
                assertThat(Files.readString(file) + "with " + profiles, tool(file, profiles), is(expected));
            }
            partial += spring(file, List.of("dev")).equals(spring(file, List.of("default"))) ? 0 : 1;
        }
        assertThat("files whose values depend on the profile", partial, greaterThan(50));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev", "'!dev'", "[dev, qa]", "'dev, qa'", "prod & (eu | us)", "'!(prod | qa)'", "['prod & eu', dev]", "'dev,qa'", "default", "''"})
    void yamlDocumentsMergeAsInSpring(String onProfile) throws IOException {
        for (String condition : List.of("spring.config.activate.on-profile: %s", "spring: { config: { activate: { on-profile: %s } } }",
            "spring: { config.activate: { onProfile: %s } }", "SPRING.CONFIG.ACTIVATE.ON_PROFILE: %s")) {
            Path file = write("application.yaml", """
                cosid: { a: 1, b: 1 }
                ---
                %s
                cosid: { a: 2, c: 2 }
                ---
                cosid: { c: 3 }
                ---
                ---
                spring.config.activate.on-profile: prod
                cosid.b: 4
                """.formatted(condition.formatted(onProfile)));
            for (List<String> profiles : List.of(List.of("default"), List.of("dev"), List.of("prod"), List.of("prod", "eu"), List.of("qa", "dev"))) {
                assertThat(condition + " " + onProfile + " with " + profiles, tool(file, profiles), is(spring(file, profiles)));
            }
        }
    }

    @Test
    void groupsAndIncludedProfilesCountAsInSpring() throws IOException {
        for (String settings : List.of("spring.profiles.group.prod: ids, db", "spring.profiles.group: { prod: [ids], ids: [db] }",
            "spring.profiles: { include: ids, group: { ids: [db, prod] } }", "spring.profiles.include: [db]", "spring.profiles.active: ids",
            "spring.profiles: { group: { prodEU: ids } }", "spring.profiles.group: { '[li.ve]': [ids] }", "spring.profiles.default: ids",
            "spring.profiles.default: 'ids, db'", "spring.profiles.default: none", "spring.profiles.default: ''",
            "spring.profiles: { default: ids, group: { ids: db } }", "spring.profiles: { default: ids, include: db }",
            "spring.profiles: { default: ids, active: db }", "spring.profiles.active: ids\n---\nspring.profiles.active: ''")) {
            Path file = write("application.yaml", """
                %s
                cosid: { a: 1, b: 1, c: 1 }
                ---
                spring.config.activate.on-profile: ids
                cosid.a: 2
                ---
                spring.config.activate.on-profile: db & !default
                cosid.b: 2
                ---
                spring.config.activate.on-profile: default
                cosid.c: 2
                """.formatted(settings));
            for (List<String> profiles : List.of(List.of("prod"), List.of("prodEU"), List.of("ids"), List.of("other"), List.of("li.ve"), List.of("default"))) {
                assertThat(settings + " with " + profiles, tool(file, profiles), is(spring(file, profiles)));
            }
        }
        // Without a profile an included one is active, and [default] is not.
        Path file = write("application.yaml", "spring.profiles.include: ids\n---\nspring.config.activate.on-profile: ids\ncosid.a: 2\n---\n"
            + "spring.config.activate.on-profile: default\ncosid.a: 3\n");
        assertThat(tool(file, List.of("default")), is(spring(file, List.of("default"))));
        assertThat(tool(file, List.of("default")).get("cosid.a"), is("2"));
        // So is one the file activates, unless the deployment names another.
        file = write("application.yaml", "spring.profiles.active: dev\n---\nspring.profiles.active: ids\n---\nspring.config.activate.on-profile: ids\n"
            + "cosid.a: 2\n---\nspring.config.activate.on-profile: dev | default\ncosid.a: 3\n");
        for (List<String> profiles : List.of(List.of("default"), List.of("dev"), List.of("ids"), List.of("prod"))) {
            assertThat("with " + profiles, tool(file, profiles), is(spring(file, profiles)));
        }
        assertThat(FlatConfig.load(file, List.of("default")).notes().getFirst(), containsString("application.yaml with the profiles [ids]: merged"));
    }

    // Taken as the name of a profile, a placeholder left the document of production out, and its base was converted instead.
    @Test
    void aProfileThatOnlyTheDeploymentKnowsIsNotGuessed() throws IOException {
        String documents = "\ncosid.a: 1\n---\nspring.config.activate.on-profile: ids\ncosid.a: 2\n";
        Map<String, List<String>> settings = Map.of("spring.profiles.active: ${COSID_TEST_STAGE:ids}", List.of("default"),
            "stage: ids\nspring.profiles.active: ${stage}", List.of("default"), "spring.profiles.active: ['${COSID_TEST_STAGE:ids}', db]", List.of("default"),
            "spring.profiles.active: ${COSID_TEST_STAGE:ids,db}", List.of("default"), "spring.profiles.default: ${COSID_TEST_STAGE:ids}",
            List.of("default"), "spring.profiles.include: ${COSID_TEST_STAGE:ids}", List.of("default", "db"),
            "spring.profiles.group.prod: ${COSID_TEST_STAGE:ids}", List.of("prod"),
            // Spring takes the platform [none] for a machine of its own.
            "spring.config.activate.on-cloud-platform: none\nspring.profiles.include: ids\n---", List.of("default", "db"));
        for (Map.Entry<String, List<String>> setting : settings.entrySet()) {
            Path file = write("application.yaml", setting.getKey() + documents);
            for (String profile : setting.getValue()) {
                assertThat(setting + " in Spring", spring(file, List.of(profile)).get("cosid.a"), is("2"));
                String refused = assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(file, List.of(profile)), setting.toString()).getMessage();
                assertThat(setting.toString(), refused, setting.getKey().contains("platform")
                    ? allOf(containsString("document 1 (on-cloud-platform none) sets"), containsString("the profiles other documents with such keys depend on"))
                    : allOf(containsString("application.yaml: the active profiles are ["), containsString("${"),
                        containsString("document 2 (on-profile ids) sets cosid.* keys"), containsString("name them instead of default, --profile <name>")));
            }
            // It decides nothing about this tool's keys.
            Path others = write("others.yaml", setting.getKey() + documents.replace("cosid.a: 2", "server.port: 2"));
            assertThat(tool(others, List.of("default")).get("cosid.a"), is("1"));
        }
        // The profile by its name is an answer where the deployment sets it, and a group nobody is in decides nothing.
        for (String setting : List.of("spring.profiles.active: ${COSID_TEST_STAGE:ids}", "spring.profiles.default: ${COSID_TEST_STAGE:ids}",
            "spring.profiles.group.prod: ${COSID_TEST_STAGE:ids}")) {
            Path file = write("application.yaml", setting + documents);
            for (List<String> profiles : List.of(List.of("ids"), List.of("db"))) {
                assertThat(setting + " with " + profiles, tool(file, profiles), is(spring(file, profiles)));
            }
        }
    }

    // Spring never sees @..@: Maven writes the value into the file of the built jar.
    @Test
    void aProfileTheBuildFillsInIsNotGuessed() throws IOException {
        String documents = "\ncosid.a=1\n#---\nspring.config.activate.on-profile=ids\ncosid.a=2\n";
        for (String setting : List.of("spring.profiles.active=@spring.profiles.active@", "spring.profiles.default=@stage@", "spring.profiles.include=db,@extra@",
            "spring.profiles.group.default=@extra@")) {
            Path file = write("application.properties", setting + documents);
            assertThat(assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(file, List.of("default")), setting).getMessage(),
                allOf(containsString("application.properties: the active profiles are ["), containsString("@"), containsString("the file in the built jar")));
        }
        Path named = write("application.properties", "spring.profiles.active=@spring.profiles.active@" + documents);
        assertThat(tool(named, List.of("ids")).get("cosid.a"), is("2"));
        Path condition = write("application.yaml", "cosid.a: 1\n---\nspring.config.activate.on-profile: '@stage@'\ncosid.a: 2\n");
        assertThat(assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(condition, List.of("prod"))).getMessage(),
            containsString("document 2 (on-profile @stage@) sets cosid.* keys"));
    }

    // Production ran one deployment with eu and one with us: read together, both get the machine id of the last document.
    @Test
    void profilesThatContradictEachOtherAreReported() throws IOException {
        Path file = write("application.yaml", """
            cosid: { a: 1, b: 1 }
            ---
            spring.config.activate.on-profile: eu
            cosid: { a: 2, c: 2 }
            ---
            spring.config.activate.on-profile: us
            cosid: { a: 3, c: 2 }
            """);
        assertThat(assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(file)).getMessage(),
            allOf(containsString("active together in one 4.x process of production"), containsString("Deployments with different profiles need a run of config each")));
        assertThat(FlatConfig.load(file, List.of("eu", "us")).notes(), hasItem(containsString("application.yaml: document 2 (on-profile eu), document 3"
            + " (on-profile us) set [cosid.a] to different values, and the last one wins, as in one 4.x process with all of the profiles [eu, us]")));
        for (List<String> profiles : List.of(List.of("eu"), List.of("us"), List.of("us", "us"), List.of("us", "prod"))) {
            assertThat("" + profiles, FlatConfig.load(file, profiles).notes(), not(hasItem(containsString("different values"))));
        }
    }

    @Test
    void theOlderConditionCountsToo() {
        // Spring Boot 2 and 3 read it, 4 refuses to start with it.
        List<ConfigDocuments.Document> documents = List.of(document(Map.of("cosid.a", "1")), document(Map.of("spring.profiles", "dev, qa", "cosid.a", "2")),
            document(Map.of("spring.profiles[0]", "!dev", "cosid.b", "3")));
        assertThat(ConfigDocuments.merge("f", documents, List.of("dev")).get("cosid.a"), is("2"));
        assertThat(ConfigDocuments.merge("f", documents, List.of("dev")).get("cosid.b"), nullValue());
        assertThat(ConfigDocuments.merge("f", documents, List.of("prod")).get("cosid.a"), is("1"));
        assertThat(ConfigDocuments.merge("f", documents, List.of("prod")).get("cosid.b"), is("3"));
        assertThrows(MigrationAbortedException.class, () -> ConfigDocuments.merge("f", documents, List.of()));
    }

    private static ConfigDocuments.Document document(Map<String, String> values) {
        return new ConfigDocuments.Document(values, java.util.Set.of());
    }

    @Test
    void aConditionNobodyDecidedIsRefusedWhenItMatters() throws IOException {
        Path file = write("application.yaml", """
            spring.profiles.active: prod
            cosid.a: 1
            ---
            spring.config.activate.on-profile: dev | qa
            cosid.a: 2
            ---
            spring.config.activate.on-profile: dev
            server.port: 1
            ---
            spring.config.activate.on-profile: [prod, eu]
            COSID: { segment: { provider: { orders.Order: {} } } }
            """);
        String refused = assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(file)).getMessage();
        assertThat(refused, containsString("application.yaml: document 2 (on-profile dev | qa), document 4 (on-profile prod, eu) set cosid.* keys for some"
            + " profiles only. Name the profiles that are active together in one 4.x process of production, --profile <name> (repeatable), or --profile"
            + " default when it runs without one"));
        assertThat(refused, containsString("The file has spring.profiles.active = prod, which a deployment can override"));
        assertThat(FlatConfig.load(file, List.of("prod")).notes(), is(List.of("application.yaml with the profiles [prod]: merged document 1, document 4"
            + " (on-profile prod, eu); left out document 2 (on-profile dev | qa), document 3 (on-profile dev)")));

        // Conditions on settings of others are no business of this tool.
        FlatConfig others = FlatConfig.ofYaml("cosid.a: 1\n---\nspring.config.activate.on-profile: dev\nserver.port: 1\n");
        assertThat(others.get("cosid.a"), is("1"));
        assertThat(others.get("server.port"), nullValue());
        assertThat(others.notes(), empty());
    }

    @Test
    void aConditionOnThePlatformCannotBeDecided() throws IOException {
        String platform = "cosid.a: 1\n---\nspring.config.activate.on-cloud-platform: kubernetes\n%s: 2\n";
        Path file = write("application.yaml", platform.formatted("cosid.a"));
        for (List<String> profiles : List.of(List.<String>of(), List.of("default"), List.of("prod"))) {
            assertThat(assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(file, profiles)).getMessage(),
                allOf(containsString("document 2 (on-cloud-platform kubernetes) sets cosid.* keys"), containsString("Pass a copy of the file")));
        }
        assertThat(FlatConfig.ofYaml(platform.formatted("server.port")).get("cosid.a"), is("1"));
        // A profile that does not match decides it on every platform, a placeholder does not.
        Path both = write("both.yaml", "cosid.a: 1\n---\nspring.config.activate: { on-cloud-platform: kubernetes, on-profile: dev }\ncosid.a: 2\n");
        assertThat(FlatConfig.load(both, List.of("prod")).get("cosid.a"), is("1"));
        assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(both, List.of("dev")));
        Path placeholder = write("placeholder.yaml", "cosid.a: 1\n---\nspring.config.activate.on-profile: ${STAGE}\ncosid.a: 2\n");
        assertThrows(MigrationAbortedException.class, () -> FlatConfig.load(placeholder, List.of("prod")));
    }

    @Test
    void aProfileNobodyMentionsIsReported() throws IOException {
        Path file = write("application.yaml", "spring.profiles.group.live: prod\ncosid.a: 1\n---\nspring.config.activate.on-profile: \"!prod\"\ncosid.a: 2\n");
        assertThat(FlatConfig.load(file, List.of("prod")).notes().toString(), not(containsString("--profile")));
        assertThat(FlatConfig.load(file, List.of("live")).notes().toString(), not(containsString("--profile")));
        assertThat(FlatConfig.load(file, List.of("live")).get("cosid.a"), is("1"));
        assertThat(FlatConfig.load(file, List.of("prd")).notes().get(1), is("--profile prd: no document of application.yaml names this profile, check its"
            + " spelling"));
        // A file without conditions says it too, and nothing about documents; [default] states that there is none.
        Path plain = write("plain.properties", "cosid.a=1\n#---\ncosid.a=2\n");
        assertThat(FlatConfig.load(plain, List.of("prod")).notes(), is(List.of("--profile prod: no document of plain.properties names this profile, check its"
            + " spelling")));
        assertThat(FlatConfig.load(plain, List.of("default")).notes(), empty());
        assertThat(FlatConfig.load(plain).get("cosid.a"), is("2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "a,b", "a b", " a", "!a", "a|b", "(a)"})
    void aProfileIsOneName(String profile) throws IOException {
        Path file = write("application.yaml", "cosid.a: 1\n");
        assertThat(assertThrows(IllegalArgumentException.class, () -> FlatConfig.load(file, List.of(profile))).getMessage(),
            containsString("--profile takes the name of one profile and can be repeated: [" + profile + "]"));
    }
}
