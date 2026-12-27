package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.IntFunctions;

/**
 * Cross-component handle-ownership contract test covering {@code BiRowMapper.toMap(Function, IntFunction)} inside
 * eager collectors and the handle-returning {@code ColumnOne} row mappers in {@code ResultExtractor.toList} and
 * {@code CallableQuery} OUT-parameter methods.
 */
class JdbcHandleOwnershipContractTest extends CallableQueryTestSupport {

    private static IntFunction<Map<String, Object>> emptyMaps(final String supplier) {
        return switch (supplier) {
            case "hash" -> IntFunctions.ofMap();
            case "linked" -> IntFunctions.ofLinkedHashMap();
            case "tree" -> size -> new TreeMap<>();
            default -> throw new AssertionError(supplier);
        };
    }

    // ---- BiRowMapper.toMap supplied-map handle ownership ----

    @Test
    void aSuppliedMapMapperIsNotMarkedAsOwnedOutsideTheCollector() {
        // Single-row reads, streams and query-level cleanup must keep treating these rows as caller data.
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key, IntFunctions.ofMap());
        assertSame(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forMapper(mapper));
        assertSame(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(Jdbc.BiResultExtractor.toList(mapper), false));
    }

    @ParameterizedTest
    @ValueSource(strings = { "hash", "linked", "tree" })
    void anEmptySuppliedMapCollisionPreservesHandlesUsedByEarlierAndLaterRows(final String supplier) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array earlier = mock(java.sql.Array.class);
        final SQLXML later = mock(SQLXML.class);
        final java.sql.Array lost = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, true, true, false);
        when(rs.getObject(1)).thenReturn(lost, earlier, later, lost);
        when(rs.getObject(2)).thenReturn(earlier, 2, 3, later);

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key.substring(0, 1), emptyMaps(supplier));
        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a1", "a2"));

        assertEquals(List.of(Map.of("a", earlier), Map.of("a", 2), Map.of("a", 3), Map.of("a", later)), rows);
        verify(lost).free();
        // Before the fix row 2 freed `earlier` although row 1 had already delivered it.
        verify(earlier, never()).free();
        verify(later, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aLaterRowFailureReleasesHandlesOfCompletedEmptySuppliedMaps(final boolean partialRow) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array completed = mock(java.sql.Array.class);
        final SQLXML partial = mock(SQLXML.class);
        final SQLException failure = new SQLException("later row");
        if (partialRow) {
            when(rs.next()).thenReturn(true, true);
            when(rs.getObject(1)).thenReturn(completed, partial);
            when(rs.getObject(2)).thenReturn(1).thenThrow(failure);
        } else {
            when(rs.next()).thenReturn(true).thenThrow(failure);
            when(rs.getObject(1)).thenReturn(completed);
            when(rs.getObject(2)).thenReturn(1);
        }

        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key, IntFunctions.ofLinkedHashMap());
        final Jdbc.BiResultExtractor<List<Map<String, Object>>> extractor = Jdbc.BiResultExtractor.toList(mapper);
        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));

        verify(completed).free();
        if (partialRow) {
            verify(partial).free();
        }
    }

    @Test
    void aCollectorNeverReleasesTheBorrowedOrFreshValuesOfAPrePopulatedMap() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array overwritten = mock(java.sql.Array.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        final SQLXML fresh = mock(SQLXML.class);
        final SQLException failure = new SQLException("third row");
        final AtomicInteger calls = new AtomicInteger();
        // Row 1 gets an empty map, row 2 a map that already holds caller values, and row 3 fails.
        final IntFunction<Map<String, Object>> supplier = size -> {
            final Map<String, Object> map = new LinkedHashMap<>();
            if (calls.incrementAndGet() == 2) {
                map.put("kept", borrowed);
                map.put("a", overwritten);
            }
            return map;
        };
        when(rs.next()).thenReturn(true, true, true);
        when(rs.getObject(1)).thenReturn(owned, fresh).thenThrow(failure);

        final Jdbc.BiResultExtractor<List<Map<String, Object>>> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.toMap(key -> key, supplier));
        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a"))));

        verify(owned).free();
        verify(borrowed, never()).free();
        verify(overwritten, never()).free();
        // The supplier manages every value of a pre-populated map, as a direct call does.
        verify(fresh, never()).free();
    }

    @Test
    void failedDiscardReleasesOnlyHandlesOfInitiallyEmptyMaps() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array discarded = mock(java.sql.Array.class);
        final SQLXML retained = mock(SQLXML.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final SQLXML fresh = mock(SQLXML.class);
        final SQLException failure = new SQLException("discarded");
        final SQLException secondary = new SQLException("retained");
        doThrow(failure).when(discarded).free();
        doThrow(secondary).when(retained).free();
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(discarded, 1);
        when(rs.getObject(2)).thenReturn(retained, fresh);

        final Map<String, Object> supplied = new LinkedHashMap<>();
        supplied.put("kept", borrowed);
        final AtomicInteger calls = new AtomicInteger();
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key,
                size -> calls.getAndIncrement() == 0 ? new HashMap<>() : supplied);

        assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "a"))));
        assertEquals(List.of(secondary), List.of(failure.getSuppressed()));
        verify(discarded).free();
        verify(retained).free();
        verify(borrowed, never()).free();
        verify(fresh, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedReadPreservesSharedHandlesInEitherRowOrder(final boolean borrowedFirst) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final SQLXML overwritten = mock(SQLXML.class);
        final java.sql.Array fresh = mock(java.sql.Array.class);
        final SQLXML owned = mock(SQLXML.class);
        final SQLException failure = new SQLException("advance");
        final Map<String, Object> supplied = new LinkedHashMap<>();
        supplied.put("kept", kept);
        supplied.put("a", overwritten);
        final Map<String, Object> empty = new HashMap<>();
        final var maps = (borrowedFirst ? List.of(supplied, empty) : List.of(empty, supplied)).iterator();
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key, size -> maps.next());

        // The empty map discards kept and retains overwritten and fresh. All three also belong to the supplier.
        when(rs.next()).thenReturn(true, true).thenThrow(failure);
        when(rs.getObject(1)).thenReturn(borrowedFirst ? 1 : kept, borrowedFirst ? kept : 1);
        when(rs.getObject(2)).thenReturn(borrowedFirst ? 2 : overwritten, borrowedFirst ? overwritten : 2);
        when(rs.getObject(3)).thenReturn(fresh);
        when(rs.getObject(4)).thenReturn(borrowedFirst ? 4 : owned, borrowedFirst ? owned : 4);

        assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "a", "b", "c"))));
        verify(owned).free();
        verify(kept, never()).free();
        verify(overwritten, never()).free();
        verify(fresh, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aDiscardedHandleCanBelongToALaterSuppliedMapEvenIfThatRowFails(final boolean failRead) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array shared = mock(java.sql.Array.class);
        final SQLXML owned = mock(SQLXML.class);
        final SQLException failure = new SQLException("second column");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(shared, 1);
        if (failRead) {
            when(rs.getObject(2)).thenReturn(owned).thenThrow(failure);
        } else {
            when(rs.getObject(2)).thenReturn(owned, 2);
        }

        final Map<String, Object> supplied = new HashMap<>();
        supplied.put("kept", shared);
        final AtomicInteger calls = new AtomicInteger();
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap(key -> key,
                size -> calls.getAndIncrement() == 0 ? new HashMap<>() : supplied);
        final Jdbc.BiResultExtractor<List<Map<String, Object>>> extractor = Jdbc.BiResultExtractor.toList(mapper);
        if (failRead) {
            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "a"))));
            verify(owned).free();
        } else {
            final List<Map<String, Object>> rows = extractor.apply(rs, List.of("a", "a"));
            assertSame(owned, rows.getFirst().get("a"));
            assertSame(shared, rows.getLast().get("kept"));
            verify(owned, never()).free();
        }
        verify(shared, never()).free();
    }

    @Test
    void aSuccessfulCollectionWithAPrePopulatedMapFreesNoBorrowedValue() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array read = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(read);
        final IntFunction<Map<String, Object>> supplier = size -> {
            final Map<String, Object> map = new HashMap<>();
            map.put("a", borrowed);
            return map;
        };

        final List<Map<String, Object>> rows = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.toMap(key -> key, supplier)).apply(rs, List.of("a"));

        assertEquals(List.of(Map.of("a", read)), rows);
        verify(borrowed, never()).free();
        verify(read, never()).free();
    }

    // ---- ColumnOne row mapper handle ownership in ResultExtractor.toList ----

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void builtInColumnMapperListReleasesEarlierHandlesOnALaterFailure(final boolean filtered) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getObject(1)).thenReturn(first).thenThrow(failure);
        final Jdbc.ResultExtractor<List<Object>> extractor = filtered ? Jdbc.ResultExtractor.toList(cursor -> true, Jdbc.Columns.ColumnOne.GET_OBJECT)
                : Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_OBJECT);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(first).free();
        // Row callbacks need no labels.
        verify(rs, never()).getMetaData();
    }

    @Test
    void listAdaptersPreserveOwnershipAndCellDepthAcrossCompilers() {
        // Both adapters must retain the list reader and its ownership markers. Losing the latter
        // leaves an undelivered list without cleanup, even though extraction itself still succeeds.
        assertListShape(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_OBJECT), Jdbc.ResultShape.CELLS);
        assertListShape(Jdbc.ResultExtractor.toList(Blob.class), Jdbc.ResultShape.CELLS);
        assertListShape(Jdbc.ResultExtractor.toList(Object[].class), Jdbc.ResultShape.ROWS);
        assertListShape(Jdbc.ResultExtractor.toList(rs -> rs.getBlob(1)), Jdbc.ResultShape.OTHER);
    }

    private static void assertListShape(final Jdbc.ResultExtractor<?> extractor, final Jdbc.ResultShape expected) {
        assertSame(expected, Jdbc.ResultShape.forExtractor(extractor, false));
        final Jdbc.BiResultExtractor<?> labelled = extractor.toBiResultExtractor();
        assertSame(expected, Jdbc.ResultShape.forExtractor(labelled, false));
        assertTrue(labelled instanceof Jdbc.BiListReader<?>);
        final Jdbc.ListReader<?> roundTrip = Jdbc.asListReader((Jdbc.BiListReader<?>) labelled, true);
        assertSame(expected, Jdbc.ResultShape.forExtractor(roundTrip, false));
    }

    @Test
    void userRowMapperListKeepsItsHandlesOnALaterFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getObject(1)).thenReturn(first).thenThrow(failure);
        final Jdbc.RowMapper<Object> user = cursor -> cursor.getObject(1);

        assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toList(user).apply(rs)));
        assertSame(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(Jdbc.ResultExtractor.toList(user), false));
        verify(first, never()).free();
    }

    @Test
    void builtInColumnMapperListDeliversEveryRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getString(2)).thenReturn("keep", "skip", "keep");
        when(rs.getObject(1)).thenReturn("a", "c");

        assertEquals(List.of("a", "c"), Jdbc.ResultExtractor.toList(cursor -> "keep".equals(cursor.getString(2)), Jdbc.Columns.ColumnOne.GET_OBJECT).apply(rs));
        assertTrue(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_OBJECT).apply(mock(ResultSet.class)).isEmpty());
    }

    // ---- ColumnOne row mapper handle ownership in CallableQuery OUT-parameter methods ----

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void failedOutGetterReleasesAnArrayReadByColumnOneGetObject(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getObject(1)).thenReturn(array);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invoke(mode, Jdbc.Columns.ColumnOne.GET_OBJECT)));
        verify(array).free();
        verify(rows).close();
    }

    @Test
    void failedOutGetterReleasesABlobReadByColumnOneGetBlob() throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getBlob(1)).thenReturn(blob);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAndGetOutParameters(Jdbc.Columns.ColumnOne.GET_BLOB)));
        verify(blob).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "all" })
    void failedOutGetterLeavesAUserRowMapperHandleToTheCaller(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getObject(1)).thenReturn(array);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invoke(mode, cursor -> cursor.getObject(1))));
        verify(array, never()).free();
        verify(rows).close();
    }

    private void invoke(final String mode, final Jdbc.RowMapper<Object> mapper) throws SQLException {
        switch (mode) {
            case "list" -> callableQuery.listAndGetOutParameters(mapper);
            case "listFiltered" -> callableQuery.listAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            case "all" -> callableQuery.listAllResultSetsAndGetOutParameters(mapper);
            case "allFiltered" -> callableQuery.listAllResultSetsAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            default -> throw new AssertionError(mode);
        }
    }

    private void stubResults(final ResultSet first) throws SQLException {
        // Use a driver that advances with getMoreResults() even if a mock cursor reports isClosed() == false.
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(callableStatement.getConnection().getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.supportsMultipleOpenResults()).thenReturn(false);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(first);
        when(callableStatement.getMoreResults()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet singleColumnResult() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("item");
        when(rs.next()).thenReturn(true, false);
        return rs;
    }
}
