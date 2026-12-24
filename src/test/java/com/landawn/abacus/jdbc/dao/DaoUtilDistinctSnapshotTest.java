/*
 * Copyright (C) 2026 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.
 */
package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

class DaoUtilDistinctSnapshotTest extends TestBase {

    @Test
    void keepsEncounterOrderAndNullElementsOfALargeSelection() {
        final List<String> names = new ArrayList<>(Arrays.asList("j", "i", "h", null, "g", "f", "e", "d", "c", "b", "a", "j", null));
        final Collection<String> snapshot = DaoUtil.distinctSnapshot(names);
        names.clear();

        assertEquals(Arrays.asList("j", "i", "h", null, "g", "f", "e", "d", "c", "b", "a"), new ArrayList<>(snapshot));
        assertTrue(snapshot.contains(null));
        assertTrue(snapshot.contains("a"));
        assertFalse(snapshot.contains("z"));
        assertSame(snapshot, DaoUtil.distinctSnapshot(snapshot));
    }

    @Test
    void snapshotCannotBeModified() {
        for (final Collection<String> source : List.<Collection<String>> of(List.of("a", "b"), List.of("a"), Set.of("a", "b", "c"))) {
            final Collection<String> snapshot = DaoUtil.distinctSnapshot(source);
            final Iterator<String> it = snapshot.iterator();
            it.next();

            assertThrows(UnsupportedOperationException.class, it::remove);
            assertThrows(UnsupportedOperationException.class, () -> snapshot.add("x"));
            assertThrows(UnsupportedOperationException.class, snapshot::clear);
            assertEquals(source.size(), snapshot.size());
        }
    }
}
