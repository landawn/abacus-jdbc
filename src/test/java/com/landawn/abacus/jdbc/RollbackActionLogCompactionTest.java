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
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
class RollbackActionLogCompactionTest {
    @ParameterizedTest
    @ValueSource(strings = { "manual", "nested", "tagged" })
    void largePartialRollbackPreservesCallbacksAndResumesPurgingSmallBatches(final String mode) {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> order = new ArrayList<>();
        final Object boundary = new Object();
        log.add(() -> order.add("outer"));
        log.mark(boundary);
        log.add(boundary, () -> order.add("first"));
        for (int i = 0; i < 4 * RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            log.add(boundary, () -> {
            });
        }
        log.add(boundary, () -> {
            order.add("last");
            log.add(() -> order.add("reentrant"));
        });

        switch (mode) {
            case "manual" -> log.runNewestFirstSince(boundary, failure -> fail(failure));
            case "nested" -> log.completeNestedRollback(boundary, failure -> fail(failure));
            case "tagged" -> log.runNewestFirst(boundary, failure -> fail(failure));
            default -> throw new AssertionError(mode);
        }

        assertEquals(List.of("last", "first"), order);
        assertEquals(2, log.size());
        final int expectedMarks = "nested".equals(mode) ? 0 : 1;
        assertEquals(expectedMarks, log.markCount());

        // Discard marks explicitly to test the purge without depending on GC timing.
        for (int i = log.size() + log.markCount(); i < RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            log.mark(new Object()).discard();
        }
        log.add(() -> order.add("later"));
        assertEquals(expectedMarks, log.markCount());
        Reference.reachabilityFence(boundary);
        log.runNewestFirst(failure -> fail(failure));
        assertEquals(List.of("last", "first", "later", "reentrant", "outer"), order);
    }
}
