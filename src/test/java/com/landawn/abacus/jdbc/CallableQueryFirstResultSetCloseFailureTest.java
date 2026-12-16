package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.TestBase;

/**
 * When the streaming probe that wraps the first result set of a {@link CallableQuery} fails with an ordinary failure (here
 * an {@code Error} of the probe's diagnostic), the unwrapped cursor is closed before the failure propagates. A
 * {@link VirtualMachineError} of that close takes precedence, with the probe failure suppressed on it; an ordinary close
 * failure is suppressed on the probe failure. A reusable statement is drained either way.
 */
class CallableQueryFirstResultSetCloseFailureTest extends TestBase {

    private static final String PROBE_DIAGNOSTIC = "Failed to identify Connector/J streaming results";

    private static CallableStatement statementWithFailingProbe(final ResultSet rs) throws SQLException {
        final CallableStatement cstmt = mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getFetchSize()).thenThrow(new IllegalStateException("proxy"));
        return cstmt;
    }

    @ParameterizedTest
    @CsvSource({ "true, false", "true, true", "false, false", "false, true" })
    void closeFailureAfterFailedProbe(final boolean fatalClose, final boolean reusable) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final CallableStatement cstmt = statementWithFailingProbe(rs);
        final AssertionError probeFailure = new AssertionError("appender");
        final Throwable closeFailure = fatalClose ? new OutOfMemoryError("close") : new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable);
        final AtomicInteger diagnostics = new AtomicInteger();

        try {
            withLoggerThrowingErrorOn(AbstractQuery.class, PROBE_DIAGNOSTIC, diagnostics, () -> probeFailure, () -> {
                final Throwable thrown = assertThrows(Throwable.class, query::exists);
                if (fatalClose) {
                    assertSame(closeFailure, thrown);
                    assertEquals(List.of(probeFailure), List.of(thrown.getSuppressed()));
                } else {
                    assertSame(probeFailure, thrown);
                    assertEquals(List.of(closeFailure), List.of(thrown.getSuppressed()));
                }
            });

            assertEquals(1, diagnostics.get());
            verify(rs).close();
            // The cursor was never delivered, so the reusable statement's remaining results are discarded.
            verify(cstmt, reusable ? times(1) : never()).getMoreResults();
            assertEquals(!reusable, query.isClosed);
        } finally {
            query.close();
        }
    }
}
