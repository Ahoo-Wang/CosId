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
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.migration.source.SourceReader;
import me.ahoo.cosid.migration.source.SourceSnapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Edge paths of {@link SealCheckpoint}, {@link Json#writeAtomic(Path, Object)}, and {@link LegacySnapshot}.
 */
class SealCheckpointAndJsonTest {

    @Test
    void sealCheckpointCopiesAndDefaultsNullSeals(@TempDir Path dir) {
        SealCheckpoint empty = new SealCheckpoint(SealCheckpoint.FORMAT, "sha-1", "shop", null);
        assertThat(empty.seals(), is(Map.of()));

        Map<String, SealCheckpoint.Entry> mutable = new HashMap<>();
        SealCheckpoint.Entry entry = new SealCheckpoint.Entry("shop", "order", 100L, 1000L, 1100L);
        mutable.put("shop.order", entry);
        SealCheckpoint copy = new SealCheckpoint(SealCheckpoint.FORMAT, "sha-1", "shop", mutable);
        mutable.clear();
        assertThat(copy.seals(), is(Map.of("shop.order", entry)));
        assertThrows(UnsupportedOperationException.class, () -> copy.seals().put("other", entry));

        assertThat(Migration.sealsFile(dir.resolve("apply-result.json")), is(dir.resolve("apply-result.seals.json")));
        assertThat(Migration.sealsFile(dir.resolve("apply-result")), is(dir.resolve("apply-result.seals.json")));
    }

    @Test
    void jsonWriteAtomicCreatesOverwritesAndCleansUpOnFailure(@TempDir Path dir) throws IOException {
        Path nested = dir.resolve("nested/sub/checkpoint.json");
        SealCheckpoint first = new SealCheckpoint(SealCheckpoint.FORMAT, "sha-1", "shop",
            Map.of("shop.order", new SealCheckpoint.Entry("shop", "order", 10L, 100L, 110L)));
        Json.writeAtomic(nested, first);
        assertThat(Json.read(nested, SealCheckpoint.class), is(first));

        SealCheckpoint second = new SealCheckpoint(SealCheckpoint.FORMAT, "sha-1", "shop",
            Map.of("shop.order", new SealCheckpoint.Entry("shop", "order", 20L, 100L, 120L)));
        Json.writeAtomic(nested, second);
        assertThat(Json.read(nested, SealCheckpoint.class), is(second));
        assertThat("no leftover temp files after overwrite", tmpFiles(nested.getParent()), empty());

        // Serialization failure cleans up its temp file and wraps as UncheckedIOException.
        Path badValueTarget = dir.resolve("nested/sub/bad-value.json");
        assertThrows(UncheckedIOException.class, () -> Json.writeAtomic(badValueTarget, new Object()));
        assertThat(Files.exists(badValueTarget), is(false));
        assertThat("no leftover temp files after serialization error", tmpFiles(badValueTarget.getParent()), empty());

        // Move failure onto a non-empty directory cleans up its temp file and throws UncheckedIOException.
        Path nonEmptyDir = dir.resolve("occupied");
        Files.createDirectories(nonEmptyDir);
        Files.writeString(nonEmptyDir.resolve("keep.txt"), "data");
        assertThrows(UncheckedIOException.class, () -> Json.writeAtomic(nonEmptyDir, first));
        assertThat("no leftover temp files after move error", tmpFiles(dir), empty());

        // Corrupt JSON and missing files report UncheckedIOException.
        Path corrupt = dir.resolve("corrupt.json");
        Files.writeString(corrupt, "{not-valid-json");
        UncheckedIOException readError = assertThrows(UncheckedIOException.class, () -> Json.read(corrupt, SealCheckpoint.class));
        assertThat(readError.getMessage(), containsString("Reading"));
        assertThrows(UncheckedIOException.class, () -> Json.read(dir.resolve("missing.json"), SealCheckpoint.class));
        assertThrows(UncheckedIOException.class, () -> Json.sha256(dir.resolve("missing.json")));
    }

    @Test
    void legacySnapshotFiltersOwnedProblemsAndMergesSeparateMachineStore() {
        SourceReader segments = stubReader(ns -> switch (ns) {
            case "shop" -> new SourceSnapshot(
                Map.of("order", 10L, "v2.item", 20L, "v2.item@202611", 30L),
                Map.of(),
                0L,
                List.of(
                    "cosid:{shop.v2.bad}.adder: not a number",
                    "cosid:{shop.v2}.adder: bad",
                    "cosid:{shop.other}.adder: bad",
                    "/cosid/shop.v2.weird: bad",
                    "/cosid/shop.v2/__itc_idx/h1: unreadable",
                    "shop.v2.odd: missing",
                    "shop.odd: missing",
                    "raw-no-colon"
                ),
                -1);
            case "shop.v2" -> new SourceSnapshot(
                Map.of("item", 20L, "item@202611", 30L, "ignored", 99L),
                Map.of(),
                0L,
                List.of("shop.v2.odd: missing"),
                -1);
            default -> throw new AssertionError("unexpected namespace " + ns);
        });
        SourceReader machines = stubReader(ns -> switch (ns) {
            case "shop" -> new SourceSnapshot(
                Map.of(),
                Map.of("0", "0|1000"),
                1000L,
                List.of("shop.odd: missing", "shop.v2.m: bad", "machine-only: corrupt"),
                0);
            case "shop.v2" -> new SourceSnapshot(
                Map.of(),
                Map.of("1", "1|2000"),
                2000L,
                List.of(),
                1);
            default -> throw new AssertionError("unexpected namespace " + ns);
        });

        LegacySnapshot snapshot = LegacySnapshot.read(segments, machines, "shop", Map.of("shop.v2", Set.of("item")));
        assertThat(snapshot.segments(), is(Map.of(
            new LegacySnapshot.Key("shop", "order"), 10L,
            new LegacySnapshot.Key("shop.v2", "item"), 20L,
            new LegacySnapshot.Key("shop.v2", "item@202611"), 30L
        )));
        assertThat(snapshot.maxTimestamp(), is(2000L));
        assertThat(snapshot.maxMachineId("shop"), is(0));
        assertThat(snapshot.maxMachineId("shop.v2"), is(1));
        assertThat(snapshot.maxMachineId("unknown"), is(-1));
        assertThat(snapshot.unrecognized(), containsInAnyOrder(
            "cosid:{shop.other}.adder: bad",
            "/cosid/shop.v2/__itc_idx/h1: unreadable",
            "shop.odd: missing",
            "raw-no-colon",
            "shop.v2.odd: missing",
            "machine-only: corrupt"
        ));
        assertThat(snapshot.unrecognized(), not(hasItem(containsString("shop.v2.bad"))));
        assertThat(snapshot.unrecognized(), not(hasItem(containsString("shop.v2.weird"))));
        assertThat(snapshot.unrecognized(), not(hasItem(containsString("shop.v2.m"))));
        assertThat(snapshot.unmapped(), hasItem("raw-no-colon"));
        assertThat(snapshot.unmapped(), hasItem("machine-only"));
        assertThat(snapshot.unmapped(), hasItem("shop.odd"));
        assertThat(snapshot.unmapped(), hasItem("shop.v2.odd"));

        LegacySnapshot later = new LegacySnapshot(
            Map.of(new LegacySnapshot.Key("shop", "order"), 15L, new LegacySnapshot.Key("shop", "added"), 1L),
            Map.of("shop/0", "0|3000"),
            3000L,
            List.of(),
            Set.of(),
            Map.of("shop", 0));
        List<String> changes = later.changesSince(snapshot);
        assertThat(changes, hasItem("segment [shop.order]: 10 -> 15"));
        assertThat(changes, hasItem("segment [shop.added]: (none) -> 1"));
        assertThat(changes, hasItem("segment [shop.v2.item]: 20 -> (none)"));
        assertThat(changes, hasItem("machine record [shop/0]: 0|1000 -> 0|3000"));
        assertThat(changes, hasItem("machine record [shop.v2/1]: 1|2000 -> (none)"));
    }

    private static List<Path> tmpFiles(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".tmp")).toList();
        }
    }

    private static SourceReader stubReader(Function<String, SourceSnapshot> reader) {
        return new SourceReader() {
            @Override
            public SourceSnapshot read(String namespace) {
                return reader.apply(namespace);
            }

            @Override
            public long seal(String namespace, String name, long increment) {
                throw new UnsupportedOperationException();
            }

            @Override
            public long now() {
                return 0L;
            }

            @Override
            public void close() {
            }
        };
    }
}
