package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * {@code CallableQuery.listAndGetOutParameters(BiRowMapper)} and {@code listAndGetOutParameters(BiRowFilter, BiRowMapper)}
 * read the column labels when the first row is read, as the {@code BiRowMapper} reads of {@code AbstractQuery} do: a first
 * result set without rows is not asked for its metadata.
 */
class CallableQueryLazyColumnLabelsTest extends CallableQueryTestSupport {

    private ResultSet firstResultSet(final boolean... nextResults) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        Boolean[] rest = new Boolean[nextResults.length - 1];
        for (int i = 1; i < nextResults.length; i++) {
            rest[i - 1] = nextResults[i];
        }
        when(rs.next()).thenReturn(nextResults[0], rest);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        // Real drivers return -1 once the results are drained (Mockito's default 0 would never end the drain).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        when(callableStatement.getInt(1)).thenReturn(42);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        return rs;
    }

    private Tuple2<List<String>, Jdbc.OutParamResult> list(final boolean withFilter, final List<List<String>> labelsSeen) throws SQLException {
        final Jdbc.BiRowMapper<String> mapper = (rs, labels) -> {
            labelsSeen.add(labels);
            return rs.getString(1);
        };

        return withFilter ? callableQuery.listAndGetOutParameters((rs, labels) -> {
            labelsSeen.add(labels);
            return true;
        }, mapper) : callableQuery.listAndGetOutParameters(mapper);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5 })
    void allResultsSkipMetadataOnlyForEmptyCursors(final int mode) throws SQLException {
        final ResultSet empty = firstResultSet(false);
        when(empty.getMetaData()).thenThrow(new SQLException("No metadata for an empty cursor"));
        final ResultSet populated = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(populated.next()).thenReturn(true, true, false);
        when(populated.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("name");
        when(populated.getString(1)).thenReturn("a", "b");
        when(callableStatement.getResultSet()).thenReturn(empty, populated);
        // Without driver metadata, iteration may use getMoreResults(KEEP_CURRENT_RESULT).
        final DatabaseMetaData driver = Mockito.mock(DatabaseMetaData.class);
        when(driver.supportsMultipleOpenResults()).thenReturn(false);
        when(callableStatement.getConnection().getMetaData()).thenReturn(driver);
        when(callableStatement.getMoreResults()).thenReturn(true, false);
        final Jdbc.BiRowMapper<String> mapper = (rs, labels) -> rs.getString(1);
        final Jdbc.BiRowFilter filter = (rs, labels) -> labels.equals(List.of("name"));

        final List<List<String>> rows = switch (mode) {
            case 0 -> callableQuery.listAllResultSets(String.class);
            case 1 -> callableQuery.listAllResultSets(mapper);
            case 2 -> callableQuery.listAllResultSets(filter, mapper);
            case 3 -> callableQuery.listAllResultSetsAndGetOutParameters(String.class)._1;
            case 4 -> callableQuery.listAllResultSetsAndGetOutParameters(mapper)._1;
            default -> callableQuery.listAllResultSetsAndGetOutParameters(filter, mapper)._1;
        };

        assertEquals(List.of(List.of(), List.of("a", "b")), rows);
        verify(empty, never()).getMetaData();
        verify(populated).getMetaData();
        if (mode >= 3) {
            verify(callableStatement).getInt(1);
        }
    }

    @Test
    void listLimitCountsAcceptedRowsAndStopsAtTheLimit() throws SQLException {
        final ResultSet rs = firstResultSet(true, true, true, false);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("name");
        when(rs.getString(1)).thenReturn("a", "b");

        assertEquals(List.of("b"), callableQuery.list((row, labels) -> "b".equals(row.getString(1)), (row, labels) -> row.getString(1), 1));
        verify(rs, times(2)).next();
        verify(rs).getMetaData();
    }

    // An empty first result set needs no labels: its metadata is not read, so a failing getMetaData() no longer fails a
    // call whose procedure has already run.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void emptyFirstResultSetIsNotAskedForItsMetadata(final boolean withFilter) throws SQLException {
        final ResultSet rs = firstResultSet(false);
        when(rs.getMetaData()).thenThrow(new SQLException("metadata is not available"));
        final List<List<String>> labelsSeen = new ArrayList<>();

        final Tuple2<List<String>, Jdbc.OutParamResult> result = list(withFilter, labelsSeen);

        assertEquals(List.of(), result._1);
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
        assertTrue(labelsSeen.isEmpty());
        verify(rs, never()).getMetaData();
        assertTrue(callableQuery.isClosed);
    }

    // With rows, the labels are read once, with the first row, and the same list is passed for every row.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void labelsAreReadOnceWithTheFirstRow(final boolean withFilter) throws SQLException {
        final ResultSet rs = firstResultSet(true, true, true, false);
        final ResultSetMetaData metaData = Mockito.mock(ResultSetMetaData.class);
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("name");
        when(rs.getMetaData()).thenReturn(metaData);
        when(rs.getString(1)).thenReturn("a", "b", "c");
        final List<List<String>> labelsSeen = new ArrayList<>();

        final Tuple2<List<String>, Jdbc.OutParamResult> result = list(withFilter, labelsSeen);

        assertEquals(List.of("a", "b", "c"), result._1);
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
        assertEquals(withFilter ? 6 : 3, labelsSeen.size());
        for (final List<String> labels : labelsSeen) {
            assertEquals(List.of("name"), labels);
            assertSame(labelsSeen.get(0), labels);
        }
        verify(rs, times(1)).getMetaData();
    }

    // A failure to read the labels of a result set with rows still fails the call (no row is mapped without labels), and
    // closes the query.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failingLabelReadOfANonEmptyResultSetFailsTheCall(final boolean withFilter) throws SQLException {
        final ResultSet rs = firstResultSet(true, false);
        final SQLException metadataFailure = new SQLException("metadata is not available");
        when(rs.getMetaData()).thenThrow(metadataFailure);
        final List<List<String>> labelsSeen = new ArrayList<>();

        assertSame(metadataFailure, assertThrows(SQLException.class, () -> list(withFilter, labelsSeen)));

        assertTrue(labelsSeen.isEmpty());
        assertTrue(callableQuery.isClosed);
        verify(callableStatement).close();
    }

    // A reusable query stays open after an empty result and can be executed again.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reusableQueryStaysOpenAfterAnEmptyResult(final boolean withFilter) throws SQLException {
        final ResultSet rs = firstResultSet(false);
        callableQuery.closeAfterExecution(false);

        assertEquals(List.of(), list(withFilter, new ArrayList<>())._1);
        assertEquals(List.of(), list(withFilter, new ArrayList<>())._1);

        verify(rs, never()).getMetaData();
        assertFalse(callableQuery.isClosed);
        callableQuery.close();
    }
}
