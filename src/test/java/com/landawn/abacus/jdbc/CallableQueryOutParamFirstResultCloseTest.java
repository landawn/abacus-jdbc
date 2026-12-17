package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.type.Type;

/**
 * The single-result OUT-parameter reads of {@link CallableQuery} report a failure to close the consumed first result set,
 * like {@code listAndGetOutParameters} and the inherited single-result reads ({@code query(ResultExtractor)}); the
 * {@code queryAndGetOutParameters} overloads used to log it and return the extracted value as if the call succeeded.
 */
class CallableQueryOutParamFirstResultCloseTest extends TestBase {

    private static CallableStatement bufferedStatement(final ResultSet rs) throws SQLException {
        final CallableStatement cstmt = mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        return cstmt;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void firstColumnOwnershipSurvivesAFailedOutRead(final boolean all) throws SQLException {
        for (final boolean owned : new boolean[] { true, false }) {
            final ResultSet rs = mock(ResultSet.class);
            final Blob handle = mock(Blob.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getBlob(1)).thenReturn(handle);
            final CallableStatement stmt = bufferedStatement(rs);
            final SQLException failure = new SQLException("out");
            when(stmt.getObject(1)).thenThrow(failure);
            final Jdbc.RowMapper<Blob> mapper = owned ? Jdbc.Columns.ColumnOne.get(Blob.class) : Jdbc.Columns.ColumnOne.get(Type.of(Blob.class));
            try (CallableQuery query = new CallableQuery(stmt).registerOutParameter(1, java.sql.Types.JAVA_OBJECT)) {
                assertSame(failure, assertThrows(SQLException.class, () -> {
                    if (all) {
                        query.listAllResultSetsAndGetOutParameters(mapper);
                    } else {
                        query.listAndGetOutParameters(mapper);
                    }
                }));
                verify(handle, owned ? org.mockito.Mockito.times(1) : never()).free();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "queryExtractor", "queryBiExtractor", "queryDataset", "listRowMapper" })
    void closeFailureOfTheFirstResultSetPropagates(final String operation) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);
        final CallableQuery query = new CallableQuery(cstmt);

        final SQLException thrown = assertThrows(SQLException.class, () -> {
            switch (operation) {
                case "queryExtractor" -> query.queryAndGetOutParameters(r -> "extracted");
                case "queryBiExtractor" -> query.queryAndGetOutParameters((r, labels) -> "extracted");
                case "queryDataset" -> query.queryAndGetOutParameters();
                default -> query.listAndGetOutParameters(r -> "row");
            }
        });

        assertSame(closeFailure, thrown);
        verify(rs).close();
        verify(cstmt).close();
        assertTrue(query.isClosed);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reusableQueryStillDrainsAfterTheCloseFailure(final boolean dataset) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);

        try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false)) {
            final Jdbc.ResultExtractor<?> extractor = dataset ? Jdbc.ResultExtractor.TO_DATASET : r -> "extracted";
            final SQLException thrown = assertThrows(SQLException.class, () -> query.queryAndGetOutParameters(extractor));

            assertSame(closeFailure, thrown);
            // The statement stays open for reuse, so its remaining results are discarded.
            verify(cstmt).getMoreResults();
            verify(cstmt, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void ownedResultIsReleasedWhenTheCloseFails(final boolean reusable) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Blob blob = mock(Blob.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("DATA");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(blob);
        when(rs.getBlob(1)).thenReturn(blob);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);

        try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable)) {
            final SQLException thrown = assertThrows(SQLException.class,
                    () -> query.queryAndGetOutParameters(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB)));

            assertSame(closeFailure, thrown);
            // The list never reaches the caller, so the query frees the handle it read.
            verify(blob).free();
        }
    }
}
