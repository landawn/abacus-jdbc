package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.IntFunctions;

/**
 * JDBC handle ownership of {@code BiRowMapper.toMap(BiPredicate, IntFunction)}: the mapper reads every value itself,
 * so it must free the handles that never reach the returned map.
 */
class JdbcBiRowMapperFilteredMapHandleTest extends TestBase {

    private static final BiPredicate<String, Object> ALL = (key, value) -> true;

    @Test
    void aHandleRejectedByTheEntryFilterIsFreed() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array payload = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(payload);
        when(rs.getObject(2)).thenReturn(7);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> !"payload".equals(key), IntFunctions.ofMap());

        assertEquals(Map.of("id", 7), mapper.apply(rs, List.of("payload", "id")));
        // Before the fix the rejected array was dropped without free(), on every row.
        verify(payload).free();
    }

    @Test
    void aRejectedHandleThatARetainedEntryHoldsIsKept() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLXML shared = mock(SQLXML.class);
        final java.sql.Array rejected = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(shared);
        when(rs.getObject(3)).thenReturn(rejected);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> "a".equals(key), IntFunctions.ofLinkedHashMap());

        // A sequential label list takes the iterator path.
        final Map<String, Object> row = mapper.apply(rs, new LinkedList<>(List.of("a", "b", "c")));

        assertEquals(Map.of("a", shared), row);
        verify(shared, never()).free();
        verify(rejected).free();
    }

    @Test
    void aFailedReadFreesTheHandlesAlreadyReadForTheRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final java.sql.Array rejected = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("third column");
        when(rs.getObject(1)).thenReturn(kept);
        when(rs.getObject(2)).thenReturn(rejected);
        when(rs.getObject(3)).thenThrow(failure);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> !"b".equals(key), IntFunctions.ofMap());

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c"))));
        verify(kept).free();
        verify(rejected).free();
    }

    @Test
    void aFailingFilterFreesThePendingValue() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array pending = mock(java.sql.Array.class);
        final IllegalStateException failure = new IllegalStateException("filter");
        when(rs.getObject(1)).thenReturn(pending);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> {
            throw failure;
        }, IntFunctions.ofMap());

        assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, List.of("a"))));
        verify(pending).free();
    }

    @Test
    void aHandleDisplacedByARepeatedLabelIsFreed() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array displaced = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(displaced);
        when(rs.getObject(2)).thenReturn(2);

        final Map<String, Object> row = Jdbc.BiRowMapper.toMap(ALL, IntFunctions.ofMap()).apply(rs, List.of("a", "a"));

        assertEquals(Map.of("a", 2), row);
        verify(displaced).free();
    }

    @Test
    void aPrePopulatedMapKeepsItsValuesWithTheSupplier() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array overwritten = mock(java.sql.Array.class);
        final java.sql.Array fresh = mock(java.sql.Array.class);
        final java.sql.Array rejected = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("fourth column");
        when(rs.getObject(1)).thenReturn(fresh);
        when(rs.getObject(2)).thenReturn(rejected);
        when(rs.getObject(3)).thenReturn(borrowed);
        when(rs.getObject(4)).thenThrow(failure);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((key, value) -> !"r".equals(key), size -> {
            final Map<String, Object> map = new LinkedHashMap<>();
            map.put("kept", borrowed);
            map.put("a", overwritten);
            return map;
        });

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "r", "r", "d"))));
        verify(borrowed, never()).free();
        verify(overwritten, never()).free();
        verify(fresh, never()).free();
        // The rejected value is reachable from nowhere else. The second "r" reads the borrowed array, which stays.
        verify(rejected).free();
    }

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
    void aBuiltInExtractorMapFreesARejectedHandle() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array payload = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(payload);
        when(rs.getObject(2)).thenReturn(7);
        final List<String> labels = List.of("payload", "id");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels),
                (key, value) -> !"payload".equals(key), IntFunctions.ofMap());

        assertEquals(Map.of("id", 7), mapper.apply(rs, labels));
        verify(payload).free();
    }

    @Test
    void aFailedBuiltInExtractionFreesTheHandlesItRead() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array read = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second column");
        when(rs.getObject(1)).thenReturn(read);
        when(rs.getObject(2)).thenThrow(failure);
        final List<String> labels = List.of("a", "b");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels));

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, labels)));
        verify(read).free();
    }

    @Test
    void aFailingFilterFreesEveryExtractedHandle() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLXML unvisited = mock(SQLXML.class);
        final IllegalStateException failure = new IllegalStateException("filter");
        when(rs.getObject(1)).thenReturn(first);
        when(rs.getObject(2)).thenReturn(unvisited);
        final List<String> labels = List.of("a", "b");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels), (key, value) -> {
            throw failure;
        }, IntFunctions.ofMap());

        assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, labels)));
        verify(first).free();
        verify(unvisited).free();
    }

    @Test
    void aBuiltInExtractorMapFreesAHandleDisplacedByCollidingKeys() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array displaced = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(displaced);
        when(rs.getObject(2)).thenReturn(2);
        final List<String> labels = List.of("a1", "a2");

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Item.class, labels),
                label -> label.substring(0, 1), IntFunctions.ofMap());

        assertEquals(Map.of("a", 2), mapper.apply(rs, labels));
        verify(displaced).free();
    }

    @Test
    void aCustomExtractorKeepsItsValues() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final Jdbc.RowExtractor extractor = (resultSet, row) -> {
            row[0] = borrowed;
            row[1] = 2;
        };

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(extractor, (key, value) -> !"a".equals(key), IntFunctions.ofMap());

        assertEquals(Map.of("b", 2), mapper.apply(rs, List.of("a", "b")));
        verify(borrowed, never()).free();
    }
}
