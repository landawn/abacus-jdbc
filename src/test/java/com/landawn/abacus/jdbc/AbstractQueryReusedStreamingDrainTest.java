package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * The drain of a statement kept open ({@code closeAfterExecution(false)}) after a multi-result read. With MySQL
 * Connector/J streamed results, closing the result iterator already read every remaining result to its end, and the
 * statement is not advanced again: the drain issued one more {@code getMoreResults()} (and {@code getUpdateCount()})
 * after the statement had reported no more results. Results that are not streamed are still drained.
 */
class AbstractQueryReusedStreamingDrainTest extends AbstractQueryTestSupport {

    @Test
    void reusedStreamingStatement_isNotAdvancedAgainAfterTheStreamingDrain() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rs1 = mockResultSet();
        final ResultSet rs2 = mockResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2);
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        query.closeAfterExecution(false);

        final Tuple2<String, String> results = query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        assertEquals("first", results._1);
        assertEquals("second", results._2);
        // One advance to the second result, one by the streaming drain, which then reads -1: no further advance.
        verify(preparedStatement, times(2)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        // The streaming drain read the current (second) result to its end.
        verify(rs2, atLeastOnce()).next();
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    @Test
    void retriedStreamingCountFailure_keepsFinalCursorCloseFailureAfterUnwrapping() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rows = mockResultSet();
        final SQLException read = new SQLException("update count");
        final SQLException retry = new SQLException("update count retry");
        final AssertionError close = new AssertionError("last cursor");
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rows);
        when(preparedStatement.getMoreResults()).thenReturn(false);
        when(preparedStatement.getUpdateCount()).thenThrow(read, retry);
        doThrow(close).when(rows).close();

        try (var reusable = query.closeAfterExecution(false)) {
            assertSame(read, assertThrows(SQLException.class, () -> reusable.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second")));
            assertArrayEquals(new Throwable[] { retry }, read.getSuppressed());
            assertArrayEquals(new Throwable[] { close }, retry.getSuppressed());
            verify(preparedStatement, times(2)).getUpdateCount();
            verify(rows).close();
            assertFalse(reusable.isClosed);
        }
        verify(preparedStatement).close();
    }

    @Test
    void reusedNonStreamingStatement_isStillDrained() throws SQLException {
        // Without KEEP_CURRENT_RESULT, so that every advance is a plain getMoreResults().
        final Connection connection = Mockito.mock(Connection.class);
        final DatabaseMetaData databaseMetaData = Mockito.mock(DatabaseMetaData.class);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.supportsMultipleOpenResults()).thenReturn(false);
        final ResultSet rs1 = mockResultSet();
        final ResultSet rs2 = mockResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2);
        when(preparedStatement.getMoreResults()).thenReturn(true, false);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(false);

        final Tuple2<String, String> results = query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        assertEquals("first", results._1);
        assertEquals("second", results._2);
        // One advance to the second result, one by the drain of the reused statement.
        verify(preparedStatement, times(2)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }

    // A statement closed after execution is not drained, streamed or not.
    @Test
    void streamingStatementClosedAfterExecution_isNotDrained() throws SQLException {
        mockConnectorJStreaming();
        final ResultSet rs1 = mockResultSet();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1);
        when(preparedStatement.getMoreResults()).thenReturn(false);

        query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second");

        // The advance past the only result reads -1: the iterator has nothing left, and the closed statement is not drained.
        verify(preparedStatement, times(1)).getMoreResults();
        verify(preparedStatement, times(1)).getUpdateCount();
        verify(preparedStatement).close();
    }

    private void mockConnectorJStreaming() throws SQLException {
        final Connection connection = Mockito.mock(Connection.class);
        final DatabaseMetaData databaseMetaData = Mockito.mock(DatabaseMetaData.class);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.getDriverName()).thenReturn("MySQL Connector/J");
        when(preparedStatement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(preparedStatement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(preparedStatement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet mockResultSet() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("c");
        return rs;
    }
}
