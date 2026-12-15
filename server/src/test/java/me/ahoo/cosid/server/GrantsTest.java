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

package me.ahoo.cosid.server;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

/**
 * {@link Grants}: validation of client namespaces and key prefixes at startup.
 */
class GrantsTest {
    private static final String TOKEN = "client-token-0123456789";

    private static ServerProperties.Auth authWithClient(List<String> namespaces, List<String> keyPrefixes) {
        return new ServerProperties.Auth(false, List.of(),
            List.of(new ServerProperties.Client("orders", TOKEN, namespaces, keyPrefixes)), List.of());
    }

    @Test
    void rejectsNullBlankOrPlaceholderNamespaces() {
        for (List<String> invalid : List.of(Arrays.asList((String) null), List.of(""), List.of("   "), List.of("orders", ""))) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Grants.of(authWithClient(invalid, List.of())));
            assertThat(error.getMessage(), containsString("clients[0].namespaces"));
            assertThat(error.getMessage(), containsString("must not be blank"));
        }
        for (String placeholder : List.of("${UNSET}", "ns-${ENV}")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Grants.of(authWithClient(List.of(placeholder), List.of())));
            assertThat(error.getMessage(), containsString("clients[0].namespaces[0]"));
            assertThat(error.getMessage(), containsString("unresolved placeholder"));
        }
    }

    @Test
    void rejectsNullBlankOrPlaceholderKeyPrefixes() {
        for (List<String> invalid : List.of(Arrays.asList((String) null), List.of(""), List.of("   "), List.of("shared/orders-", ""))) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Grants.of(authWithClient(List.of(), invalid)));
            assertThat(error.getMessage(), containsString("clients[0].key-prefixes"));
            assertThat(error.getMessage(), containsString("must not be blank"));
        }
        for (String placeholder : List.of("${UNSET}", "shared/${PREFIX}")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Grants.of(authWithClient(List.of(), List.of(placeholder))));
            assertThat(error.getMessage(), containsString("clients[0].key-prefixes[0]"));
            assertThat(error.getMessage(), containsString("unresolved placeholder"));
        }
    }

    @Test
    void acceptsValidClientNamespacesAndKeyPrefixes() {
        Grants grants = Grants.of(authWithClient(List.of("orders"), List.of("shared/orders-")));
        Grant grant = grants.find(TOKEN).orElseThrow();
        assertEquals("orders", grant.name());
        assertTrue(grant.allowsNamespace("orders"));
        assertTrue(grant.allowsKey("shared/orders-1"));
    }
}
