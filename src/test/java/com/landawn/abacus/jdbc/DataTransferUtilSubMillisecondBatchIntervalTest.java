package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.time.Duration;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Dataset;

/**
 * A positive batch interval below one millisecond must still pause: {@code Duration.toMillis()} truncates it to zero,
 * which silently meant no pause at all.
 */
class DataTransferUtilSubMillisecondBatchIntervalTest extends TestBase {

    private static long intervalOf(final Object builder) throws ReflectiveOperationException {
        final Field field = builder.getClass().getDeclaredField("batchIntervalInMillis");
        field.setAccessible(true);
        return field.getLong(builder);
    }

    @Test
    void everyBuilderRoundsASubMillisecondDelayUpToOneMillisecond() throws Exception {
        final Duration delay = Duration.ofNanos(500_000);

        assertEquals(1L, intervalOf(DataTransferUtil.importFrom(Dataset.rows(List.of("a"), new Object[][] { { 1 } })).batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.importFrom(List.of("x").iterator()).batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(DataSource.class), "SELECT 1").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(Connection.class), "SELECT 1").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofNanos(1))));
        assertEquals(1L, intervalOf(DataTransferUtil.copyTable(mock(DataSource.class), "src").batchInterval(delay)));
        assertEquals(1L, intervalOf(DataTransferUtil.copyTable(mock(Connection.class), "src").batchInterval(delay)));
    }

    @Test
    void zeroAndWholeMillisecondDelaysAreUnchanged() throws Exception {
        assertEquals(0L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ZERO)));
        assertEquals(3L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofMillis(3))));
        // Only a delay that would otherwise truncate to zero is rounded; longer ones keep truncating.
        assertEquals(1L, intervalOf(DataTransferUtil.copyFrom(mock(PreparedStatement.class)).batchInterval(Duration.ofNanos(1_999_999))));
    }

    @Test
    void subMillisecondDelayPausesBetweenBatches() throws Exception {
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);

        when(selectStmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getObject(1)).thenReturn(1, 2, 3);
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1 });

        final long start = System.nanoTime();
        final long copied = DataTransferUtil.copyFrom(selectStmt).batchSize(1).batchInterval(Duration.ofNanos(1)).to(insertStmt);
        final long elapsedNanos = System.nanoTime() - start;

        assertEquals(3L, copied);
        verify(insertStmt, times(3)).executeBatch();
        // Two pauses (before the second and third batch) of at least one millisecond each.
        assertTrue(elapsedNanos >= 2_000_000L, "expected two 1 ms pauses, elapsed=" + elapsedNanos + "ns");
    }
}
