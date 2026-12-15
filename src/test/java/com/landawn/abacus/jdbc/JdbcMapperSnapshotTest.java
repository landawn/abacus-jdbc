package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;

@Tag("2025")
class JdbcMapperSnapshotTest {
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void mapKeysAndLayoutUseOneLabelSnapshot(final boolean builder) throws SQLException {
        final Jdbc.BiRowMapper<?> mapper = builder ? Jdbc.BiRowMapper.builder().to(Map.class) : Jdbc.BiRowMapper.to(Map.class);
        final CountingLabels labels = new CountingLabels("id", "name");
        final ResultSet first = mock(ResultSet.class);
        when(first.getObject(1)).thenReturn(1, 2);
        when(first.getObject(2)).thenReturn("one", "two");

        assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(first, labels));
        assertEquals(Map.of("id", 2, "name", "two"), mapper.apply(first, labels));
        assertEquals(labels.size(), labels.reads, "Copy each label once when the layout is first bound");

        final ResultSet second = mock(ResultSet.class);
        when(second.getObject(1)).thenReturn(3);
        when(second.getObject(2)).thenReturn("three");
        labels.names[0] = "number";
        assertEquals(Map.of("number", 3, "name", "three"), mapper.apply(second, labels));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void metadataFailureReleasesPreviousRowAndAllowsRetry(final boolean typed) throws SQLException {
        final Jdbc.RowMapper<DisposableObjArray> mapper = typed ? Jdbc.RowMapper.toDisposableObjArray(Payload.class) : Jdbc.RowMapper.toDisposableObjArray();
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException failure = new SQLException("cannot read the new result layout");
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("value");
        when(first.getMetaData()).thenReturn(metadata);
        when(second.getMetaData()).thenThrow(failure).thenReturn(metadata);
        final Object payload = new Object();
        when(first.getObject(1)).thenReturn(payload);
        when(second.getObject(1)).thenReturn("next");

        final DisposableObjArray view = mapper.apply(first);
        assertSame(payload, view.get(0));
        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(second)));
        // The mapper reuses this buffer. Inspect it directly to avoid GC-dependent assertions.
        assertNull(view.get(0));
        assertEquals("next", mapper.apply(second).get(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void toDisposableObjArray_unreadableLabels_clearBufferAndRecover(final boolean typed) throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(Payload.class)
                : Jdbc.BiRowMapper.toDisposableObjArray();
        final ResultSet rs = mock(ResultSet.class);
        final List<String> labels = List.of("value");
        final Object payload = new Object();
        when(rs.getObject(1)).thenReturn(payload, "next");
        final IllegalStateException failure = new IllegalStateException("cannot read the new layout");
        final List<String> unreadable = new AbstractList<>() {
            @Override
            public String get(final int index) {
                throw failure;
            }

            @Override
            public int size() {
                throw failure;
            }
        };

        final DisposableObjArray view = mapper.apply(rs, labels);
        assertSame(payload, view.get(0));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, unreadable)));
        assertNull(view.get(0));
        assertEquals("next", mapper.apply(rs, labels).get(0));
    }

    record Payload(Object value) {
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void nestedMappingDuringAColumnReadKeepsTheOuterLayout(final boolean typed) throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(Payload.class)
                : Jdbc.BiRowMapper.toDisposableObjArray();
        final ResultSet outer = mock(ResultSet.class);
        final ResultSet inner = mock(ResultSet.class);
        final List<String> labels = List.of("value", "other");
        when(inner.getObject(1)).thenReturn("inner");
        when(outer.getObject(1)).thenAnswer(call -> {
            assertEquals(List.of("inner"), mapper.apply(inner, List.of("value")).toList());
            return "first";
        }).thenReturn("next");
        when(outer.getObject(2)).thenReturn("second", "again");

        final DisposableObjArray view = mapper.apply(outer, labels);
        assertEquals(List.of("first", "second"), view.toList());
        assertSame(view, mapper.apply(outer, labels));
        assertEquals(List.of("next", "again"), view.toList());
    }

    private static final class CountingLabels extends AbstractList<String> {
        private final String[] names;
        private int reads;

        CountingLabels(final String... names) {
            this.names = names;
        }

        @Override
        public String get(final int index) {
            reads++;
            return names[index];
        }

        @Override
        public int size() {
            return names.length;
        }
    }
}
