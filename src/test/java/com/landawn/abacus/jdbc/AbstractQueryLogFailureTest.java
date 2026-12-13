package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

class AbstractQueryLogFailureTest extends TestBase {
    private final AtomicInteger failures = new AtomicInteger();

    @Test
    void failedCloseDiagnosticPreservesExecutionFailureAndSuppressedCloseFailure() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final SQLException executionFailure = new SQLException("update");
        final RuntimeException closeFailure = new IllegalStateException("close");
        when(statement.executeUpdate()).thenThrow(executionFailure);
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw closeFailure;
        });

        withLoggerFailingOn(AbstractQuery.class, "Failed to close Query", failures,
                () -> assertSame(executionFailure, assertThrows(SQLException.class, query::update)));

        assertEquals(1, failures.get());
        assertArrayEquals(new Throwable[] { closeFailure }, executionFailure.getSuppressed());
        verify(statement).close();
    }

    @Test
    void failedResetDiagnosticStillRestoresRemainingPropertiesAndClosesStatement() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(statement.getFetchSize()).thenReturn(10);
        when(statement.getQueryTimeout()).thenReturn(30);
        doThrow(new SQLException("reset")).when(statement).setFetchSize(10);
        final PreparedQuery query = new PreparedQuery(statement).setFetchSize(50).setQueryTimeout(60);

        withLoggerFailingOn(AbstractQuery.class, "Failed to reset fetch size", failures, query::close);

        assertEquals(1, failures.get());
        verify(statement).setQueryTimeout(30);
        verify(statement).close();
    }

    @Test
    void failedCancellationDiagnosticDoesNotEscapeCancel() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw new IllegalStateException("close");
        });
        final AtomicReference<Runnable> queued = new AtomicReference<>();
        final var future = query.callAsync(q -> 1, queued::set);

        withLoggerFailingOn(AbstractQuery.class, "after asynchronous task cancellation", failures, () -> assertTrue(future.cancel(false)));

        queued.get().run();
        assertEquals(1, failures.get());
        assertTrue(future.isCancelled());
        verify(statement).close();
    }

    @Test
    void failedStreamingDiagnosticStillReadsAndClosesProcedureResult() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getFetchSize()).thenThrow(new IllegalStateException("driver"));
        when(rows.next()).thenReturn(true, false);
        final CallableQuery query = new CallableQuery(statement);

        withLoggerFailingOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> assertDoesNotThrow(() -> assertTrue(query.exists())));

        assertEquals(1, failures.get());
        verify(rows).close();
        verify(statement).close();
    }
}
