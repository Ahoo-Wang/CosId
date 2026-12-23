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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

import me.ahoo.cosid.codec.DatePrefix;
import me.ahoo.cosid.migration.config.ConfigConverter;
import me.ahoo.cosid.migration.config.FlatConfig;
import me.ahoo.cosid.migration.config.Legacy4x;
import me.ahoo.cosid.runtime.CodecSpec;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.GroupedCodecSpec;
import me.ahoo.cosid.runtime.MachineSpec;
import me.ahoo.cosid.GroupedId;
import me.ahoo.cosid.observe.GeneratorListener;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.RuntimeSpec;
import me.ahoo.cosid.segment.PeriodicSegmentGenerator;
import me.ahoo.cosid.spring.autoconfigure.CosIdProperties;
import me.ahoo.cosid.spring.autoconfigure.CosIdSpecs;
import me.ahoo.cosid.store.Store;
import me.ahoo.cosid.store.StoreConfig;
import me.ahoo.cosid.store.StoreOptions;
import me.ahoo.cosid.store.StoreProvider;
import me.ahoo.cosid.store.remote.RemoteStoreProvider;
import me.ahoo.cosid.store.tck.InMemoryStore;
import me.ahoo.cosid.store.tck.ManualClock;
import me.ahoo.cosid.time.Layout;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * Every {@code config} golden binds as a 5.0 application binds it: Spring Boot's YAML loader and {@link Binder} into
 * R3-S's {@link CosIdProperties}, then {@link CosIdSpecs#toSpec} into a {@link RuntimeSpec}.
 */
