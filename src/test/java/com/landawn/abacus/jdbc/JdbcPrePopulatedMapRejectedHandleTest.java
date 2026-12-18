package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * A map supplied with entries keeps them, and every value put into it, with its supplier. A value the getter read
 * but the map rejected never reaches the map, so the mappers that fill a supplied map must free it, as
 * {@code BiRowMapper.toMap(BiPredicate, IntFunction)} and the collection mappers already do.
 */
class JdbcPrePopulatedMapRejectedHandleTest extends TestBase {

    private static final IllegalStateException REJECTED = new IllegalStateException("rejected key");

    // A pre-populated map that refuses the key "bad", like a map with a key constraint.
    private static Map<String, Object> prePopulated(final Object borrowed) {
        final Map<String, Object> map = new HashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public Object put(final String key, final Object value) {
                if ("bad".equals(key)) {
                    throw REJECTED;
                }
                return super.put(key, value);
            }
        };
        map.put("pre", borrowed);
        return map;
    }

    private static ResultSet resultSet(final String... labels) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metaData.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        return rs;
    }

    @ParameterizedTest
    @ValueSource(strings = { "biToMap", "biToMapCollector", "builderToMap", "builderToMapCollector" })
    void aValueTheSuppliedMapRejectsIsFreed(final String kind) throws SQLException {
        final ResultSet rs = resultSet("a", "bad");
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array put = mock(java.sql.Array.class);
        final java.sql.Array rejected = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(put);
        when(rs.getObject(2)).thenReturn(rejected);
        final Map<String, Object> map = prePopulated(borrowed);
        final List<String> labels = List.of("a", "bad");

        final Jdbc.BiRowMapper<Map<String, Object>> biMapper = Jdbc.BiRowMapper.toMap(Function.identity(), size -> map);
        final Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.RowMapper.builder().toMap(size -> map);
        final Exception thrown = assertThrows(IllegalStateException.class, () -> {
            switch (kind) {
                case "biToMap" -> biMapper.apply(rs, labels);
                case "biToMapCollector" -> Jdbc.BiResultExtractor.toList(biMapper).apply(rs, labels);
                case "builderToMap" -> mapper.apply(rs);
                case "builderToMapCollector" -> Jdbc.ResultExtractor.toList(mapper).apply(rs);
                default -> throw new AssertionError(kind);
            }
        });

        assertSame(REJECTED, thrown);
        verify(rejected).free();
        verify(put, never()).free();
        verify(borrowed, never()).free();
        assertEquals(Map.of("pre", borrowed, "a", put), Map.copyOf(map));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRejectedHandleTheSupplierAlreadyHoldsIsKept(final boolean collector) throws SQLException {
        final ResultSet rs = resultSet("a", "bad");
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("x");
        when(rs.getObject(2)).thenReturn(borrowed);
        final Map<String, Object> map = prePopulated(borrowed);
        final Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.RowMapper.builder().toMap(size -> map);

        assertSame(REJECTED, assertThrows(IllegalStateException.class, () -> {
            if (collector) {
                Jdbc.ResultExtractor.toList(mapper).apply(rs);
            } else {
                mapper.apply(rs);
            }
        }));
        verify(borrowed, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOverwrittenSupplierHandleIsKeptWhenALaterValueIsRejected(final boolean collector) throws SQLException {
        final ResultSet rs = resultSet("pre", "bad");
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array rejected = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("x");
        when(rs.getObject(2)).thenReturn(rejected);
        final Map<String, Object> map = prePopulated(borrowed);
        final Jdbc.RowMapper<Map<String, Object>> mapper = Jdbc.RowMapper.builder().toMap(size -> map);

        assertSame(REJECTED, assertThrows(IllegalStateException.class, () -> {
            if (collector) {
                Jdbc.ResultExtractor.toList(mapper).apply(rs);
            } else {
                mapper.apply(rs);
            }
        }));
        verify(rejected).free();
        verify(borrowed, never()).free();
    }
}
