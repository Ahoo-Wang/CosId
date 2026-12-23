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

package me.ahoo.cosid.codec;

import me.ahoo.cosid.time.IdParts;
import me.ahoo.cosid.time.Layout;

import java.time.ZoneId;

/**
 * Encodes the parts of a time-based id as text; the only output of ids wider than 63 bits, such as
 * {@link Layout#COSID_80} (D4). Replaces the 4.x {@code Radix62CosIdGenerator}, {@code Radix36CosIdGenerator},
 * {@code FriendlyCosIdGenerator} and their state parsers.
 */
public interface PartsCodec {
    /**
     * Encodes the parts of an id. An implementation is thread-safe: the generators of a runtime call it concurrently.
     *
     * @param parts the parts
     * @return the text, never null
     * @throws IllegalArgumentException if the codec cannot encode the parts, such as parts wider than its layout
     */
    String encode(IdParts parts);

    /**
     * Decodes text produced by {@link #encode(IdParts)}.
     *
     * @param text the text
     * @return the parts
     * @throws IllegalArgumentException if the text is not encoded parts
     */
    IdParts decode(String text);

    /**
     * Each part in {@code radix} at the fixed width its bits need, so the text sorts like the id.
     *
     * @param layout the layout of the parts
     * @param radix  the base, from 2 to 62
     * @return the codec
     */
    static PartsCodec radix(Layout layout, int radix) {
        return new RadixParts(layout, radix);
    }

    /**
     * The time part as {@code yyyyMMddHHmmssSSS} in {@code zone}, then the node and the sequence.
     *
     * <p>As with {@link Friendly}, in a zone that sets its clocks back the parts of two different ids can have the same
     * text in the repeated hour, and the text decodes to the earlier instant. Where the text is the id, as for
     * {@link Layout#COSID_80}, that is the same id twice: use a fixed offset, for ids already issued in a zone the largest
     * offset of that zone.
     *
     * @param layout the layout of the parts
     * @param zone   the time zone of the time part; a fixed offset when the text must be unique
     * @return the codec
     */
    static PartsCodec friendly(Layout layout, ZoneId zone) {
        return friendly(layout, zone, true);
    }

    /**
     * The time part as {@code yyyyMMddHHmmssSSS} in {@code zone}, then the node and the sequence, padded or not. Two
     * different ids can have the same text in a zone that sets its clocks back, as {@link #friendly(Layout, ZoneId)} says.
     *
     * @param layout   the layout of the parts
     * @param zone     the time zone of the time part; a fixed offset when the text must be unique
     * @param padStart pad the node and the sequence to the width their bits need
     * @return the codec
     */
    static PartsCodec friendly(Layout layout, ZoneId zone, boolean padStart) {
        return new FriendlyParts(layout, zone, padStart);
    }
}
