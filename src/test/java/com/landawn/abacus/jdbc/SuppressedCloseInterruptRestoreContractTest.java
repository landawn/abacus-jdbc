package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.util.ContinuableFuture;

/**
 * Shared behavioral contract test verifying interrupt-status restoration when an undeclared
 * {@link InterruptedException} (e.g., from Kotlin or sneaky throw) is thrown by a close handler or JDBC close
 * and suppressed onto another failure or logged instead of propagating directly:
 * <ul>
 *   <li>composed close handlers ({@code CloseHandlers.run})</li>
 *   <li>{@code AbstractQuery.close()} after a failed statement cleanup</li>
 *   <li>closing a query whose asynchronous task was cancelled before execution ({@code AsyncQueryFutureTask.done})</li>
 *   <li>statement close after a failed preparation ({@code JdbcUtil.closeAfterPreparationFailure})</li>
 * </ul>
 * An {@link InterruptedException} that propagates directly as the primary failure leaves the interrupt flag alone.
 */
class SuppressedCloseInterruptRestoreContractTest extends TestBase {

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }

    private static Runnable throwing(final Throwable failure) {
        return () -> SuppressedCloseInterruptRestoreContractTest.<RuntimeException> throwUndeclared(failure);
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // ---- CloseHandlers.run ----

    @Test
    void interruptedOlderCloseHandlerKeptAsSuppressedRestoresTheInterruptStatus() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InterruptedException interrupted = new InterruptedException("older handler");
        final IllegalStateException primary = new IllegalStateException("newer handler");
        final AtomicInteger oldest = new AtomicInteger();
        // Handlers run newest first: the newest one's failure is primary.
        final PreparedQuery query = new PreparedQuery(stmt).onClose(oldest::incrementAndGet).onClose(throwing(interrupted)).onClose(throwing(primary));

        assertSame(primary, assertThrows(IllegalStateException.class, query::close));
        assertArrayEquals(new Throwable[] { interrupted }, primary.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        assertEquals(1, oldest.get());
        verify(stmt).close();
    }

    @Test
    void interruptedCloseHandlerPropagatingAsPrimaryDoesNotInterrupt() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InterruptedException interrupted = new InterruptedException("newer handler");
        final IllegalStateException older = new IllegalStateException("older handler");
        final PreparedQuery query = new PreparedQuery(stmt).onClose(throwing(older)).onClose(throwing(interrupted));

        assertSame(interrupted, assertThrows(InterruptedException.class, query::close));
        assertArrayEquals(new Throwable[] { older }, interrupted.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void otherSuppressedCloseHandlerFailureDoesNotInterrupt() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Exception older = new Exception("older handler");
        final IllegalStateException primary = new IllegalStateException("newer handler");
        final PreparedQuery query = new PreparedQuery(stmt).onClose(throwing(older)).onClose(throwing(primary));

        assertSame(primary, assertThrows(IllegalStateException.class, query::close));
        assertArrayEquals(new Throwable[] { older }, primary.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // ---- AbstractQuery.close() after a failed closeStatement() ----

    /** A query whose {@code closeStatement()} fails with {@code resetFailure} (an {@code Error} of a property reset). */
    private static PreparedQuery queryWithFailingStatementCleanup(final PreparedStatement stmt, final Error resetFailure) throws SQLException {
        when(stmt.getFetchSize()).thenReturn(100);
        final PreparedQuery query = new PreparedQuery(stmt).setFetchSize(500);
        doThrow(resetFailure).when(stmt).setFetchSize(100);
        return query;
    }

    @Test
    void interruptedCloseHandlerSuppressedOnStatementCleanupFailureRestoresTheInterruptStatus() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError resetFailure = new AssertionError("reset failed");
        final InterruptedException interrupted = new InterruptedException("close handler");
        final PreparedQuery query = queryWithFailingStatementCleanup(stmt, resetFailure).onClose(throwing(interrupted));

        assertSame(resetFailure, assertThrows(AssertionError.class, query::close));
        assertArrayEquals(new Throwable[] { interrupted }, resetFailure.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        verify(stmt).close();
    }

    @Test
    void otherCloseHandlerFailureSuppressedOnStatementCleanupFailureDoesNotInterrupt() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AssertionError resetFailure = new AssertionError("reset failed");
        final IllegalStateException handlerFailure = new IllegalStateException("close handler");
        final PreparedQuery query = queryWithFailingStatementCleanup(stmt, resetFailure).onClose(throwing(handlerFailure));

        assertSame(resetFailure, assertThrows(AssertionError.class, query::close));
        assertArrayEquals(new Throwable[] { handlerFailure }, resetFailure.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    private static Exception closeInterruption(final boolean wrapped) {
        final InterruptedException interrupted = new InterruptedException("close handler");
        return wrapped ? new UncheckedInterruptedException(interrupted) : interrupted;
    }

    // Without a statement cleanup failure the handler's interruption propagates as itself.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedSingleCloseHandlerPropagatesWithoutInterrupting(final boolean wrapped) throws SQLException {
        final Exception interrupted = closeInterruption(wrapped);
        final PreparedQuery query = new PreparedQuery(mock(PreparedStatement.class)).onClose(throwing(interrupted));

        assertSame(interrupted, assertThrows(interrupted.getClass(), query::close));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // ---- AsyncQueryFutureTask.done ----

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedCloseHandlerLoggedByCancelRestoresTheInterruptStatus(final boolean wrapped) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final AtomicInteger calls = new AtomicInteger();
        final PreparedQuery query = new PreparedQuery(stmt).onClose(throwing(closeInterruption(wrapped)));

        final ContinuableFuture<Integer> future = query.callAsync(q -> calls.incrementAndGet(), scheduled::set);

        assertTrue(future.cancel(false));
        assertTrue(Thread.currentThread().isInterrupted());
        assertTrue(query.isClosed);
        verify(stmt).close();

        Thread.interrupted();
        scheduled.get().run();
        assertEquals(0, calls.get());
    }

    @Test
    void otherCloseHandlerFailureLoggedByCancelDoesNotInterrupt() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final PreparedQuery query = new PreparedQuery(stmt).onClose(throwing(new IOException("close handler")));

        final ContinuableFuture<Integer> future = query.callAsync(q -> 1, scheduled::set);

        assertTrue(future.cancel(false));
        assertFalse(Thread.currentThread().isInterrupted());
        assertTrue(query.isClosed);
    }

    // ---- JdbcUtil.closeAfterPreparationFailure ----

    private static PreparedStatement statementFailing(final Connection conn, final Throwable bindingFailure, final Throwable closeFailure) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        doAnswer(inv -> {
            throw bindingFailure;
        }).when(stmt).setInt(1, 1);
        doAnswer(inv -> {
            throw closeFailure;
        }).when(stmt).close();
        return stmt;
    }

    @Test
    void interruptedStatementCloseSuppressedOnBindingFailureRestoresTheInterruptStatus() throws SQLException {
        final Connection conn = mock(Connection.class);
        final SQLException bindingFailure = new SQLException("binding failure");
        final InterruptedException interrupted = new InterruptedException("close");
        final PreparedStatement stmt = statementFailing(conn, bindingFailure, interrupted);

        assertSame(bindingFailure, assertThrows(SQLException.class, () -> JdbcUtil.prepareStmt(conn, "SELECT ?", 1)));
        assertArrayEquals(new Throwable[] { interrupted }, bindingFailure.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        verify(stmt).close();
    }

    @Test
    void otherStatementCloseFailureSuppressedOnBindingFailureDoesNotInterrupt() throws SQLException {
        final Connection conn = mock(Connection.class);
        final SQLException bindingFailure = new SQLException("binding failure");
        final SQLException closeFailure = new SQLException("close");
        statementFailing(conn, bindingFailure, closeFailure);

        assertSame(bindingFailure, assertThrows(SQLException.class, () -> JdbcUtil.prepareStmt(conn, "SELECT ?", 1)));
        assertArrayEquals(new Throwable[] { closeFailure }, bindingFailure.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // The binding's own InterruptedException propagates as itself (also when the close rethrows that instance).
    @Test
    void interruptedBindingFailurePropagatesWithoutInterrupting() throws SQLException {
        final Connection conn = mock(Connection.class);
        final InterruptedException interrupted = new InterruptedException("binding");
        statementFailing(conn, interrupted, interrupted);

        assertSame(interrupted, assertThrows(InterruptedException.class, () -> JdbcUtil.prepareStmt(conn, "SELECT ?", 1)));
        assertEquals(0, interrupted.getSuppressed().length);
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
