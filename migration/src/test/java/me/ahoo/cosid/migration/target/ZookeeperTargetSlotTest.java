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

package me.ahoo.cosid.migration.target;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

/**
 * Pure unit tests for {@link ZookeeperTarget#parseRange(String, byte[])} and {@link ZookeeperTarget.Slot}.
 */
class ZookeeperTargetSlotTest {

    @Test
    void parseRangeHandlesNullEmptyUnsealedAndSealed() {
        assertThat(ZookeeperTarget.parseRange("app/order", null), is(Optional.empty()));
        assertThat(ZookeeperTarget.parseRange("app/order", new byte[0]), is(Optional.empty()));
        assertThat(ZookeeperTarget.parseRange("app/order", "42".getBytes(StandardCharsets.US_ASCII)),
            is(Optional.of(new RangeState("app/order", 42L, false))));
        assertThat(ZookeeperTarget.parseRange("app/order", "42:sealed".getBytes(StandardCharsets.US_ASCII)),
            is(Optional.of(new RangeState("app/order", 42L, true))));
    }

    @Test
    void slotParsesRaisesEmptyFreeAndHeldStates() {
        Map<String, String> parsed = ZookeeperTarget.Slot.fields("\n=bad\nno-equals\nnextFloor=500\n".getBytes(StandardCharsets.ISO_8859_1));
        assertThat(parsed, is(Map.of("nextFloor", "500")));

        ZookeeperTarget.Slot free = ZookeeperTarget.Slot.parse(ZookeeperTarget.Slot.free(500L));
        assertThat(free.held(), is(false));
        assertThat(free.nextFloor(0L), is(500L));
        assertThat(free.number("missing"), is(0L));

        ZookeeperTarget.Slot fromEmpty = ZookeeperTarget.Slot.parse(new ZookeeperTarget.Slot(Map.of()).raised(1000L, 900L));
        assertThat(fromEmpty.held(), is(false));
        assertThat(fromEmpty.nextFloor(0L), is(900L));

        ZookeeperTarget.Slot raisedFree = ZookeeperTarget.Slot.parse(free.raised(1000L, 800L));
        assertThat(raisedFree.held(), is(false));
        assertThat(raisedFree.nextFloor(0L), is(800L));
        ZookeeperTarget.Slot unchangedFree = ZookeeperTarget.Slot.parse(raisedFree.raised(1000L, 200L));
        assertThat(unchangedFree.nextFloor(0L), is(800L));

        byte[] heldBytes = "incarnation=abc\nttl=100\ntolerance=50\nexpiresMin=0\nceilingMin=0\nnextFloor=0\n".getBytes(StandardCharsets.ISO_8859_1);
        ZookeeperTarget.Slot held = ZookeeperTarget.Slot.parse(heldBytes);
        assertThat(held.held(), is(true));
        assertThat(held.expiresAt(1000L), is(1100L));
        assertThat(held.nextFloor(1000L), is(1150L));

        ZookeeperTarget.Slot raisedHeld = ZookeeperTarget.Slot.parse(held.raised(1000L, 2000L));
        assertThat(raisedHeld.held(), is(true));
        assertThat(raisedHeld.number("ttl"), is(0L));
        assertThat(raisedHeld.number("expiresMin"), is(1100L));
        assertThat(raisedHeld.number("ceilingMin"), is(2000L));
        assertThat(raisedHeld.expiresAt(1050L), is(1100L));
        assertThat(raisedHeld.nextFloor(1050L), is(2000L));
        assertThat(raisedHeld.expiresAt(9999L), is(9999L));
        assertThat(raisedHeld.nextFloor(9999L), is(10049L));
    }
}