class ConfigBindingTest {
    @ParameterizedTest
    @ValueSource(strings = {"yaml", "properties", "segments-only", "edge"})
    void theGoldenBindsToARuntimeSpec(String golden) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load(golden,
            new FileSystemResource(MigrationScenarioTest.resource("config/" + golden + "/expected.yaml")))) {
            environment.getPropertySources().addFirst(source);
        }
        // The placeholders config writes for slots it cannot know.
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("POD_ORDINAL", "3", "COSID_SLOT", "5")));
        CosIdProperties properties = Binder.get(environment).bindOrCreate(CosIdProperties.PREFIX, Bindable.of(CosIdProperties.class));
        RuntimeSpec spec = CosIdSpecs.toSpec(properties, ZoneId.of("UTC"));
        assertThat(spec.namespace(), is(properties.namespace()));
        assertThat(spec.generators().keySet(), is(properties.generators().keySet()));
        // Every store's options are its provider's (R2-mig-04), as the runtime checks them at the start.
        spec.stores().forEach((name, store) -> StoreOptions.resolve(name, provider(store.type()), store.options()));
        // Every store opens through its real provider config; only the remote one opens without a server behind it.
        spec.stores().forEach((name, store) -> {
            if (RemoteStoreProvider.TYPE.equals(store.type())) {
                try (Store remote = new RemoteStoreProvider().open(StoreConfig.builder(name, store.type())
                    .timeout(store.timeout())
                    .options(store.options())
                    .build())) {
                    assertThat(remote.ranges(), notNullValue());
                } catch (Exception e) {
                    throw new AssertionError("store [" + name + "] does not open: " + e, e);
                }
            }
        });
    }

    @Test
    void theGroupPrefixFormsOf4xBindToTheirPeriodItems() throws IOException {
        RuntimeSpec spec = edgeSpec();
        // before-prefix = false: the period around the business prefix, inside the suffix.
        assertThat(codecOf(spec, "grouped"), is(new GroupedCodecSpec.DatePrefix("-",
            List.of(new CodecSpec.Radix(62, 11, true), new CodecSpec.Prefix("G-")), List.of(new CodecSpec.Suffix("!")))));
        // before-prefix = true (the default): the period right around the value, inside the date prefix and prefix.
        assertThat(codecOf(spec, "grouped-inside"), is(new GroupedCodecSpec.DatePrefix("/", List.of(new CodecSpec.Radix(36, 13, true)),
            List.of(new CodecSpec.DatePrefix("yy", "-", DatePrefix.Source.NOW, ZoneId.of("UTC")), new CodecSpec.Prefix("P")))));
        // enabled = false: the value alone.
        assertThat(codecOf(spec, "grouped-plain"), is(new GroupedCodecSpec.ValueOnly(List.of(new CodecSpec.Prefix("N")))));
    }

    @Test
    void theSequenceResetThresholdOf4xKeepsItsLayout() throws IOException {
        // cosid.snowflake.share.sequence-reset-threshold = 7 in the edge input: converted, and bound to the same layout.
        Legacy4x legacy = new Legacy4x(FlatConfig.load(MigrationScenarioTest.resource("config/edge/input.yaml")));
        Layout layout = ConfigConverter.targetLayouts(legacy).get(Legacy4x.DEFAULT);
        assertThat(layout.seqResetThreshold(), is(7L));
        assertThat(((GeneratorSpec.Snowflake) edgeSpec().generators().get(Legacy4x.DEFAULT)).layout(), is(layout));
        assertThat(ConfigConverter.layoutsOf5(FlatConfig.load(MigrationScenarioTest.resource("config/edge/expected.yaml"))).get(Legacy4x.DEFAULT),
            is(layout));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aThresholdAloneKeepsThePreset(@TempDir Path dir) throws IOException {
        // R1-x-04: a 4.x preset layout with its own sequence-reset-threshold is the preset plus seq-reset-threshold.
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: scatter
              snowflake:
                enabled: true
                share: { sequence-reset-threshold: 100 }
                provider:
                  seconds: { timestamp-unit: second, timestamp-bit: 31, sequence-bit: 22, sequence-reset-threshold: 5 }
                  js-ms: { machine-bit: 3, sequence-bit: 9, sequence-reset-threshold: 5 }
                  js-s: { timestamp-unit: second, timestamp-bit: 31, machine-bit: 3, sequence-bit: 19, sequence-reset-threshold: 5 }
              generator: { enabled: true, sequence-reset-threshold: 7 }
            """);
        Legacy4x legacy = new Legacy4x(FlatConfig.load(input));
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(legacy.config(), null);
        Map<String, Object> cosid = (Map<String, Object>) conversion.model().get("cosid");
        Map<String, Object> generator = (Map<String, Object>) ((Map<String, Object>) cosid.get("generators")).get(Legacy4x.DEFAULT);
        assertThat(generator.get("layout"), is("SNOWFLAKE_MS"));
        assertThat(generator.get("seq-reset-threshold"), is(100L));
        assertThat(conversion.report(), not(hasItem(containsString("no 5.0 preset"))));
        // The cosid80 threshold is written as such (D36), not taken for other bits.
        Map<String, Object> cosid80 = (Map<String, Object>) ((Map<String, Object>) cosid.get("generators")).get("cosid");
        assertThat(cosid80.get("seq-reset-threshold"), is(7L));
        assertThat(cosid80.containsKey("seq-bits"), is(false));
        Path output = dir.resolve("application-5.yaml");
        conversion.write(output);
        assertThat(((GeneratorSpec.CosId80) specOf(output).generators().get("cosid")).layout(),
            is(new Layout(java.time.Instant.EPOCH, java.time.temporal.ChronoUnit.MILLIS, 44, 20, 16, 7)));
        Layout layout = legacy.snowflakeLayout("cosid.snowflake.share");
        assertThat(layout.seqResetThreshold(), is(100L));
        RuntimeSpec spec = specOf(output);
        assertThat(((GeneratorSpec.Snowflake) spec.generators().get(Legacy4x.DEFAULT)).layout(), is(layout));
        Map<String, Object> generators = (Map<String, Object>) cosid.get("generators");
        Map<String, String> presets = Map.of("seconds", "SNOWFLAKE_S", "js-ms", "JS_SAFE_MS", "js-s", "JS_SAFE_S");
        presets.forEach((name, preset) -> {
            Map<String, Object> provider = (Map<String, Object>) generators.get(name);
            assertThat(name, provider.get("layout"), is(preset));
            assertThat(name, provider.get("seq-reset-threshold"), is(5L));
            assertThat(name, ((GeneratorSpec.Snowflake) spec.generators().get(name)).layout(),
                is(legacy.snowflakeLayout("cosid.snowflake.provider." + name)));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void theCosIdGeneratorKeepsItsBitsAndItsSharedNamespace(@TempDir Path dir) throws IOException {
        // D36 and D37: the 4.x bits, a threshold beyond the sequence range taken as the largest, unpadded friendly text,
        // and the shared cosid.generator.namespace as the named machine "generator".
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: orders
              machine: { enabled: true, distributor: { type: redis, redis: { uri: "redis://localhost:6379" } } }
              generator:
                enabled: true
                namespace: global-ids
                type: friendly
                zone-id: UTC
                timestamp-bit: 42
                machine-bit: 16
                sequence-bit: 20
                sequence-reset-threshold: 9999999
                pad-start: false
            """);
        Legacy4x legacy = new Legacy4x(FlatConfig.load(input));
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(legacy.config(), null);
        Map<String, Object> cosid = (Map<String, Object>) conversion.model().get("cosid");
        Map<String, Object> cosid80 = (Map<String, Object>) ((Map<String, Object>) cosid.get("generators")).get("cosid");
        assertThat(cosid80.get("machine"), is("generator"));
        assertThat(cosid80.get("seq-reset-threshold"), is((1L << 20) - 1));
        assertThat(conversion.report(), hasItem(containsString("cosid.generator.sequence-reset-threshold = 9999999 exceeds the sequence range")));
        assertThat(conversion.report(), hasItem(containsString("no apply result of this service with the migrated shared namespace [global-ids]")));
        Path output = dir.resolve("application-5.yaml");
        conversion.write(output);
        RuntimeSpec spec = specOf(output);
        GeneratorSpec.CosId80 generator = (GeneratorSpec.CosId80) spec.generators().get("cosid");
        assertThat(generator.layout(), is(new Layout(java.time.Instant.EPOCH, java.time.temporal.ChronoUnit.MILLIS, 42, 16, 20, (1L << 20) - 1)));
        assertThat(generator.codec(), is(new me.ahoo.cosid.runtime.PartsCodecSpec.Friendly(ZoneId.of("UTC"), false)));
        assertThat(generator.machine(), is(java.util.Optional.of("generator")));
        me.ahoo.cosid.runtime.MachineSpec.Leased machine = (me.ahoo.cosid.runtime.MachineSpec.Leased) spec.machines().get("generator");
        assertThat(machine.namespace(), is(java.util.Optional.of("global-ids")));
        assertThat(machine.slotOffset(), is(0));
        assertThat(machine.bits(), is(10));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aStaticDefaultMachineGivesAStaticGeneratorMachine(@TempDir Path dir) throws IOException {
        // A manual 4.x machine: the shared namespace becomes a static named machine whose slot each service sets.
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: orders
              machine: { enabled: true, distributor: { type: manual, manual: { machine-id: 7 } } }
              generator:
                enabled: true
                namespace: global-ids
                type: radix
                pad-start: false
            """);
        Legacy4x legacy = new Legacy4x(FlatConfig.load(input));
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(legacy.config(), null);
        Map<String, Object> cosid = (Map<String, Object>) conversion.model().get("cosid");
        Map<String, Object> generator = (Map<String, Object>) ((Map<String, Object>) cosid.get("machines")).get("generator");
        assertThat(generator.get("namespace"), is("global-ids"));
        assertThat(generator.get("static"), is(Map.of("slot", "${COSID_GENERATOR_SLOT}")));
        assertThat(conversion.report(), hasItem(containsString("cosid.machines.generator.static.slot is ${COSID_GENERATOR_SLOT}")));
        assertThat(conversion.report(), hasItem(containsString("cosid.generator.pad-start = false: 4.x applies it to friendly text only")));
    }

    @Test
    void theStatefulSetSlotBindsFromThePodOrdinal() throws IOException {
        MachineSpec.Static machine = (MachineSpec.Static) edgeSpec().machine().orElseThrow();
        assertThat(machine.slot(), is(3));
        assertThat(machine.bits(), is(8));
    }

    private static StoreProvider provider(String type) {
        for (StoreProvider provider : ServiceLoader.load(StoreProvider.class)) {
            if (provider.type().equals(type)) {
                return provider;
            }
        }
        throw new AssertionError("No store provider of type " + type);
    }

    @Test
    void theStoreOptionsOf4xKeepTheirMeaning(@TempDir Path dir) throws IOException {
        // R2-mig-04: wait-replicas N waits for N replicas (not WAIT 1), the write concern and the fetch plan carry over.
        Path redis = dir.resolve("redis.yaml");
        Files.writeString(redis, """
            cosid:
              namespace: shop
              machine:
                enabled: true
                distributor: { type: mongo, mongo: { database: ids, write-concern: w2 } }
              snowflake: { enabled: true }
              segment:
                enabled: true
                distributor: { type: redis, redis: { wait-replicas: 2, wait-timeout: 1s } }
            """);
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(FlatConfig.load(redis), null);
        assertThat(conversion.report(), hasItem(containsString("wait-timeout = 1s: 5.0 waits for the replicas within the store timeout")));
        assertThat(conversion.report(), not(hasItem(containsString("write-concern"))));
        Path output = dir.resolve("redis-5.yaml");
        conversion.write(output);
        RuntimeSpec spec = specOf(output);
        assertThat(spec.stores().get("redis").options().get("wait"), is("2"));
        assertThat(spec.stores().get("mongo").options(), is(Map.of("database", "ids", "writeConcern", "w2")));
        spec.stores().forEach((name, store) -> StoreOptions.resolve(name, provider(store.type()), store.options()));

        Path jdbc = dir.resolve("jdbc.yaml");
        Files.writeString(jdbc, """
            cosid:
              namespace: shop
              segment:
                enabled: true
                distributor: { type: jdbc, jdbc: { fetch-plan: transaction, query-timeout: 3s } }
            """);
        conversion = new ConfigConverter(ZoneId.of("UTC")).convert(FlatConfig.load(jdbc), null);
        assertThat(conversion.report(), not(hasItem(containsString("fetch-plan"))));
        output = dir.resolve("jdbc-5.yaml");
        conversion.write(output);
        spec = specOf(output);
        assertThat(spec.stores().get("jdbc").options(), is(Map.of("fetchPlan", "transaction")));
        StoreOptions.resolve("jdbc", provider("jdbc"), spec.stores().get("jdbc").options());
    }

    @Test
    @SuppressWarnings("unchecked")
    void snowflakesOfOneNamespaceOfTheirOwnShareANamedMachine(@TempDir Path dir) throws IOException {
        // R2-parity-01: each namespace of its own is one named machine, its bits those of the fewest node bits.
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: orders
              machine: { enabled: true, distributor: { type: manual, manual: { machine-id: 3 } } }
              snowflake:
                enabled: true
                share: { namespace: global.ids }
                provider:
                  trace: { namespace: global.ids, machine-bit: 8, sequence-bit: 14 }
                  local: { namespace: orders }
            """);
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(FlatConfig.load(input), null);
        Map<String, Object> cosid = (Map<String, Object>) conversion.model().get("cosid");
        Map<String, Object> machines = (Map<String, Object>) cosid.get("machines");
        assertThat(machines.keySet(), is(Set.of("global-ids")));
        Map<String, Object> named = (Map<String, Object>) machines.get("global-ids");
        assertThat(named.get("namespace"), is("global.ids"));
        assertThat(named.get("static"), is(Map.of("bits", 8, "slot", "${COSID_GLOBAL_IDS_SLOT}")));
        Map<String, Object> generators = (Map<String, Object>) cosid.get("generators");
        assertThat(((Map<String, Object>) generators.get(Legacy4x.DEFAULT)).get("machine"), is("global-ids"));
        assertThat(((Map<String, Object>) generators.get("trace")).get("machine"), is("global-ids"));
        // The namespace of the service itself is the default machine.
        assertThat(((Map<String, Object>) generators.get("local")).containsKey("machine"), is(false));
        assertThat(conversion.report(), hasItem(containsString("cosid.snowflake.share.namespace, cosid.snowflake.provider.trace.namespace = global.ids")));
        assertThat(conversion.report(), not(hasItem(containsString("cosid.snowflake.provider.trace.namespace = global.ids: no 5.0 counterpart"))));
        Path output = dir.resolve("application-5.yaml");
        conversion.write(output);
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("named", new FileSystemResource(output))) {
            environment.getPropertySources().addFirst(source);
        }
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("COSID_SLOT", "5", "COSID_GLOBAL_IDS_SLOT", "9")));
        RuntimeSpec spec = CosIdSpecs.toSpec(Binder.get(environment).bindOrCreate(CosIdProperties.PREFIX, Bindable.of(CosIdProperties.class)),
            ZoneId.of("UTC"));
        MachineSpec.Static machine = (MachineSpec.Static) spec.machines().get("global-ids");
        assertThat(machine.namespace(), is(java.util.Optional.of("global.ids")));
        assertThat(machine.bits(), is(8));
        assertThat(machine.slot(), is(9));
        assertThat(((GeneratorSpec.Snowflake) spec.generators().get("trace")).machine(), is(java.util.Optional.of("global-ids")));
    }

    private static GroupedCodecSpec codecOf(RuntimeSpec spec, String generator) {
        return ((GeneratorSpec.PeriodicSegment) spec.generators().get(generator)).codec();
    }

    private static RuntimeSpec edgeSpec() throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("edge",
            new FileSystemResource(MigrationScenarioTest.resource("config/edge/expected.yaml")))) {
            environment.getPropertySources().addFirst(source);
        }
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("POD_ORDINAL", "3")));
        return CosIdSpecs.toSpec(Binder.get(environment).bindOrCreate(CosIdProperties.PREFIX, Bindable.of(CosIdProperties.class)), ZoneId.of("UTC"));
    }

    /** Binds a golden as {@link #theGoldenBindsToARuntimeSpec} does. */
    static RuntimeSpec spec(String golden) throws IOException {
        return specOf(MigrationScenarioTest.resource("config/" + golden + "/expected.yaml"));
    }

    /** Binds a YAML file as a 5.0 application does, the slot placeholders set. */
    static RuntimeSpec specOf(Path yaml) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load(yaml.getFileName().toString(), new FileSystemResource(yaml))) {
            environment.getPropertySources().addFirst(source);
        }
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("POD_ORDINAL", "3", "COSID_SLOT", "5")));
        return CosIdSpecs.toSpec(Binder.get(environment).bindOrCreate(CosIdProperties.PREFIX, Bindable.of(CosIdProperties.class)), ZoneId.of("UTC"));
    }

    @Test
    void aNonZero4xOffsetStartsNewKeysAtOffsetPlusOne() throws IOException {
        RuntimeSpec spec = spec("yaml");
        assertThat(((GeneratorSpec.Segment) spec.generators().get("order")).batch().initialOffset(), is(10_001L));
        GeneratorSpec.PeriodicSegment bill = (GeneratorSpec.PeriodicSegment) spec.generators().get("bill");
        assertThat(bill.batch().initialOffset(), is(20_001L));
        // Offset 0: the migrated next value of apply-result.json (R2-mig-01), above the 5.0 default 1 = the 4.x 0 + 1.
        assertThat(((GeneratorSpec.Segment) spec("segments-only").generators().get("invoice")).batch().initialOffset(), is(42L));

        // A migrated period continues from its 4.x value; the next, new period starts at offset + 1 as in 4.x.
        InMemoryStore store = new InMemoryStore();
        ManualClock clock = new ManualClock(LocalDate.of(2026, 10, 26).atTime(12, 0).atZone(bill.zone()).toInstant().toEpochMilli());
        store.reserve("shop/bill/20261026", 1, 20_500);
        try (PeriodicSegmentGenerator generator = new PeriodicSegmentGenerator("bill", "shop/bill", bill.period(), bill.zone(), store, bill.batch(),
            bill.periodic(), Runnable::run, clock, GeneratorListener.NOOP)) {
            assertThat(generator.generate(), is(new GroupedId("20261026", 20_501)));
            clock.advance(Duration.ofDays(1));
            assertThat(generator.generate(), is(new GroupedId("20261027", 20_001)));
        }
    }

    @Test
    void aProxyBecomesTheRemoteStoreWithItsOptions() throws IOException {
        RuntimeSpec spec = spec("edge");
        assertThat(spec.stores().get("remote").type(), is("remote"));
        assertThat(spec.stores().get("remote").options(), is(Map.of("baseUrl", "https://cosid-server.example:8688", "token", "secret-token",
            "connectTimeout", "3s", "requestTimeout", "4s")));
    }

    @Test
    void aDottedGeneratorNameBindsAsAnApplicationBindsIt(@TempDir Path dir) throws IOException {
        // #1446 review: the converted YAML must bracket a dotted generator name, or a 5.0 application binds no
        // generator from it (Spring reads `orders.Order:` as nesting, not as one entry name).
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: shop
              snowflake: { enabled: false }
              segment:
                enabled: true
                share: { enabled: false }
                distributor: { type: jdbc }
                provider:
                  "[orders.Order]": { step: 50 }
            """);
        Legacy4x legacy = new Legacy4x(FlatConfig.load(input));
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(legacy.config(), null);
        Path output = dir.resolve("application-5.yaml");
        conversion.write(output);
        assertThat(Files.readString(output), containsString("[orders.Order]"));
        RuntimeSpec spec = specOf(output);
        assertThat(spec.generators().keySet(), is(Set.of("orders.Order")));
        assertThat(((GeneratorSpec.Segment) spec.generators().get("orders.Order")).batch().step(), is(50L));
    }

    @Test
    void aDottedGeneratorNameBindsStrictlyAsAnApplicationBindsIt(@TempDir Path dir) throws IOException {
        // #1446 review: the strict bind a 5.0 application uses fails startup on any key that binds to nothing,
        // so it catches an unbracketed dotted name where the lenient Binder would silently drop the generator.
        Path input = dir.resolve("application.yaml");
        Files.writeString(input, """
            cosid:
              namespace: shop
              snowflake: { enabled: false }
              segment:
                enabled: true
                share: { enabled: false }
                distributor: { type: jdbc }
                provider:
                  "[orders.Order]": { step: 50 }
            """);
        Legacy4x legacy = new Legacy4x(FlatConfig.load(input));
        ConfigConverter.Conversion conversion = new ConfigConverter(ZoneId.of("UTC")).convert(legacy.config(), null);
        Path output = dir.resolve("application-5.yaml");
        conversion.write(output);
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load(output.getFileName().toString(), new FileSystemResource(output))) {
            environment.getPropertySources().addFirst(source);
        }
        environment.getPropertySources().addLast(new MapPropertySource("slots", Map.of("POD_ORDINAL", "3", "COSID_SLOT", "5")));
        CosIdProperties properties = CosIdSpecs.bind(ConfigurationPropertySources.get(environment),
            new PropertySourcesPlaceholdersResolver(environment));
        RuntimeSpec spec = CosIdSpecs.toSpec(properties, ZoneId.of("UTC"));
        assertThat(spec.generators().keySet(), is(Set.of("orders.Order")));
        assertThat(((GeneratorSpec.Segment) spec.generators().get("orders.Order")).batch().step(), is(50L));
    }

    @Test
    void edgeCosIdGeneratorAndCosIdProviderPassM3() {
        // MIG-06: when a provider named "cosid" exists alongside CosIdGenerator, the CosIdGenerator resolves to
        // "cosid80" consistently across Legacy4x.layouts(), ConfigConverter.targetLayouts(), and convert() so M3 passes.
        Legacy4x legacy = new Legacy4x(FlatConfig.load(MigrationScenarioTest.resource("config/edge/input.yaml")));
        assertThat(legacy.cosidGeneratorName(), is("cosid80"));
        Path expected = MigrationScenarioTest.resource("config/edge/expected.yaml");
        List<LayoutCheck> checks = Migration.layouts(legacy, FlatConfig.load(expected), System.currentTimeMillis());
        assertThat(checks.stream().map(LayoutCheck::generator).toList(), is(List.of(Legacy4x.DEFAULT, "cosid", "odd", "cosid80")));
        assertThat(checks.stream().allMatch(LayoutCheck::ok), is(true));
    }
}
