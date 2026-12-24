package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/** {@code JdbcUtil.skip} on a cursor whose driver cannot report the current row. */
class JdbcUtilSkipUnreportedPositionTest extends TestBase {

    private static final String WARNING = "Failed to call ResultSet.getRow()/isAfterLast()";

    // Connector/J's streaming results reject getRow(). Iterating them is the normal way to skip, not a condition to report.
    @Test
    void forwardOnlyCursorIsIteratedWithoutAWarning() throws SQLException {
        final ResultSet streaming = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);

        assertEquals(0, countWarningsWhileSkippingThreeRows(streaming));
        verify(streaming, times(3)).next();
        verify(streaming, never()).absolute(anyInt());
    }

    @Test
    void scrollableCursorIsIteratedWithAWarning() throws SQLException {
        final ResultSet scrollable = cursorRejectingGetRow(ResultSet.TYPE_SCROLL_INSENSITIVE);

        assertEquals(1, countWarningsWhileSkippingThreeRows(scrollable));
        verify(scrollable, times(3)).next();
        verify(scrollable, never()).absolute(anyInt());
    }

    // getRow() is 0 before the first row, and pgjdbc and SQL Server then reject isAfterLast() on a forward-only cursor.
    @ParameterizedTest
    @CsvSource({ "0, 0", "2, 2", "3, 3", "4, 3" })
    void forwardOnlyCursorRejectingIsAfterLastIsSkippedUpToItsEnd(final int rows, final int skipped) throws SQLException {
        final AtomicInteger remaining = new AtomicInteger(rows);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(rs.isAfterLast()).thenThrow(new SQLException("Operation requires a scrollable ResultSet"));
        when(rs.next()).thenAnswer(invocation -> remaining.getAndDecrement() > 0);

        assertEquals(0, countWarningsWhileSkippingThreeRows(rs, skipped));
        // A short skip stops at the first next() that reports the end; a full one does not look ahead.
        verify(rs, times(Math.min(rows + 1, 3))).next();
        verify(rs, never()).absolute(anyInt());
    }

    @ParameterizedTest
    @ValueSource(classes = { SQLException.class, UnsupportedOperationException.class, AbstractMethodError.class })
    void cursorReportingNeitherPositionNorTypeIsTreatedAsForwardOnly(final Class<? extends Throwable> failure) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getRow()).thenThrow(failure);
        when(rs.getType()).thenThrow(failure);
        when(rs.next()).thenReturn(true);

        assertEquals(0, countWarningsWhileSkippingThreeRows(rs));
        verify(rs, times(3)).next();
        verify(rs, never()).absolute(anyInt());
    }

    // The type only decides how to skip and what to log, so nothing its accessor throws may prevent the iteration.
    @ParameterizedTest
    @ValueSource(classes = { IllegalStateException.class, NullPointerException.class, NoClassDefFoundError.class })
    void anUnexpectedFailureToReportTheTypeStillFallsBackToIteration(final Class<? extends Throwable> typeFailure) throws SQLException {
        for (final boolean positionReported : new boolean[] { false, true }) {
            final ResultSet rs = mock(ResultSet.class);
            if (!positionReported) {
                when(rs.getRow()).thenThrow(new SQLFeatureNotSupportedException("getRow"));
            }
            when(rs.getType()).thenThrow(typeFailure);
            when(rs.next()).thenReturn(true, true, true, false);

            assertEquals(3, JdbcUtil.skip(rs, 3L));
            verify(rs, times(3)).next();
            verify(rs, never()).absolute(anyInt());
        }
    }

    @Test
    void aVmErrorWhileReportingTheTypePropagates() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final OutOfMemoryError vmError = new OutOfMemoryError("getType");
        when(rs.getRow()).thenThrow(new SQLFeatureNotSupportedException("getRow"));
        when(rs.getType()).thenThrow(vmError);

        assertSame(vmError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.skip(rs, 3L)));
        verify(rs, never()).next();
    }

    @Test
    void failureToAdvanceIsThrownNotTheUnreportedPosition() throws SQLException {
        final ResultSet rs = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);
        final SQLException failure = new SQLException("connection lost");
        when(rs.next()).thenReturn(true).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.skip(rs, 3L)));
        verify(rs, times(2)).next();
    }

    // Neither count needs the position, so the driver is not asked for it.
    @Test
    void trivialCountsDoNotReadThePosition() throws SQLException {
        final ResultSet rs = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);

        assertEquals(0, JdbcUtil.skip(rs, 0L));
        assertEquals(0, JdbcUtil.skip(rs, Long.MIN_VALUE));
        verify(rs, never()).next();
        assertEquals(1, JdbcUtil.skip(rs, 1L));

        verify(rs, times(1)).next();
        verify(rs, never()).getRow();
        verify(rs, never()).getType();
    }

    private static ResultSet cursorRejectingGetRow(final int type) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(type);
        when(rs.getRow()).thenThrow(new SQLException("Operation not supported for streaming result sets"));
        when(rs.next()).thenReturn(true);
        return rs;
    }

    private static int countWarningsWhileSkippingThreeRows(final ResultSet rs) {
        return countWarningsWhileSkippingThreeRows(rs, 3);
    }

    private static int countWarningsWhileSkippingThreeRows(final ResultSet rs, final int expectedSkipped) {
        final AtomicInteger warnings = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();

        withLoggerFailingOn(WARNING, warnings, () -> {
            try {
                skipped.set(JdbcUtil.skip(rs, 3));
            } catch (final SQLException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(expectedSkipped, skipped.get());
        return warnings.get();
    }
}
