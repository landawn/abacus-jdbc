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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;

/** How the dataset import builder captures the {@code columnTypes} map. */
class DataTransferUtilColumnTypesSnapshotTest extends TestBase {

    private final Dataset dataset = Dataset.rows(List.of("id", "name"), new Object[][] { { 1, "a" } });

    @Test
    void emptyMapClearsEarlierOverridesAndLeavesColumnsUsable() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        // With the overrides still set, combining them with columns(...) is rejected.
        assertEquals(1,
                DataTransferUtil.importFrom(dataset)
                        .columnTypes(Map.<String, Type<?>> of("id", Type.of(Integer.class)))
                        .columnTypes(Map.<String, Type<?>> of())
                        .columns(List.of("name"))
                        .to(stmt));

        verify(stmt).setString(1, "a");
    }

    @Test
    void emptyAndFilteredImportsDoNotBindAnything() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Dataset empty = Dataset.rows(List.of("id", "name"), new Object[0][]);
        assertEquals(0, DataTransferUtil.importFrom(empty).to(stmt));
        assertEquals(0, DataTransferUtil.importFrom(dataset).filter(row -> false).to(stmt));
        verifyNoInteractions(stmt);
    }

    @Test
    void nullsBeforeTheFirstInferredTypeStillBindInOrder() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Dataset rows = Dataset.rows(List.of("id", "name"), new Object[][] { { null, null }, { 1, "a" } });
        assertEquals(2, DataTransferUtil.importFrom(rows).to(stmt));
        final var order = org.mockito.Mockito.inOrder(stmt);
        order.verify(stmt).setObject(1, null);
        order.verify(stmt).setObject(2, null);
        order.verify(stmt).setInt(1, 1);
        order.verify(stmt).setString(2, "a");
    }

    @Test
    void fullyAndPartlyTypedImportsBindAllColumns() throws SQLException {
        final Map<String, Type<?>> all = Map.of("id", Type.of(Integer.class), "name", Type.of(String.class));
        for (final Map<String, Type<?>> types : List.of(all, Map.<String, Type<?>> of("id", Type.of(Integer.class)))) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            assertEquals(1, DataTransferUtil.importFrom(dataset).columnTypes(types).to(stmt));
            verify(stmt).setInt(1, 1);
            verify(stmt).setString(2, "a");
        }
    }

    @Test
    void mapEmptiedWhileItIsCopiedIsRejected() {
        final Map<String, Type<?>> emptied = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, Type<?>>> entrySet() {
                return Set.of();
            }
        };

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(dataset).columnTypes(emptied));

        assertTrue(e.getMessage().contains("changed while it was copied"), e.getMessage());
    }
}
