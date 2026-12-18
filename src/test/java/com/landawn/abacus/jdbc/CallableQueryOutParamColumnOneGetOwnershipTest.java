package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * Handle ownership of {@code ColumnOne.get(Class)} row mappers in the {@code CallableQuery} OUT-parameter list methods: a
 * failure before delivery (here an OUT getter) frees the handles already read; a successful call hands them to the caller.
 */
class CallableQueryOutParamColumnOneGetOwnershipTest extends CallableQueryTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void failedOutGetterReleasesABlobReadByColumnOneGetBlobClass(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getBlob(1)).thenReturn(blob);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invoke(mode, Jdbc.Columns.ColumnOne.get(Blob.class))));
        verify(blob).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void failedOutGetterReleasesAClobReadByColumnOneGetClobClass(final String mode) throws SQLException {
        final Clob clob = mock(Clob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getClob(1)).thenReturn(clob);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invoke(mode, Jdbc.Columns.ColumnOne.get(Clob.class))));
        verify(clob).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void successfulCallDeliversTheBlobUnfreed(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getBlob(1)).thenReturn(blob);
        stubResults(rows);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(7);

        final Tuple2<?, Jdbc.OutParamResult> result = invoke(mode, Jdbc.Columns.ColumnOne.get(Blob.class));

        final Object rowsOrResultSets = result._1;
        final List<?> delivered = mode.startsWith("all") ? (List<?>) ((List<?>) rowsOrResultSets).get(0) : (List<?>) rowsOrResultSets;
        assertEquals(List.of(blob), delivered);
        assertEquals(Integer.valueOf(7), result._2.getOutParamValue(1));
        verify(blob, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOutParameterCannotFreeAnArrayBorrowedByARow(final boolean allResults) throws SQLException {
        final java.sql.Array external = mock(java.sql.Array.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getMetaData().getColumnCount()).thenReturn(2);
        when(rows.getBlob(2)).thenReturn(blob);
        stubResults(rows);
        callableQuery.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.ARRAY).registerOutParameter(3, Types.INTEGER);
        when(callableStatement.getArray(1)).thenReturn(external);
        when(callableStatement.getArray(2)).thenReturn(owned);
        final SQLException failure = new SQLException("last output");
        when(callableStatement.getInt(3)).thenThrow(failure);

        final Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().get(1, (rs, i) -> external).get(2, Jdbc.ColumnGetter.GET_BLOB).toArray();
        if (allResults) {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAllResultSetsAndGetOutParameters(mapper)));
        } else {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAndGetOutParameters(mapper)));
        }
        verify(external, never()).free();
        verify(owned).free();
        verify(blob).free();
    }

    private Tuple2<?, Jdbc.OutParamResult> invoke(final String mode, final Jdbc.RowMapper<Object> mapper) throws SQLException {
        return switch (mode) {
            case "list" -> callableQuery.listAndGetOutParameters(mapper);
            case "listFiltered" -> callableQuery.listAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            case "all" -> callableQuery.listAllResultSetsAndGetOutParameters(mapper);
            case "allFiltered" -> callableQuery.listAllResultSetsAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            default -> throw new AssertionError(mode);
        };
    }

    private void stubResults(final ResultSet first) throws SQLException {
        // A driver that advances with getMoreResults() even if a mock cursor reports isClosed() == false.
        final java.sql.DatabaseMetaData metadata = mock(java.sql.DatabaseMetaData.class);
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
