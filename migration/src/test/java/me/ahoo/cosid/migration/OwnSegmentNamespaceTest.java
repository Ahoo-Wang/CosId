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
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.config.ConfigConverter;
import me.ahoo.cosid.migration.config.FlatConfig;
import me.ahoo.cosid.migration.target.RangeState;
import me.ahoo.cosid.migration.target.TargetAdmin;
import me.ahoo.cosid.migration.target.Targets;
import me.ahoo.cosid.runtime.CosIdRuntime;
import me.ahoo.cosid.runtime.RuntimeOptions;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Segments 4.x counts in a namespace of their own ({@code cosid.segment.provider.<name>.namespace}), on H2 as an operator
 * migrates them: services share a counter that way, 5.0 counts it for each service alone, and both would issue the same
 * ids. The tool refuses until the operator says that no other service takes ids from it; a counter that is shared
 * migrates once on its own.
 */
class OwnSegmentNamespaceTest {
    private static final long SEALED = Migration.DEFAULT_SEAL_GAP;
    /** The definitions two services share: a plain counter, and a daily one whose key of today does not exist yet. */
    private static final String SHARED = """
              order: { namespace: shared }
              bill: { namespace: shared, group: { by: year_month_day }, converter: { group-prefix: { enabled: true } } }
        """;

    @TempDir
    Path dir;
    private final String url = "jdbc:h2:mem:own-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void writeThe4xCounters() throws SQLException {
        execute("create table cosid (name varchar(100) primary key, last_max_id bigint not null, last_fetch_time bigint not null)",
            "insert into cosid values ('shared.order', 5000, 0), ('shared.bill@20240101', 300, 0), ('svc-a.invoice', 70, 0), ('svc-b.invoice', 40, 0)");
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

