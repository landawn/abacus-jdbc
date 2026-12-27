/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.util.Tuple;

import lombok.Data;

@Tag("2025")
class JoinOwnerCaptureTest {

    @Test
    void scalarCaptureValidatesOnceAndKeepsTheOriginalKeyForRepeatedOwners() {
        final JoinInfo join = new JoinInfo(Owner.class, "owners", "byCode", false);
        final Owner owner = new Owner();
        assertThrows(IllegalArgumentException.class, () -> join.captureOwner(owner));

        owner.setCode("old");
        final List<Object> captured = join.captureOwners(List.of(owner, owner));
        owner.setCode("new");

        assertSame(captured.getFirst(), captured.getLast());
        assertEquals("old", join.srcEntityKeyExtractor.apply(captured.getFirst()));
        assertEquals("new", join.srcEntityKeyExtractor.apply(owner));
    }

    @Test
    void oneArrayColumnIsOneKeyEvenWhenItContainsMultipleElements() {
        final JoinInfo join = new JoinInfo(Owner.class, "owners", "byToken", true);
        final Owner owner = new Owner();
        final Object missing = join.captureOwner(owner);
        final String[] token = { "a", "b" };
        owner.setToken(token);
        final Object captured = join.captureOwner(owner);
        owner.setToken(new String[] { "other" });

        assertNull(join.srcEntityKeyExtractor.apply(missing));
        assertSame(token, join.srcEntityKeyExtractor.apply(captured));
    }

    @Test
    void compositeCapturePreservesComponentOrder() {
        final JoinInfo join = new JoinInfo(Owner.class, "owners", "byRegion", false);
        final Owner owner = new Owner();
        owner.setCode("A");
        owner.setRegion("B");
        final Object captured = join.captureOwner(owner);
        owner.setRegion("C");

        assertEquals(Tuple.of("A", "B"), join.srcEntityKeyExtractor.apply(captured));
    }

    @Data
    public static class Owner {
        private String code;
        private String region;
        private String[] token;
        @JoinedBy("code")
        private List<Item> byCode;
        @JoinedBy("token")
        private List<Item> byToken;
        @JoinedBy({ "code", "region" })
        private List<Item> byRegion;
    }

    @Data
    public static class Item {
        private String code;
        private String region;
        private String[] token;
    }
}
