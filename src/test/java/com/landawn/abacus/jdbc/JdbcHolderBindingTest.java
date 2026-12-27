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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.u;

@Tag("2025")
class JdbcHolderBindingTest {

    @Test
    void aSingleMutableHolderIsReadAtBindingAndAgainAtDelivery() {
        final Holder<String> value = Holder.of("before");
        final Optional<Holder<String>> input = Optional.of(value);
        final Jdbc.UnwrappedParameter bound = Jdbc.unwrapBuiltInHolder(input, Type.of("java.util.Optional<Holder<String>>"));

        assertSame(value.value(), bound.value());
        assertSame(Type.of(String.class), bound.type());
        assertSame(value, Jdbc.unwrapHolders(input, false));
        value.setValue("after");
        assertSame(value.value(), Jdbc.unwrapHolders(input));
        value.setValue(null);
        assertNull(Jdbc.unwrapHolders(input));
    }

    @Test
    void distinctNestedHoldersCanResolveThroughImmutableWrappers() {
        final Holder<Object> root = Holder.of(Holder.of(Holder.of("text")));
        final Jdbc.UnwrappedParameter bound = Jdbc.unwrapBuiltInHolder(root, Type.of("Holder<Object>"));

        assertSame("text", bound.value());
        assertSame(Type.of(String.class), bound.type());
        assertSame(bound.value(), Jdbc.unwrapHolders(u.Nullable.of(Optional.of(root))));
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void cyclesAtAnyDepthFailBindingAndStopResultCleanup(final int cycleStart) {
        final Holder<Object> first = new Holder<>();
        final Holder<Object> second = new Holder<>();
        final Holder<Object> third = new Holder<>();
        first.setValue(second);
        second.setValue(third);
        third.setValue(cycleStart == 0 ? first : cycleStart == 1 ? second : third);

        assertThrows(IllegalArgumentException.class, () -> Jdbc.unwrapBuiltInHolder(first, Type.of("Holder<Object>")));
        assertNull(Jdbc.unwrapHolders(first));
        assertSame(first, Jdbc.unwrapHolders(Optional.of(first), false));
    }
}
