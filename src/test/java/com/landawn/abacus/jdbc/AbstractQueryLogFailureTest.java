package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void update_closeAndDiagnosticFail_preservesTheExecutionFailureUnlessTheVmFails(final boolean fatal) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final SQLException execution = new SQLException("update");
        final IllegalStateException close = new IllegalStateException("close");
        final Error diagnostic = fatal ? new InternalError("appender") : new AssertionError("appender");
        when(statement.executeUpdate()).thenThrow(execution);
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw close;
        });

        withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to close Query", failures, () -> diagnostic,
                () -> assertSame(fatal ? diagnostic : execution, assertThrows(Throwable.class, query::update)));

        assertEquals(1, failures.get());
        assertArrayEquals(fatal ? new Throwable[] { close } : new Throwable[] { close, diagnostic }, execution.getSuppressed());
        assertArrayEquals(fatal ? new Throwable[] { execution } : new Throwable[0], diagnostic.getSuppressed());
        verify(statement).close();
    }

    @Test
    void update_fatalCloseFollowedByFatalDiagnostic_keepsTheFirstVmError() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final SQLException execution = new SQLException("update");
        final InternalError close = new InternalError("close");
        final StackOverflowError diagnostic = new StackOverflowError("appender");
        when(statement.executeUpdate()).thenThrow(execution);
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw close;
        });

        withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to close Query", failures, () -> diagnostic,
                () -> assertSame(close, assertThrows(InternalError.class, query::update)));

        assertEquals(1, failures.get());
        assertArrayEquals(new Throwable[] { execution, diagnostic }, close.getSuppressed());
        verify(statement).close();
    }

    @Test
    void close_clearParametersWarningAndCloseFail_preservesTheDiagnosticAndBothDriverFailures() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final SQLException clear = new SQLException("clear parameters");
        final AssertionError diagnostic = new AssertionError("appender");
        final AssertionError close = new AssertionError("close");
        doThrow(clear).when(statement).clearParameters();
        doThrow(close).when(statement).close();
        final CallableQuery query = new CallableQuery(statement);

        withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to clear parameters", failures, () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, query::close)));

        assertEquals(1, failures.get());
        assertArrayEquals(new Throwable[] { clear, close }, diagnostic.getSuppressed());
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void update_callableCleanupLoggerThrowsVmError_keepsTheFirstVmError(final boolean fatalExecution) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final Throwable execution = fatalExecution ? new StackOverflowError("update") : new SQLException("update");
        final SQLException clear = new SQLException("clear parameters");
        final InternalError diagnostic = new InternalError("appender");
        final AtomicInteger releases = new AtomicInteger();
        when(statement.executeUpdate()).thenThrow(execution);
        doThrow(clear).when(statement).clearParameters();
        final CallableQuery query = new CallableQuery(statement).onClose(releases::incrementAndGet);

        withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to clear parameters", failures, () -> diagnostic,
                () -> assertSame(fatalExecution ? execution : diagnostic, assertThrows(VirtualMachineError.class, query::update)));

        assertEquals(1, failures.get());
        assertEquals(1, releases.get());
        assertArrayEquals(fatalExecution ? new Throwable[] { clear } : new Throwable[] { clear, execution }, diagnostic.getSuppressed());
        assertArrayEquals(fatalExecution ? new Throwable[] { diagnostic } : new Throwable[0], execution.getSuppressed());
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cancel_cleanupAndDiagnosticFail_onlyPropagatesVmFailures(final boolean fatal) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final IllegalStateException close = new IllegalStateException("close");
        final Error diagnostic = fatal ? new InternalError("appender") : new AssertionError("appender");
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw close;
        });
        final AtomicReference<Runnable> queued = new AtomicReference<>();
        final var future = query.callAsync(q -> 1, queued::set);

        withLoggerThrowingErrorOn(AbstractQuery.class, "after asynchronous task cancellation", failures, () -> diagnostic, () -> {
            if (fatal) {
                assertSame(diagnostic, assertThrows(InternalError.class, () -> future.cancel(false)));
                assertArrayEquals(new Throwable[] { close }, diagnostic.getSuppressed());
            } else {
                assertTrue(future.cancel(false));
            }
        });

        queued.get().run();
        assertEquals(1, failures.get());
        assertTrue(future.isCancelled());
        verify(statement).close();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void failedStreamingProbeClosesTheAcquiredCursorOfAReusableProcedure(final boolean fatalClose, final boolean fatalDrain) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final AssertionError diagnostic = new AssertionError("appender");
        final Throwable close = fatalClose ? new InternalError("cursor") : new SQLException("cursor");
        final StackOverflowError drain = new StackOverflowError("drain");
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
        doThrow(close).when(rows).close();
        if (fatalDrain) {
            when(statement.getMoreResults()).thenThrow(drain);
        }

        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false)) {
            final Throwable first = fatalClose ? close : diagnostic;
            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                    () -> assertSame(fatalDrain && !fatalClose ? drain : first, assertThrows(Error.class, query::exists)));
            assertEquals(1, failures.get());
            verify(rows).close();
            verify(statement).getMoreResults();
            if (fatalClose) {
                assertArrayEquals(fatalDrain ? new Throwable[] { diagnostic, drain } : new Throwable[] { diagnostic }, close.getSuppressed());
            } else {
                assertArrayEquals(new Throwable[] { close }, diagnostic.getSuppressed());
                if (fatalDrain) {
                    assertArrayEquals(new Throwable[] { diagnostic }, drain.getSuppressed());
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "true,false", "true,true", "false,false", "false,true" })
    void failedStreamingDiagnosticBeforeOutParametersReleasesThePendingResults(final boolean startsWithRows, final boolean drainFails) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final AssertionError diagnostic = new AssertionError("appender");
        final SQLException drain = new SQLException("drain");
        when(statement.execute()).thenReturn(startsWithRows);
        when(statement.getUpdateCount()).thenReturn(startsWithRows ? -1 : 1, -1);
        when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
        if (drainFails) {
            when(statement.getMoreResults()).thenThrow(drain);
        }

        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false)) {
            query.registerOutParameter(1, java.sql.Types.INTEGER);
            withLoggerThrowingErrorOn(AbstractQuery.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, query::executeAndGetOutParameters)));
            assertEquals(1, failures.get());
            verify(statement).getMoreResults();
            verify(statement, never()).getInt(1);
            verify(statement, never()).close();
            assertArrayEquals(drainFails ? new Throwable[] { drain } : new Throwable[0], diagnostic.getSuppressed());
        }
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

    @ParameterizedTest(name = "traverse={0}, cursor={1}, close fails={2}")
    @CsvSource({ "false,true,false", "false,true,true", "false,false,false", "true,true,false" })
    void aFailedStreamingDiagnosticReleasesAnyPendingCursor(final boolean traverse, final boolean hasCursor, final boolean closeFails) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final AssertionError diagnostic = new AssertionError("appender");
        final SQLException close = new SQLException("cursor close");
        when(statement.getFetchSize()).thenThrow(new SQLException("driver"));
        when(statement.getResultSet()).thenReturn(hasCursor ? rows : null);
        if (closeFails) {
            doThrow(close).when(rows).close();
        }

        try (var results = JdbcUtil.streamAllResultSets(statement)) {
            withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to identify Connector/J", failures, () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, traverse ? results::toList : results::close)));
        }

        assertEquals(1, failures.get());
        verify(statement).getFetchSize();
        verify(statement).getResultSet();
        verify(rows, times(hasCursor ? 1 : 0)).close();
        verify(statement, never()).close();
        assertArrayEquals(closeFails ? new Throwable[] { close } : new Throwable[0], diagnostic.getSuppressed());
    }
}
