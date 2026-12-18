package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;

/**
 * Mixed scalar results from multi-result and tuple extraction carry borrowed handles in nested {@code MixedRows}.
 * Failure cleanup must find those identities through the outer result shape before it traverses and frees cells.
 */
class JdbcMixedResultCleanupTest extends TestBase {

    private static void stubMultiResultStatement(final PreparedStatement statement, final ResultSet first, final ResultSet second, final SQLException firstRead)
            throws SQLException {
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData databaseMetaData = mock(DatabaseMetaData.class);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.supportsMultipleOpenResults()).thenReturn(false);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(first, second);
        when(statement.getMoreResults()).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);
        final ResultSetMetaData firstMetadata = metadata();
        final ResultSetMetaData secondMetadata = metadata();
        when(first.getMetaData()).thenReturn(firstMetadata);
        when(first.next()).thenReturn(true, false);
        when(second.getMetaData()).thenReturn(secondMetadata);
        if (firstRead != null) {
            when(second.next()).thenThrow(firstRead);
        }
    }

    private static ResultSetMetaData metadata() throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("v");
        return metadata;
    }

    @Test
    void allResultSetsKeepABorrowedHandleInAMixedScalarResultWhenALaterResultFails() throws SQLException {
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second result");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        stubMultiResultStatement(statement, first, second, failure);

        final BiRowMapper<Object> mapper = BiRowMapper.builder().get("v", (rs, columnIndex) -> borrowed).to(Object.class);
        final PreparedQuery query = new PreparedQuery(statement);
        try {
            assertSame(failure, assertThrows(SQLException.class, () -> query.queryAllResultSets(BiResultExtractor.toList(mapper))));
        } finally {
            query.close();
        }
        verify(borrowed, never()).free();
    }

    @Test
    void tupleResultSetsKeepABorrowedHandleInAWrappedMixedScalarResult() throws SQLException {
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second extractor");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        stubMultiResultStatement(statement, first, second, null);
        when(second.next()).thenReturn(true);

        final BiRowMapper<Object> mapper = BiRowMapper.builder().get("v", (rs, columnIndex) -> borrowed).to(Object.class);
        final PreparedQuery query = new PreparedQuery(statement);
        try {
            assertSame(failure, assertThrows(SQLException.class, () -> query.query2ResultSets(BiResultExtractor.toList(mapper), (rs, labels) -> {
                throw failure;
            })));
        } finally {
            query.close();
        }
        verify(borrowed, never()).free();
    }
}