    private Map<String, Long> counters() throws SQLException {
        Map<String, Long> counters = new TreeMap<>();
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select name, last_max_id from cosid")) {
            while (rs.next()) {
                counters.put(rs.getString(1), rs.getLong(2));
            }
        }
        return counters;
    }

    /** The 5.0 range keys of a namespace and their next values. */
    private Map<String, Long> ranges(String namespace) {
        Map<String, Long> ranges = new TreeMap<>();
        try (TargetAdmin admin = Targets.open(target())) {
            for (RangeState range : admin.ranges(namespace + "/")) {
                ranges.put(range.key(), range.next());
            }
        }
        return ranges;
    }

    private boolean prepared(String namespace) {
        try (TargetAdmin admin = Targets.open(target())) {
            return admin.namespace(namespace).isPresent();
        }
    }

    private StoreLocation target() {
        return StoreLocation.parse(url, Map.of("initSchema", "true"));
    }

    /** A 4.x configuration: a namespace and its segment definitions, indented as in {@link #SHARED}. */
    private static String yaml(String namespace, String definitions) {
        return """
            cosid:
              namespace: %s
              segment:
                enabled: true
                share: { enabled: false }
                distributor: { type: jdbc }
                provider:
            """.formatted(namespace) + definitions.indent(0);
    }

    private Path write(String name, String yaml) throws IOException {
        return Files.writeString(dir.resolve(name + ".yaml"), yaml);
    }

    private Path file(String name) {
        return dir.resolve(name);
    }

    private int run(String... args) {
        out.reset();
        err.reset();
        return Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private int plan(String namespace, String name, String... more) {
        return run(args(more, "plan", "--from", url, "--to", url, "--to-option", "initSchema=true", "--namespace", namespace, "--output",
            file(name + "-plan.json").toString()));
    }

    private int apply(String name, String... more) {
        return run(args(more, "apply", "--plan", file(name + "-plan.json").toString(), "--confirm-stopped", "--observe", "0", "--source-skew", "0",
            "--result", file(name + "-result.json").toString()));
    }

    private int verify(String name) {
        return run("verify", "--plan", file(name + "-plan.json").toString(), "--result", file(name + "-result.json").toString());
    }

    private int config(Path input, String name, String... more) {
        return run(args(more, "config", "--input", input.toString(), "--output", file(name + "-5.yaml").toString(), "--zone", "UTC"));
    }

    private String result(String name) {
        return file(name + "-result.json").toString();
    }

    private static String[] args(String[] more, String... args) {
        List<String> all = new ArrayList<>(Arrays.asList(args));
        all.addAll(Arrays.asList(more));
        return all.toArray(String[]::new);
    }

    /** The runtime a 5.0 application starts from a converted configuration, on a {@code DataSource} of the H2 database. */
    private CosIdRuntime start(String name) throws IOException {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(url);
        return CosIdRuntime.start(ConfigBindingTest.specOf(file(name + "-5.yaml")), RuntimeOptions.builder().client("jdbc", dataSource).build());
    }

    @Test
    void neitherOfTwoServicesSharingACounterGetsThrough() throws Exception {
        Map<String, Long> before = counters();
        for (String service : List.of("svc-a", "svc-b")) {
            Path yaml = write(service, yaml(service, SHARED));
            // plan reads only: it warns, once per namespace, and does not fail.
            assertThat(err(), plan(service, service, "--layout-config", yaml.toString()), is(0));
            assertThat(out(), containsString("WARNING segments of a namespace of their own, [shared]: 5.0 counts them for this service alone (shared.bill -> "
                + service + "/bill, shared.order -> " + service + "/order)"));
            assertThat(out(), containsString("Another service that takes ids from them can then issue the same ids, unless it has the same"
                + " cosid.namespace and config converts it with the same apply result. If there is no such service, say so with --confirm-exclusive"
                + " shared: apply refuses without it, and so does config"));
            assertThat(out().split("segments of a namespace of their own", -1).length, is(2));

            // apply knows it from the plan alone, and says what to do when the counter is shared.
            assertThat(apply(service), is(1));
            assertThat(err(), containsString("(shared.bill -> " + service + "/bill, shared.order -> " + service + "/order)"));
            assertThat(err(), containsString("migrate [shared] once on its own"));
            assertThat(apply(service, "--layout-config", yaml.toString()), is(1));
            assertThat("nothing applied", Files.exists(file(service + "-result.json")), is(false));
            assertThat("nothing sealed", Files.exists(Migration.sealsFile(file(service + "-result.json"))), is(false));
            assertThat(ranges(service), is(Map.of()));
            assertThat(prepared(service), is(false));

            // config writes nothing, not even with the generators named as new.
            assertThat(config(yaml, service, "--allow-new", "order", "--allow-new", "bill"), is(1));
            assertThat(err(), containsString("cosid.segment.provider.order.namespace = shared: segments of a namespace of their own, [shared]: 5.0 counts"
                + " them for this service alone (shared.order -> " + service + "/order)"));
            assertThat(err(), containsString("cosid.segment.provider.bill.namespace = shared: "));
            assertThat(Files.exists(file(service + "-5.yaml")), is(false));
        }
        assertThat("the 4.x counters are as they were", counters(), is(before));
    }

    @Test
    void applyRefusesBeforeItOpensAStoreOrWatchesOne() throws Exception {
        Path yaml = write("svc-a", yaml("svc-a", SHARED));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        Migration migration = new Migration(location -> {
            throw new AssertionError("opened the source");
        }, location -> {
            throw new AssertionError("opened the target");
        }, duration -> {
            throw new AssertionError("waited the quiet period");
        }, new PrintStream(out, true, StandardCharsets.UTF_8));
        MigrationAbortedException refused = assertThrows(MigrationAbortedException.class, () -> migration.apply(new Migration.ApplyOptions(
            file("svc-a-plan.json"), true, Duration.ofMinutes(2), 0, Duration.ZERO, true, SEALED, file("svc-a-result.json"), Map.of(), Map.of(), yaml, null)));
        assertThat(refused.getMessage(), containsString("--confirm-exclusive shared"));
    }

    @Test
    void aConfirmedNamespaceMigratesIntoTheService() throws Exception {
        Path yaml = write("svc-a", yaml("svc-a", SHARED));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(err(), apply("svc-a", "--layout-config", yaml.toString(), "--confirm-exclusive", "shared"), is(0));
        assertThat(Json.read(file("svc-a-result.json"), ApplyResult.class).confirmedExclusive(), is(List.of("shared")));
        assertThat(ranges("svc-a"), is(Map.of("svc-a/bill/20240101", 301L, "svc-a/invoice", 71L, "svc-a/order", 5001L)));
        assertThat(verify("svc-a"), is(0));
        assertThat(out(), not(containsString("WARNING")));
        // config takes the confirmation from the result, and says in the file what it rests on.
        assertThat(err(), config(yaml, "svc-a", "--result", result("svc-a")), is(0));
        assertThat(Files.readString(file("svc-a-5.yaml")), containsString("#  - cosid.segment.provider.order.namespace = shared: 5.0 segments have no"
            + " namespace of their own; 4.x counted shared.order, 5.0 counts svc-a/order, which issues ids apart only as confirmed: no service but those"
            + " config converts with the same apply result takes ids from shared.order (--confirm-exclusive shared)"));
        try (CosIdRuntime runtime = start("svc-a")) {
            assertThat(runtime.generator("order").generate(), is(5001L));
        }
    }

    @Test
    void aDefinitionCountsBeforeItsFirstId() throws Exception {
        // No key in the store yet: the definition is asked about all the same.
        Path yaml = write("svc-a", yaml("svc-a", "      refund: { namespace: later }\n"));
        assertThat(plan("svc-a", "planned", "--layout-config", yaml.toString()), is(0));
        assertThat(out(), containsString("(later.refund -> svc-a/refund)"));
        assertThat(apply("planned"), is(1));
        assertThat(err(), containsString("--confirm-exclusive later"));
        assertThat(ranges("svc-a"), is(Map.of()));
        // Confirmed, it is a new generator as any other.
        assertThat(err(), apply("planned", "--layout-config", yaml.toString(), "--confirm-exclusive", "later"), is(0));
        assertThat(config(yaml, "planned", "--result", result("planned")), is(1));
        assertThat(err(), config(yaml, "planned", "--result", result("planned"), "--allow-new", "refund"), is(0));
    }

    @Test
    void noConfirmationCoversACounterThePlanDoesNotHave() throws Exception {
        // An older counter of the same name in cosid.namespace: every command has a key svc-a/order to look at.
        execute("insert into cosid values ('svc-a.order', 100, 0)");
        final Map<String, Long> before = counters();
        Path yaml = write("svc-a", yaml("svc-a", "      order: { namespace: shared }\n"));
        // A plan without the 4.x configuration does not read [shared]: apply would leave shared.order as it is, confirmed or not.
        assertThat(plan("svc-a", "svc-a"), is(0));
        assertThat(apply("svc-a", "--layout-config", yaml.toString(), "--confirm-exclusive", "shared"), is(1));
        assertThat(err(), containsString("the plan does not have, [shared.order]: apply would neither migrate nor seal them. Plan again"));
        assertThat("nothing applied", ranges("svc-a"), is(Map.of()));
        assertThat("nothing sealed", counters(), is(before));

        // apply without the configuration cannot know; config can, and svc-a/order continues svc-a.order, 101 on.
        assertThat(err(), apply("svc-a"), is(0));
        assertThat(ranges("svc-a").get("svc-a/order"), is(101L));
        assertThat(config(yaml, "svc-a", "--result", result("svc-a"), "--confirm-exclusive", "shared"), is(1));
        assertThat(err(), containsString("does not have the 4.x counters [shared.order]"));
        assertThat(Files.exists(file("svc-a-5.yaml")), is(false));
        assertThat("4.x never issued from it, says the operator",
            config(yaml, "svc-a", "--result", result("svc-a"), "--confirm-exclusive", "shared", "--allow-new", "order"), is(0));
    }

    @Test
    void aProviderNamedDefaultDoesNotHideTheShare() throws Exception {
        // 5.0 has one generator [default] for both, 4.x two counters: the share's is still one other services may use.
        execute("insert into cosid values ('shared.__share__', 5000, 0), ('svc-a.default', 100, 0)");
        Path yaml = write("svc-a", yaml("svc-a", "      default: {}\n").replace("share: { enabled: false }", "share: { namespace: shared }"));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(out(), containsString("[shared]: 5.0 counts them for this service alone (shared.__share__ -> svc-a/default)"));
        assertThat(apply("svc-a"), is(1));
        assertThat(err(), containsString("--confirm-exclusive shared"));
        assertThat(config(yaml, "svc-a", "--allow-new", "default"), is(1));
        assertThat(err(), containsString("cosid.segment.share.namespace = shared: segments of a namespace of their own"));
        assertThat(ranges("svc-a"), is(Map.of()));
        // Confirmed, the one generator starts above both.
        assertThat(err(), apply("svc-a", "--confirm-exclusive", "shared"), is(0));
        assertThat(ranges("svc-a").get("svc-a/default"), is(5001L));
        assertThat(err(), config(yaml, "svc-a", "--result", result("svc-a")), is(0));
        assertThat(out(), containsString("4.x counted shared.__share__, 5.0 counts svc-a/default"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nameSpace", "NAMESPACE", "name-space", "name_space"})
    void everySpellingSpringBindsCounts(String spelling) throws Exception {
        execute("insert into cosid values ('shared.__share__', 10, 0), ('svc-a.order', 100, 0)");
        Path yaml = write("svc-a", yaml("svc-a", "      order: { " + spelling + ": shared }\n").replace("share: { enabled: false }",
            "SHARE: { " + spelling + ": shared }"));
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("4.x", new FileSystemResource(yaml))) {
            environment.getPropertySources().addFirst(source);
        }
        for (String prefix : List.of("cosid.segment.provider.order", "cosid.segment.share")) {
            assertThat("what 4.x read", Binder.get(environment).bind(prefix + ".namespace", String.class).get(), is("shared"));
        }
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(out(), containsString("(shared.__share__ -> svc-a/default, shared.order -> svc-a/order)"));
        assertThat(apply("svc-a"), is(1));
        assertThat(config(yaml, "svc-a", "--allow-new", "order", "--allow-new", "default"), is(1));
        assertThat(err(), containsString("cosid.segment.provider.order.namespace = shared: segments of a namespace of their own"));
        assertThat(ranges("svc-a"), is(Map.of()));
    }

    @Test
    void servicesOfOneNamespaceCountTogetherWhenConvertedWithTheOneResult() throws Exception {
        // The share is [segment-share] where the snowflake share is on, [default] elsewhere: a plan for each would split it.
        execute("insert into cosid values ('shared.__share__', 5000, 0)");
        String share = yaml("shop", "      invoice: {}\n").replace("share: { enabled: false }", "share: { namespace: shared }");
        Path one = write("one", share + "  machine: { enabled: true, distributor: { type: jdbc } }\n  snowflake: { enabled: true }\n");
        Path two = write("two", share);
        assertThat(plan("shop", "two", "--layout-config", two.toString()), is(0));
        assertThat("a plan of its own", out(), containsString("(shared.__share__ -> shop/default)"));
        assertThat(plan("shop", "one", "--layout-config", one.toString()), is(0));
        assertThat(out(), containsString("(shared.__share__ -> shop/segment-share)"));
        assertThat(out(), containsString("unless it has the same cosid.namespace and config converts it with the same apply result"));
        assertThat(err(), apply("one", "--layout-config", one.toString(), "--confirm-exclusive", "shared"), is(0));
        assertThat(err(), config(one, "one", "--result", result("one"), "--allow-new", "invoice"), is(0));
        assertThat(err(), config(two, "two", "--result", result("one"), "--allow-new", "invoice"), is(0));
        Set<Long> ids = new HashSet<>();
        try (CosIdRuntime first = start("one"); CosIdRuntime second = start("two")) {
            for (int i = 0; i < 100; i++) {
                ids.add(first.generator("segment-share").generate());
                ids.add(second.generator("segment-share").generate());
            }
        }
        assertThat(ids, hasSize(200));
        assertThat(ids, everyItem(greaterThan(5000L)));
    }

    // Each keeps the epoch its ids have. A plan and apply of its own would seal the counters again and could split the share.
    @Test
    void aServiceWithALayoutOfItsOwnIsConvertedWithTheOneResult() throws Exception {
        execute("insert into cosid values ('shop.order', 5000, 0)");
        String order = yaml("shop", "      order: {}\n") + "  machine: { enabled: true, distributor: { type: jdbc } }\n";
        Path one = write("one", order + "  snowflake: { enabled: true, provider: { trade: { epoch: 1600000000000 } } }\n");
        Path two = write("two", order + "  snowflake: { enabled: true, provider: { trade: { epoch: 1700000000000 } } }\n");
        assertThat(err(), plan("shop", "one", "--layout-config", one.toString()), is(0));
        assertThat(err(), apply("one", "--layout-config", one.toString()), is(0));
        assertThat(err(), config(one, "one", "--result", result("one")), is(0));
        assertThat(out(), not(containsString("other 4.x layouts")));
        assertThat(err(), config(two, "two", "--result", result("one")), is(0));
        assertThat(out(), allOf(containsString("WARNING other 4.x layouts than plan and apply checked (M3): trade (epoch=1700000000000 "),
            containsString("go on with this result, and do not apply again")));
    }

    @Test
    void theShareARenameAndEveryNamespaceCount() throws Exception {
        execute("insert into cosid values ('shared.__share__', 10, 0), ('other.stock', 20, 0)");
        Path yaml = write("svc-a", yaml("svc-a", SHARED + "      stock: { namespace: other }\n").replace("share: { enabled: false }",
            "share: { namespace: shared }"));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString(), "--rename", "order=orders"), is(0));
        assertThat(out(), containsString("[shared]: 5.0 counts them for this service alone (shared.__share__ -> svc-a/default, shared.bill -> svc-a/bill,"
            + " shared.order -> svc-a/orders)"));
        assertThat(out(), containsString("[other]: 5.0 counts them for this service alone (other.stock -> svc-a/stock)"));
        // Each namespace is confirmed on its own.
        assertThat(apply("svc-a", "--confirm-exclusive", "shared"), is(1));
        assertThat(err(), allOf(containsString("[other]"), not(containsString("[shared]"))));
        assertThat(ranges("svc-a"), is(Map.of()));
        assertThat(err(), apply("svc-a", "--confirm-exclusive", "shared", "--confirm-exclusive", "other"), is(0));
        assertThat(Json.read(file("svc-a-result.json"), ApplyResult.class).confirmedExclusive(), is(List.of("other", "shared")));
        assertThat(err(), config(yaml, "svc-a", "--result", result("svc-a")), is(0));
        assertThat(out(), containsString("cosid.segment.share.namespace = shared: "));
        assertThat(out(), containsString("4.x counted shared.__share__, 5.0 counts svc-a/default"));
        assertThat(out(), containsString("4.x counted shared.order, 5.0 counts svc-a/orders"));
    }

    @Test
    void theNamespaceOfTheServiceItselfIsNoSuchCase() throws Exception {
        execute("insert into cosid values ('svc-a.blank', 10, 0), ('svc-a.same', 20, 0)");
        Path yaml = write("svc-a", yaml("svc-a", "      blank: { namespace: \"\" }\n      same: { namespace: svc-a }\n      invoice: {}\n"));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(out(), not(containsString("--confirm-exclusive")));
        assertThat(err(), apply("svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(Json.read(file("svc-a-result.json"), ApplyResult.class).confirmedExclusive(), empty());
        assertThat(verify("svc-a"), is(0));
        assertThat(out(), not(containsString("WARNING")));
        assertThat(err(), config(yaml, "svc-a", "--result", result("svc-a")), is(0));
        assertThat(out(), not(containsString(".namespace")));
    }

    @Test
    void aNamespaceThatKeepsNoSegmentsIsNotConfirmed() throws Exception {
        Path yaml = write("svc-a", yaml("svc-a", SHARED));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(apply("svc-a", "--confirm-exclusive", "shared", "--confirm-exclusive", "shard"), is(1));
        assertThat(err(), containsString("--confirm-exclusive [shard]: the 4.x namespaces other than cosid.namespace that keep segments of this service are"
            + " [shared]"));
        assertThat(ranges("svc-a"), is(Map.of()));
        assertThat(config(yaml, "svc-a", "--allow-new", "order", "--allow-new", "bill", "--confirm-exclusive", "shard"), is(1));
        assertThat(err(), containsString("--confirm-exclusive [shard]"));
        assertThat(Files.exists(file("svc-a-5.yaml")), is(false));
    }

    @Test
    void aResultWithoutTheRecordAsksAgain() throws Exception {
        // The results of 5.0.0 to 5.1.1: apply did not ask then, and cannot run again once 5.0 does.
        Path yaml = write("svc-a", yaml("svc-a", SHARED));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(apply("svc-a", "--confirm-exclusive", "shared"), is(0));
        ObjectNode older = (ObjectNode) Json.MAPPER.readTree(file("svc-a-result.json").toFile());
        older.remove("confirmedExclusive");
        Files.writeString(file("svc-a-result.json"), older.toPrettyString());
        assertThat(Json.read(file("svc-a-result.json"), ApplyResult.class).confirmedExclusive(), nullValue());

        assertThat("a warning, no failure", verify("svc-a"), is(0));
        assertThat(out(), containsString("M1-M3 hold"));
        assertThat(out(), containsString("WARNING segments of a namespace of their own, [shared]: 5.0 counts them for this service alone (shared.bill ->"
            + " svc-a/bill, shared.order -> svc-a/order), and the result does not record that no other service takes ids from them"));
        assertThat(out(), containsString("Check every other service: one whose 4.x configuration counted the same names in [shared]"));

        assertThat(config(yaml, "svc-a", "--result", result("svc-a")), is(1));
        assertThat(Files.exists(file("svc-a-5.yaml")), is(false));
        assertThat(err(), config(yaml, "svc-a", "--result", result("svc-a"), "--confirm-exclusive", "shared"), is(0));
        assertThat(out(), containsString("5.0 counts svc-a/order, which issues ids apart only as confirmed"));
    }

    @Test
    void theConverterIsSafeByDefault() throws Exception {
        Path yaml = write("svc-a", yaml("svc-a", SHARED));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(apply("svc-a", "--confirm-exclusive", "shared"), is(0));
        ApplyResult result = Json.read(file("svc-a-result.json"), ApplyResult.class);
        ConfigConverter converter = new ConfigConverter(ZoneId.of("UTC"));
        assertThat(converter.convert(FlatConfig.load(yaml), null).problems(), hasSize(2));
        assertThat(converter.convert(FlatConfig.load(yaml), result).problems(), empty());
        // What svc-a confirmed says nothing about svc-b, which takes ids from the same counter.
        assertThat(converter.convert(FlatConfig.ofYaml(yaml("svc-b", SHARED)), result).problems(), hasItem(containsString("shared.order -> svc-b/order")));
        assertThat(converter.convert(FlatConfig.ofYaml(yaml("svc-b", SHARED)), null, Set.of("shared")).problems(), empty());
    }

    @Test
    void aSharedCounterMigratesOnceOnItsOwn() throws Exception {
        // 1. The shared namespace, once, every service that takes ids from it stopped: a 4.x configuration of its own.
        execute("insert into cosid values ('shared.__share__', 900, 0)");
        Path shared = write("shared", yaml("shared", SHARED).replace("share: { enabled: false }", "share: {}"));
        assertThat(err(), plan("shared", "shared", "--layout-config", shared.toString()), is(0));
        assertThat(out(), not(containsString("--confirm-exclusive")));
        assertThat(err(), apply("shared", "--layout-config", shared.toString()), is(0));
        assertThat(verify("shared"), is(0));
        assertThat(err(), config(shared, "shared", "--result", result("shared")), is(0));
        assertThat(ranges("shared"), is(Map.of("shared/bill/20240101", 301L, "shared/default", 901L, "shared/order", 5001L)));
        assertThat("sealed", counters().get("shared.order"), is(5000 + SEALED));

        for (String service : List.of("svc-a", "svc-b")) {
            // 2. Each service with the definitions taken out: nothing to confirm, and the seal is not read.
            Path own = write(service, yaml(service, "      invoice: {}\n"));
            assertThat(err(), plan(service, service, "--layout-config", own.toString()), is(0));
            assertThat(out(), not(containsString("shared")));
            assertThat(err(), apply(service, "--layout-config", own.toString()), is(0));
            assertThat(verify(service), is(0));
            assertThat(err(), config(own, service, "--result", result(service)), is(0));
            assertThat(ranges(service).keySet(), is(Set.of(service + "/invoice")));
            assertThat(Files.readString(file(service + "-5.yaml")), not(containsString("order")));
            // The share is taken out by turning it off: without its block 4.x has one, on by default, of the service's own.
            Path deleted = write(service + "-deleted", yaml(service, "      invoice: {}\n").replace("share: { enabled: false }", "share: {}"));
            assertThat(config(deleted, service + "-deleted", "--result", result(service)), is(1));
            assertThat(err(), containsString("segment generators [default] continue no key"));

            // A service that keeps them is still refused, the counter not sealed again.
            Path kept = write(service + "-kept", yaml(service, SHARED));
            assertThat(plan(service, service + "-kept", "--layout-config", kept.toString()), is(0));
            assertThat(apply(service + "-kept", "--layout-config", kept.toString()), is(1));
            assertThat(config(kept, service + "-kept", "--result", result(service)), is(1));
        }
        assertThat(counters().get("shared.order"), is(5000 + SEALED));
        assertThat("no service touched the shared counter", verify("shared"), is(0));

        // 3. Two applications on cosid.namespace [shared] count together; a service with generators of its own runs a
        // second runtime for them.
        List<Long> orders = new ArrayList<>();
        List<String> bills = new ArrayList<>();
        List<Long> invoices = new ArrayList<>();
        try (CosIdRuntime one = start("shared"); CosIdRuntime two = start("shared"); CosIdRuntime a = start("svc-a"); CosIdRuntime b = start("svc-b")) {
            for (int i = 0; i < 1000; i++) {
                for (CosIdRuntime runtime : List.of(one, two)) {
                    orders.add(runtime.generator("order").generate());
                    bills.add(runtime.text("bill").get());
                }
            }
            invoices.add(a.generator("invoice").generate());
            invoices.add(b.generator("invoice").generate());
        }
        assertThat(new HashSet<>(orders), hasSize(2000));
        assertThat(orders, everyItem(greaterThan(5000L)));
        // A period 4.x never opened: split per service, both would start it at 1.
        assertThat(new HashSet<>(bills), hasSize(2000));
        assertThat(invoices, is(List.of(71L, 41L)));
    }

    @Test
    void aMachineNamespaceReadsItsGroupKeysWithTheirPatterns() throws Exception {
        // yyMM keys read as years: shared/monthly/2401, a key 5.0 never opens, and the month would start over at 1. The
        // share too, whose 5.0 name is [segment-share] in the service and [default] in its own namespace.
        execute("insert into cosid values ('shared.monthly@2401', 300, 0), ('shared.__share__@2401', 40, 0), ('svc-a.monthly@2402', 7, 0)");
        String monthly = "group: { by: year_month, pattern: yyMM } }";
        Path service = write("svc-a", yaml("svc-a", "      monthly: { namespace: shared, " + monthly + "\n").replace("share: { enabled: false }",
            "share: { namespace: shared, " + monthly) + "  machine: { enabled: true, distributor: { type: jdbc } }\n  snowflake: { enabled: true }\n"
            + "  generator: { enabled: true, namespace: shared }\n");
        assertThat(err(), plan("shared", "shared", "--layout-config", service.toString(), "--slot-offset", "0"), is(0));
        assertThat(err(), apply("shared", "--layout-config", service.toString()), is(0));
        assertThat(ranges("shared"), is(Map.of("shared/bill/20240101", 301L, "shared/default/202401", 41L, "shared/monthly/202401", 301L, "shared/order",
            5001L)));
        assertThat(verify("shared"), is(0));
        Path shared = write("shared", yaml("shared", SHARED + "      monthly: { " + monthly + "\n").replace("share: { enabled: false }",
            "share: { " + monthly));
        assertThat(err(), config(shared, "shared", "--result", result("shared")), is(0));
    }

    @Test
    void aMachineNamespaceThatKeepsSegmentsTooMigratesOnItsOwn() throws Exception {
        // cosid.generator.namespace and a segment in one namespace: its own plan (§2.7) takes shared.order to shared/order,
        // splitting nothing, and leaves other.stock alone, so only the service's plan asks.
        Path yaml = write("svc-a", yaml("svc-a", "      order: { namespace: shared }\n      stock: { namespace: other }\n")
            + "  machine: { enabled: true, distributor: { type: jdbc } }\n  generator: { enabled: true, namespace: shared }\n");
        assertThat(err(), plan("shared", "shared", "--layout-config", yaml.toString(), "--slot-offset", "0"), is(0));
        assertThat(out(), not(containsString("--confirm-exclusive")));
        assertThat(err(), apply("shared", "--layout-config", yaml.toString()), is(0));
        assertThat(ranges("shared"), is(Map.of("shared/bill/20240101", 301L, "shared/order", 5001L)));
        assertThat(err(), config(write("shared", yaml("shared", SHARED)), "shared", "--result", result("shared")), is(0));
        assertThat(plan("svc-a", "svc-a", "--layout-config", yaml.toString()), is(0));
        assertThat(apply("svc-a", "--layout-config", yaml.toString()), is(1));
        assertThat(err(), allOf(containsString("(shared.order -> svc-a/order)"), containsString("(other.stock -> svc-a/stock)")));
    }
}
