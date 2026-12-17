package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.IntFunctions;

/**
 * Handle ownership of the filtered map mappers ({@code BiRowMapper.toMap(BiPredicate, IntFunction)} and the
 * {@code toMap(RowExtractor, ...)} mappers with a built-in extractor) inside eager collectors, where a handle rejected
 * by one row can be held by another, and of a pre-populated map when freeing a rejected handle fails.
 */
class JdbcBiRowMapperFilteredMapCollectorHandleTest extends TestBase {

    public static class Item {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Test
    void theMappersStayCallerDataOutsideTheCollector() {
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> true, IntFunctions.ofMap());
        assertSame(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forMapper(mapper));
        assertSame(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(Jdbc.BiResultExtractor.toList(mapper), false));
    }

    @Test
    void aHandleRejectedByALaterRowStaysValidForTheRowThatHoldsIt() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        final java.sql.Array unshared = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, false);
        // Row 1 keeps the shared handle under "a"; row 2 rejects it under "b" and rejects an unshared array.
        when(rs.getObject(1)).thenReturn(shared, 2);
        when(rs.getObject(2)).thenReturn(1, shared);
        when(rs.getObject(3)).thenReturn(1, unshared);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofMap());
        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b", "c"));

        assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
        // Before the fix row 2 freed the handle that row 1 had already delivered.
        verify(shared, never()).free();
        verify(unshared).free();
    }

    @Test
    void aHandleRejectedByAnEarlierRowStaysValidForALaterRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(1, shared);
        when(rs.getObject(2)).thenReturn(shared, 2);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofMap());
        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b"));

        assertEquals(List.of(Map.of("a", 1), Map.of("a", shared)), rows);
        verify(shared, never()).free();
    }

    @Test
    void aBuiltInExtractorMapKeepsAHandleThatAnotherRowHolds() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(shared, 2);
        when(rs.getObject(2)).thenReturn(1, shared);
        final List<String> labels = List.of("a", "b");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels),
                (key, value) -> "a".equals(key), IntFunctions.ofMap());
        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, labels);

        assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
        verify(shared, never()).free();
    }

    @Test
    void aReentrantExtractionKeepsItsOwnCollectorScope() throws SQLException {
        final ResultSet outer = mock(ResultSet.class);
        final ResultSet inner = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        final SQLXML discarded = mock(SQLXML.class);
        final List<String> labels = List.of("a", "b");
        when(outer.getObject(1)).thenReturn(3);
        when(inner.next()).thenReturn(true, true, false);
        when(inner.getObject(1)).thenReturn(shared, 2);
        when(inner.getObject(2)).thenReturn(discarded, shared);
        final AtomicReference<Jdbc.BiResultExtractor<List<Map<String, Object>>>> nested = new AtomicReference<>();
        final AtomicReference<List<Map<String, Object>>> result = new AtomicReference<>();
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels), (key, value) -> {
            final var collector = nested.getAndSet(null);
            if (collector != null) {
                try {
                    result.set(collector.apply(inner, labels));
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            }
            return "a".equals(key);
        }, IntFunctions.ofMap());
        nested.set(Jdbc.BiResultExtractor.toList(mapper));

        assertEquals(Map.of("a", 3), mapper.apply(outer, labels));
        assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), result.get());
        verify(shared, never()).free();
        verify(discarded).free();
    }

    @Test
    void aBuiltInExtractorMapCollisionKeepsAHandleThatAnotherRowHolds() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        final java.sql.Array lost = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, false);
        // The converted keys collide: the second column replaces the first.
        when(rs.getObject(1)).thenReturn(lost, shared);
        when(rs.getObject(2)).thenReturn(shared, 2);
        final List<String> labels = List.of("a1", "a2");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels),
                label -> label.substring(0, 1), IntFunctions.ofMap());
        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, labels);

        assertEquals(List.of(Map.of("a", shared), Map.of("a", 2)), rows);
        verify(shared, never()).free();
        verify(lost).free();
    }

    @Test
    void aLaterRowFailureReleasesTheHandlesOfCompletedRows() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array completed = mock(java.sql.Array.class);
        final SQLXML partial = mock(SQLXML.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getObject(1)).thenReturn(completed, partial);
        when(rs.getObject(2)).thenReturn(1).thenThrow(failure);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> true, IntFunctions.ofLinkedHashMap());
        final Jdbc.BiResultExtractor<List<Map<String, Object>>> extractor = Jdbc.BiResultExtractor.toList(mapper);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
        // Before the fix nothing could reach the completed row's array any more, yet it was never freed.
        verify(completed).free();
        verify(partial).free();
    }

    @Test
    void aLaterRowFailureKeepsThePrePopulatedMapsWithTheSupplier() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array overwritten = mock(java.sql.Array.class);
        final SQLXML fresh = mock(SQLXML.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("third row");
        final AtomicInteger calls = new AtomicInteger();
        // Row 1 gets a map that already holds caller values, row 2 an empty map, and row 3 fails.
        final IntFunction<Map<String, Object>> supplier = size -> {
            final Map<String, Object> map = new LinkedHashMap<>();
            if (calls.incrementAndGet() == 1) {
                map.put("kept", borrowed);
                map.put("a", overwritten);
            }
            return map;
        };
        when(rs.next()).thenReturn(true, true, true);
        // Row 2 rejects the overwritten and borrowed handles: they still belong to the supplier.
        when(rs.getObject(1)).thenReturn(fresh, owned).thenThrow(failure);
        when(rs.getObject(2)).thenReturn(1, overwritten);
        when(rs.getObject(3)).thenReturn(1, borrowed);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> "a".equals(key), supplier);
        final Jdbc.BiResultExtractor<List<Map<String, Object>>> extractor = Jdbc.BiResultExtractor.toList(mapper);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "r", "s"))));
        verify(borrowed, never()).free();
        verify(overwritten, never()).free();
        verify(fresh, never()).free();
        verify(owned).free();
    }

    @Test
    void aFailedFreeOfARejectedHandleKeepsThePrePopulatedMapValues() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array fresh = mock(java.sql.Array.class);
        final SQLXML broken = mock(SQLXML.class);
        final SQLException freeFailure = new SQLException("free");
        doThrow(freeFailure).when(broken).free();
        // "r" rejects the borrowed value and "s" the fresh one, both still in the map; "x" rejects a handle that cannot be freed.
        when(rs.getObject(1)).thenReturn(fresh);
        when(rs.getObject(2)).thenReturn(borrowed);
        when(rs.getObject(3)).thenReturn(fresh);
        when(rs.getObject(4)).thenReturn(broken);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> "a".equals(key), size -> {
            final Map<String, Object> map = new LinkedHashMap<>();
            map.put("kept", borrowed);
            return map;
        });

        assertSame(freeFailure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "r", "s", "x"))));
        // Before the fix the failed free made the cleanup free every rejected handle, also those the supplier's map holds.
        verify(borrowed, never()).free();
        verify(fresh, never()).free();
        verify(broken).free();
    }
}
