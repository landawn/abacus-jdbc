package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * A driver whose {@code executeBatch()}/{@code executeLargeBatch()} returns {@code null} (or an empty array) instead of
 * per-statement counts: {@code executeBatchUpdate}/{@code executeLargeBatchUpdate} count that chunk as 0 updated rows.
 * 4.10.0 threw {@link NullPointerException} for {@code null}.
 */
class JdbcUtilNullBatchUpdateCountsTest extends JdbcUtilTestSupport {

    private static final String SQL = "UPDATE account SET status = ?";

    private static final List<Object[]> PARAMETERS = Arrays.asList(new Object[] { 1 }, new Object[] { 2 }, new Object[] { 3 });

    @Test
    void executeBatchUpdateCountsANullChunkAsZero() throws SQLException {
        when(mockPreparedStatement.executeBatch()).thenReturn(null);

        assertEquals(0, JdbcUtil.executeBatchUpdate(mockConnection, SQL, PARAMETERS));
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    void executeBatchUpdateSumsTheOtherChunks() throws SQLException {
        // batchSize 1: three chunks, the second reporting no counts.
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 2 }, null, new int[0]).thenReturn(new int[] { 4 });

        assertEquals(2, JdbcUtil.executeBatchUpdate(mockConnection, SQL, PARAMETERS, 1));
        verify(mockPreparedStatement, times(3)).executeBatch();

        when(mockPreparedStatement.executeBatch()).thenReturn(null, new int[] { 4 });
        assertEquals(4, JdbcUtil.executeBatchUpdate(mockDataSource, SQL, PARAMETERS, 2));
    }

    @Test
    void executeLargeBatchUpdateCountsANullChunkAsZero() throws SQLException {
        when(mockPreparedStatement.executeLargeBatch()).thenReturn(null);

        assertEquals(0L, JdbcUtil.executeLargeBatchUpdate(mockConnection, SQL, PARAMETERS));
        verify(mockPreparedStatement).executeLargeBatch();
    }

    @Test
    void executeLargeBatchUpdateSumsTheOtherChunks() throws SQLException {
        when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 2 }, null, new long[0]);

        assertEquals(2L, JdbcUtil.executeLargeBatchUpdate(mockConnection, SQL, PARAMETERS, 1));
        verify(mockPreparedStatement, times(3)).executeLargeBatch();

        when(mockPreparedStatement.executeLargeBatch()).thenReturn(null, new long[] { 4 });
        assertEquals(4L, JdbcUtil.executeLargeBatchUpdate(mockDataSource, SQL, PARAMETERS, 2));
    }
}
