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
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import me.ahoo.cosid.migration.target.RangeState;
import me.ahoo.cosid.migration.target.TargetAdmin;
import me.ahoo.cosid.migration.target.Targets;
import me.ahoo.cosid.runtime.CosIdRuntime;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.MachineSpec;
import me.ahoo.cosid.runtime.RuntimeOptions;
import me.ahoo.cosid.runtime.RuntimeSpec;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 4.x configurations and group keys that are easy to misread, on H2 as an operator migrates them: read wrongly, 5.0 takes
 * the machine id or the epoch of another profile, or opens a period key nothing was migrated to and counts from 1 again,
 * while every command exits 0.
 */
class MisreadConfigurationTest {
    @TempDir
    Path dir;
    private final String url = "jdbc:h2:mem:misread-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void createThe4xTables() throws SQLException {
        execute("create table cosid (name varchar(100) primary key, last_max_id bigint not null, last_fetch_time bigint not null)");
    }

    @AfterEach
    void dropTheDatabase() throws SQLException {
        execute("shutdown");
    }

    private void execute(String... statements) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private void counter(String key, long lastMaxId) throws SQLException {
        execute("insert into cosid values ('" + key + "', " + lastMaxId + ", 0)");
    }

    /** The counters of this month and the next, as 4.x wrote them: a test that runs over midnight of the last day still finds its own. */
    private void monthlyCounters(String key, String pattern, long lastMaxId) throws SQLException {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        for (LocalDate month : List.of(today, today.plusMonths(1))) {
            counter(key + "@" + format(pattern, month), lastMaxId);
        }
    }

    private static String format(String pattern, TemporalAccessor date) {
        return DateTimeFormatter.ofPattern(pattern).format(date);
    }

    /** The 5.0 range keys of the namespace and their next values. */
    private Map<String, Long> ranges() {
        Map<String, Long> ranges = new TreeMap<>();
        try (TargetAdmin admin = Targets.open(StoreLocation.parse(url, Map.of("initSchema", "true")))) {
            for (RangeState range : admin.ranges("shop/")) {
                ranges.put(range.key(), range.next());
            }
        }
        return ranges;
    }

    private String write(String name, String text) throws IOException {
        return Files.writeString(dir.resolve(name), text).toString();
    }

    private int run(String[] more, String... args) {
        out.reset();
        err.reset();
        List<String> all = new ArrayList<>(Arrays.asList(args));
        all.addAll(Arrays.asList(more));
        return Main.run(all.toArray(String[]::new), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private int plan(String... more) {
        return run(more, "plan", "--from", url, "--to", url, "--to-option", "initSchema=true", "--namespace", "shop", "--output",
            dir.resolve("plan.json").toString());
    }

    private int apply(String... more) {
        return run(more, "apply", "--plan", dir.resolve("plan.json").toString(), "--confirm-stopped", "--observe", "0", "--source-skew", "0", "--result",
            dir.resolve("result.json").toString());
    }

    private int verify() {
        return run(new String[0], "verify", "--plan", dir.resolve("plan.json").toString(), "--result", dir.resolve("result.json").toString());
    }

    private int config(String input, String... more) {
        return run(more, "config", "--input", input, "--result", dir.resolve("result.json").toString(), "--output", output().toString(), "--zone", "UTC");
    }

    private Path output() {
        return dir.resolve("application-5.yaml");
    }

    /** The runtime a 5.0 application starts from the converted configuration. */
    private CosIdRuntime start() throws IOException {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(url);
        return CosIdRuntime.start(ConfigBindingTest.specOf(output()), RuntimeOptions.builder().client("jdbc", dataSource).build());
    }

    private static final String PRODUCTION_YAML = """
        cosid:
          namespace: shop
          machine: { enabled: true, distributor: { type: jdbc } }
          snowflake:
            enabled: true
            share: { enabled: false }
            provider: { trade: { epoch: 1600000000000 } }
          segment:
            enabled: true
            share: { enabled: false }
            distributor: { type: jdbc }
            provider: { order: {} }
        """;
    private static final String DEV_YAML = """
        ---
        spring.config.activate.on-profile: dev
        cosid:
          machine: { distributor: { type: manual, manual: { machine-id: 1 } } }
          snowflake: { provider: { trade: { epoch: 1700000000000 } } }
        """;
    private static final String PRODUCTION_PROPERTIES = """
        cosid.namespace=shop
        cosid.machine.enabled=true
        cosid.machine.distributor.type=jdbc
        cosid.snowflake.enabled=true
        cosid.snowflake.share.enabled=false
        cosid.snowflake.provider.trade.epoch=1600000000000
        cosid.segment.enabled=true
        cosid.segment.share.enabled=false
        cosid.segment.distributor.type=jdbc
        cosid.segment.provider.order.step=10
        """;
    private static final String DEV_PROPERTIES = """
        #---
        spring.config.activate.on-profile=dev
        cosid.machine.distributor.type=manual
        cosid.machine.distributor.manual.machine-id=1
        cosid.snowflake.provider.trade.epoch=1700000000000
        """;

    // A dev document gave every production pod the static slot 1 and moved the epoch.
    @Test
    void aProfileDocumentOfYamlDoesNotOverrideProduction() throws Exception {
        aProfileDocumentDoesNotOverrideProduction(write("application.yaml", PRODUCTION_YAML + DEV_YAML));
    }

    // The same with the documents of a .properties file.
    @Test
    void aProfileDocumentOfPropertiesDoesNotOverrideProduction() throws Exception {
        aProfileDocumentDoesNotOverrideProduction(write("application.properties", PRODUCTION_PROPERTIES + DEV_PROPERTIES));
    }

    private void aProfileDocumentDoesNotOverrideProduction(String input) throws Exception {
        counter("shop.order", 5000);
        // Nobody said which profiles production runs with: every command that reads the file asks.
        assertThat(out(), plan("--layout-config", input), is(1));
        assertThat(err(), allOf(containsString("document 2 (on-profile dev)"), containsString("--profile <name>"), containsString("--profile default")));
        assertThat(Files.exists(dir.resolve("plan.json")), is(false));
        assertThat(err(), plan("--layout-config", input, "--profile", "default"), is(0));
        assertThat(out(), containsString("merged document 1; left out document 2 (on-profile dev)"));
        assertThat(out(), containsString("layout trade: OK"));
        assertThat(apply("--layout-config", input), is(1));
        assertThat(err(), containsString("document 2 (on-profile dev)"));
        assertThat("nothing applied", ranges(), is(Map.of()));
        assertThat(err(), apply("--layout-config", input, "--profile", "default"), is(0));
        assertThat(config(input), is(1));
        assertThat(err(), containsString("document 2 (on-profile dev)"));
        assertThat(Files.exists(output()), is(false));

        // Without a profile: the base document alone, the slots leased and the epoch the ids have.
        assertThat(err(), config(input, "--profile", "default"), is(0));
        assertThat(Files.readString(output()), containsString("merged document 1; left out document 2 (on-profile dev)"));
        RuntimeSpec spec = ConfigBindingTest.specOf(output());
        assertThat(spec.machine().orElseThrow() instanceof MachineSpec.Leased, is(true));
        assertThat(((GeneratorSpec.Snowflake) spec.generators().get("trade")).layout().epoch(), is(Instant.ofEpochMilli(1600000000000L)));

        // The document of another profile than plan and apply had, which checked another epoch.
        Files.delete(output());
        assertThat(err(), config(input, "--profile", "dev"), is(0));
        for (String report : List.of(out(), Files.readString(output()))) {
            assertThat(report, allOf(containsString("WARNING other 4.x layouts than plan and apply checked (M3): trade (epoch=1700000000000 "),
                containsString("checked: epoch=1600000000000 "), containsString("name the same ones (--profile)")));
        }

        // With the profile named all the way, its document wins, as in Spring.
        assertThat(err(), plan("--layout-config", input, "--profile", "dev"), is(0));
        assertThat(err(), apply("--layout-config", input, "--profile", "dev"), is(0));
        assertThat(err(), config(input, "--profile", "dev"), is(0));
        assertThat(Files.readString(output()), allOf(containsString("merged document 1, document 2 (on-profile dev)"), not(containsString("WARNING"))));
        spec = ConfigBindingTest.specOf(output());
        assertThat(((MachineSpec.Static) spec.machine().orElseThrow()).slot(), is(1));
        assertThat(((GeneratorSpec.Snowflake) spec.generators().get("trade")).layout().epoch(), is(Instant.ofEpochMilli(1700000000000L)));
    }

    // The file activates the profile of production itself, by a placeholder: read as a name, it left document 2 out.
    @Test
    void aProfileOnlyTheDeploymentKnowsIsAskedFor() throws Exception {
        counter("shop.order", 5000);
        String input = write("application.yaml", "spring.profiles.active: ${SPRING_PROFILE:prod}\n" + PRODUCTION_YAML.replace("1600000000000", "1700000000000")
            + "---\nspring.config.activate.on-profile: prod\ncosid.snowflake.provider.trade.epoch: 1600000000000\n");
        assertThat(out(), plan("--layout-config", input, "--profile", "default"), is(1));
        assertThat(err(), allOf(containsString("the active profiles are [${SPRING_PROFILE:prod}]"), containsString("document 2 (on-profile prod)")));
        assertThat(Files.exists(dir.resolve("plan.json")), is(false));
        assertThat(err(), plan("--layout-config", input, "--profile", "prod"), is(0));
        assertThat(err(), apply("--layout-config", input, "--profile", "prod"), is(0));
        assertThat(err(), config(input, "--profile", "prod"), is(0));
        assertThat(((GeneratorSpec.Snowflake) ConfigBindingTest.specOf(output()).generators().get("trade")).layout().epoch(),
            is(Instant.ofEpochMilli(1600000000000L)));
    }

    // plan compares the layouts with the target configuration, whose documents depend on the profiles just the same.
    @Test
    void theTargetConfigurationIsReadWithTheProfilesToo() throws Exception {
        counter("shop.order", 5000);
        String input = write("application.yaml", PRODUCTION_YAML);
        String target = write("target.yaml", """
            cosid: { generators: { trade: { strategy: snowflake, layout: SNOWFLAKE_MS, epoch: "2020-09-13T12:26:40Z" } } }
            ---
            spring.config.activate.on-profile: dev
            cosid: { generators: { trade: { epoch: "2030-01-01T00:00:00Z" } } }
            """);
        assertThat(out(), plan("--layout-config", input, "--target-config", target), is(1));
        assertThat(err(), containsString("target.yaml: document 2 (on-profile dev) sets cosid.* keys"));
        assertThat(err(), plan("--layout-config", input, "--target-config", target, "--profile", "dev"), is(0));
        assertThat(out(), containsString("layout trade: FAIL"));
        assertThat(err(), plan("--layout-config", input, "--target-config", target, "--profile", "prod"), is(0));
        assertThat(out(), allOf(containsString("layout trade: OK"),
            containsString("target.yaml with the profiles [prod]: merged document 1; left out document 2 (on-profile dev)")));
        assertThat(apply("--layout-config", input, "--target-config", target, "--profile", "dev"), is(1));
        assertThat(err(), containsString("the layout validation (M3) fails"));
        assertThat(err(), apply("--layout-config", input, "--target-config", target, "--profile", "prod"), is(0));
    }

    private static String grouped(String group) {
        return """
            cosid:
              namespace: shop
              segment:
                enabled: true
                share: { enabled: false }
                distributor: { type: jdbc }
                provider:
                  order: { group: { %s }, converter: { type: to_string, group-prefix: { enabled: true } } }
            """.formatted(group);
    }

    // 2612 is December 2026 in yyMM, not the year 2612.
    @Test
    void aGroupKeyThatOnlyLooksLikeAPeriodIsNotMigratedAsOne() throws Exception {
        monthlyCounters("shop.order", "yyMM", 500);
        final String input = write("application.yaml", grouped("by: year_month, pattern: yyMM"));
        final LocalDate today = LocalDate.now(ZoneOffset.UTC);
        // Without --layout-config nothing names the pattern.
        assertThat(err(), plan(), is(0));
        assertThat(out(), containsString("NOT MIGRATED shop.order@" + format("yyMM", today)));
        assertThat(out(), containsString("--group-pattern order=<pattern>"));
        assertThat(apply(), is(1));
        assertThat(err(), containsString("4.x keys would not be migrated"));
        assertThat("nothing applied", ranges(), is(Map.of()));

        assertThat(err(), plan("--group-pattern", "order=yyMM"), is(0));
        assertThat(err(), apply(), is(0));
        assertThat(ranges(), hasEntry("shop/order/" + format("yyyyMM", today), 501L));
        assertThat(err(), verify(), is(0));
        assertThat(err(), config(input), is(0));
        String text;
        try (CosIdRuntime runtime = start()) {
            text = runtime.text("order").get();
        }
        assertThat("4.x went up to -500", text.substring(4), is("-501"));
    }

    // by: year_month_day with the pattern yyyyMM counts per month in 4.x, whatever group.by says.
    @Test
    void aGroupCountsPerPeriodOfItsPattern() throws Exception {
        monthlyCounters("shop.order", "yyyyMM", 700);
        String input = write("application.yaml", grouped("by: year_month_day, pattern: yyyyMM"));
        assertThat(err(), plan("--layout-config", input), is(0));
        assertThat(err(), apply("--layout-config", input), is(0));
        assertThat(err(), verify(), is(0));
        assertThat(err(), config(input), is(0));
        assertThat(out(), containsString("cosid.segment.provider.order.group.pattern = yyyyMM"));
        assertThat(out(), containsString("period YEAR_MONTH"));
        LocalDate before = LocalDate.now(ZoneOffset.UTC);
        String first;
        String second;
        try (CosIdRuntime runtime = start()) {
            first = runtime.text("order").get();
            second = runtime.text("order").get();
        }
        if (LocalDate.now(ZoneOffset.UTC).equals(before)) {
            // The very text 4.x would have written next.
            assertThat(List.of(first, second), is(List.of(format("yyyyMM", before) + "-701", format("yyyyMM", before) + "-702")));
        }
    }

    // A key of another period under the generator's name is none it continues.
    @Test
    void aMigratedKeyOfAnotherPeriodIsNotContinued() throws Exception {
        monthlyCounters("shop.order", "yyMM", 500);
        String input = write("application.yaml", grouped("by: year_month, pattern: yyMM"));
        // The operator names the wrong pattern, as the tool took these keys itself before 5.1.2.
        assertThat(err(), plan("--group-pattern", "order=yyyy"), is(0));
        assertThat(err(), apply(), is(0));
        assertThat(ranges(), hasEntry("shop/order/" + format("yyMM", LocalDate.now(ZoneOffset.UTC)), 501L));
        assertThat(config(input), is(1));
        String misread = "shop/order/" + format("yyMM", LocalDate.now(ZoneOffset.UTC));
        assertThat(err(), allOf(containsString("segment generators [order] continue no key of"), containsString(misread),
            containsString("plan and apply again with it as --layout-config, or with --group-pattern <generator>=<4.x pattern>")));
        assertThat("4.x issued from it", err(), not(containsString("--allow-new")));
        assertThat(Files.exists(output()), is(false));

        // The way out: the counts go on past the seal.
        assertThat(err(), plan("--layout-config", input), is(0));
        assertThat(err(), apply("--layout-config", input), is(0));
        assertThat(err(), verify(), is(0));
        assertThat(err(), config(input), is(0));
        assertThat(ranges(), hasEntry("shop/order/" + format("yyyyMM", LocalDate.now(ZoneOffset.UTC)), 500 + Migration.DEFAULT_SEAL_GAP + 1));
    }

    // A result of 5.1.1, which nobody named the pattern to, migrated December 2026 as the year 2612.
    @Test
    void verifyFindsAKeyAnOlderToolMisread() throws Exception {
        counter("shop.order@2612", 500);
        assertThat(err(), plan("--group-pattern", "order=yyyy"), is(0));
        assertThat(err(), apply(), is(0));
        assertThat(err(), verify(), is(0));
        Path plan = dir.resolve("plan.json");
        Path result = dir.resolve("result.json");
        String applied = Json.sha256(plan);
        Files.writeString(plan, Files.readString(plan).replaceFirst("\"order\" : \"yyyy\"", ""));
        Files.writeString(result, Files.readString(result).replace(applied, Json.sha256(plan)));
        assertThat(verify(), is(1));
        assertThat(out(), allOf(containsString("1 problem(s)"), containsString("FAIL 4.x segment [shop.order@2612] was migrated to [shop/order/2612], but its"
            + " group key [2612] reads as a period of the year 2612")));
    }

    @Test
    void aPatternWithoutAPeriodOf5IsRefused() throws Exception {
        for (String pattern : List.of("'all'", "MM", "yyyy-'W'ww", "yyyy-QQQ", "yyyyMMEEE", "YYYY-'W'ww-e")) {
            String input = write("application.yaml", grouped("by: year_month_day, pattern: \"" + pattern + "\""));
            Files.deleteIfExists(output());
            int exit = run(new String[] {"--allow-new", "order"}, "config", "--input", input, "--output", output().toString(), "--zone", "UTC");
            assertThat(pattern, exit, is(1));
            assertThat(err(), containsString("cosid.segment.provider.order.group.pattern = " + pattern));
            assertThat(err(), not(containsString("continue no key")));
            assertThat(Files.exists(output()), is(false));
            // plan says it before apply seals anything.
            assertThat(err(), plan("--layout-config", input), is(0));
            assertThat(out(), containsString("WARNING cosid.segment.provider.order.group.pattern = " + pattern));
        }
    }

    // The plan of a namespace of its own seals the counters kept there too.
    @Test
    void thePlanOfAnOwnNamespaceWarnsAboutItsPatterns() throws Exception {
        counter("pool.week@202651", 100);
        String input = write("application.yaml", """
            cosid:
              namespace: shop
              generator: { enabled: true, namespace: pool }
              machine: { enabled: true, distributor: { type: jdbc } }
              segment:
                enabled: true
                share: { enabled: false }
                distributor: { type: jdbc }
                provider:
                  week: { namespace: pool, group: { by: year_month_day, pattern: yyyyww } }
                  month: { group: { by: year_month_day, pattern: yyyyQQ } }
            """);
        int exit = run(new String[0], "plan", "--from", url, "--to", url, "--to-option", "initSchema=true", "--namespace", "pool", "--slot-offset", "0",
            "--layout-config", input, "--output", dir.resolve("pool.json").toString());
        assertThat(err(), exit, is(0));
        assertThat(out(), containsString("WARNING cosid.segment.provider.week.group.pattern = yyyyww"));
        assertThat("no counter of this plan", out(), not(containsString("provider.month.group.pattern")));
    }
}
