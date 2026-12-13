package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("base-test")
class JdbcSequentialColumnLabelsTest {
    @Test
    void mapAndEntityIdReadersTraverseSequentialLabelsInOrder() throws SQLException {
        final CountingLabels labels = new CountingLabels();
        labels.addAll(List.of("id", "name", "id"));
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn("Alice");
        when(rs.getObject(3)).thenReturn(3);
        final Jdbc.RowExtractor extractor = (row, values) -> {
            for (int i = 0; i < values.length; i++) {
                values[i] = row.getObject(i + 1);
            }
        };
        final Map<String, Object> expected = Map.of("id", 3, "name", "Alice");
        assertEquals(expected, Jdbc.BiRowMapper.TO_MAP.apply(rs, labels));
        final Map<String, Object> ordered = Jdbc.BiRowMapper.TO_LINKED_HASH_MAP.apply(rs, labels);
        assertEquals(expected, ordered);
        assertEquals(List.of("id", "name"), List.copyOf(ordered.keySet()));
        assertEquals(3, Jdbc.BiRowMapper.TO_ENTITY_ID.apply(rs, labels).<Integer> get("id"));
        assertEquals(expected, Jdbc.BiRowMapper.toMap(extractor).apply(rs, labels));
        final Map<String, Object> idOnly = Map.of("id", 3);
        assertEquals(idOnly, Jdbc.BiRowMapper.toMap((key, value) -> key.equals("id"), HashMap::new).apply(rs, labels));
        assertEquals(idOnly, Jdbc.BiRowMapper.toMap(extractor, (key, value) -> key.equals("id"), HashMap::new).apply(rs, labels));
        final Function<String, String> converter = key -> "_" + key;
        final Map<String, Object> converted = Map.of("_id", 3, "_name", "Alice");
        assertEquals(converted, Jdbc.BiRowMapper.toMap(converter).apply(rs, labels));
        assertEquals(converted, Jdbc.BiRowMapper.toMap(extractor, converter, HashMap::new).apply(rs, labels));
        assertEquals(0, labels.indexedReads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void resolvesAndReusesLabelsWithoutIndexedLinkedListReads(final boolean multipleOverrides) throws SQLException {
        final CountingLabels labels = new CountingLabels();
        labels.addAll(Arrays.asList("NAME", null, "id", "name"));
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder((rs, i) -> "default").get("name", (rs, i) -> "name" + i);
        if (multipleOverrides) {
            builder.get("ID", (rs, i) -> "id" + i);
        }
        final Jdbc.BiRowMapper<Object[]> mapper = builder.to(Object[].class);
        final Object[] expected = { "name1", "default", multipleOverrides ? "id3" : "default", "name4" };
        assertArrayEquals(expected, mapper.apply(mock(ResultSet.class), labels));
        assertArrayEquals(expected, mapper.apply(mock(ResultSet.class), labels));
        assertEquals(0, labels.indexedReads, "Repeated indexed access makes resolving or comparing a linked list quadratic");
    }

    private static final class CountingLabels extends LinkedList<String> {
        private static final long serialVersionUID = 1L;
        private int indexedReads;

        @Override
        public String get(final int index) {
            indexedReads++;
            return super.get(index);
        }
    }
}
