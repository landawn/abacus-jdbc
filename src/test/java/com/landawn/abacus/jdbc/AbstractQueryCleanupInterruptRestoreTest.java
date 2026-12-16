package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.stream.ObjIteratorEx;

/**
 * Cleanup paths of {@link AbstractQuery} that keep an undeclared {@link InterruptedException} (Kotlin, a sneaky throw) only
 * as a suppressed exception of the primary failure re-set the thread's interrupt flag: the drain of a reusable statement
 * after a multi-result read, and the close of a query after a failed operation (a throwing close handler).
 */
class AbstractQueryCleanupInterruptRestoreTest extends TestBase {

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    /**
     * A statement whose execution reports an update count; the iterator's advance past it fails with {@code advanceFailure}
     * (unless {@code null}), and every later {@code getMoreResults()} (the drain) throws {@code drainFailure}. The results
     * are not streamed (fetch size 0).
     */
    private static PreparedStatement statementFailingAfterAnUpdateCount(final SQLException advanceFailure, final Throwable drainFailure) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(3);

        if (advanceFailure == null) {
            when(stmt.getMoreResults()).thenAnswer(inv -> {
                throw drainFailure;
            });
        } else {
            when(stmt.getMoreResults()).thenThrow(advanceFailure).thenAnswer(inv -> {
                throw drainFailure;
            });
        }

        return stmt;
    }

    // BUG FIX: an undeclared InterruptedException of the drain of a reusable statement (getMoreResults()/getUpdateCount()),
    // kept as suppressed on the read's failure, took the thread's interrupt request with it.
    @Test
    void interruptedDrainKeptAsSuppressedRestoresTheInterruptStatus() throws SQLException {
        final SQLException advanceFailure = new SQLException("advance failed");
        final InterruptedException drainFailure = new InterruptedException("getMoreResults");
        final PreparedStatement stmt = statementFailingAfterAnUpdateCount(advanceFailure, drainFailure);
        final PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2"));

        assertSame(advanceFailure, thrown);
        assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        // The iterator's advance, then the drain.
        verify(stmt, times(2)).getMoreResults();
        assertFalse(query.isClosed);
    }

    // A drain failure other than an InterruptedException kept as suppressed leaves the interrupt flag alone.
    @Test
    void otherDrainFailureKeptAsSuppressedDoesNotInterrupt() throws SQLException {
        final SQLException advanceFailure = new SQLException("advance failed");
        final SQLException drainFailure = new SQLException("drain failed");
        final PreparedQuery query = new PreparedQuery(statementFailingAfterAnUpdateCount(advanceFailure, drainFailure)).closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2"));

        assertSame(advanceFailure, thrown);
        assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // Without a primary failure, the InterruptedException of the drain propagates itself: the flag is not re-set.
    @Test
    void interruptedDrainWithoutPrimaryFailurePropagates() throws SQLException {
        final InterruptedException drainFailure = new InterruptedException("getMoreResults");
        final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, drainFailure);
        final PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false);

        assertSame(drainFailure,
                assertThrows(InterruptedException.class, () -> query.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), null)));
        assertFalse(Thread.currentThread().isInterrupted());
        assertFalse(query.isClosed);
    }

    // BUG FIX: closing a query after a failed operation keeps a close handler's failure as suppressed; an undeclared
    // InterruptedException took the thread's interrupt request with it.
    @Test
    void interruptedCloseHandlerKeptAsSuppressedRestoresTheInterruptStatus() throws SQLException {
        final InterruptedException handlerFailure = new InterruptedException("close handler");
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException executionFailure = new SQLException("execute failed");
        when(stmt.executeUpdate()).thenThrow(executionFailure);
        final PreparedQuery query = new PreparedQuery(stmt).onClose(() -> throwUndeclared(handlerFailure));

        final SQLException thrown = assertThrows(SQLException.class, query::update);

        assertSame(executionFailure, thrown);
        assertArrayEquals(new Throwable[] { handlerFailure }, thrown.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void closeSuppressingFailureRestoresTheInterruptStatusOnlyForAnInterruptedException() throws SQLException {
        final InterruptedException handlerFailure = new InterruptedException("close handler");
        final PreparedQuery query = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(handlerFailure));
        final IllegalStateException primary = new IllegalStateException("primary");

        query.closeSuppressingFailure(primary);

        assertArrayEquals(new Throwable[] { handlerFailure }, primary.getSuppressed());
        assertTrue(Thread.interrupted());

        final IllegalStateException otherHandlerFailure = new IllegalStateException("close handler");
        final PreparedStatement otherStmt = mock(PreparedStatement.class);
        final PreparedQuery otherQuery = new PreparedQuery(otherStmt).onClose(() -> {
            throw otherHandlerFailure;
        });
        final IllegalStateException otherPrimary = new IllegalStateException("primary");

        otherQuery.closeSuppressingFailure(otherPrimary);

        assertArrayEquals(new Throwable[] { otherHandlerFailure }, otherPrimary.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
        verify(otherStmt, never()).getMoreResults();
    }

    // A close handler rethrowing the primary InterruptedException itself: that exception still propagates to the caller, so
    // the interrupt flag must not be re-set as well (the caller would see a second interrupt).
    @Test
    void closeSuppressingFailureLeavesTheInterruptStatusForTheRethrownPrimary() throws SQLException {
        final InterruptedException primary = new InterruptedException("primary");
        final PreparedQuery query = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(primary));

        query.closeSuppressingFailure(primary);

        assertArrayEquals(new Throwable[0], primary.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
        assertTrue(query.isClosed);
    }

    // A distinct InterruptedException of a close handler, kept as suppressed on a primary InterruptedException, re-sets it.
    @Test
    void closeSuppressingFailureRestoresTheInterruptStatusForADistinctInterruptedException() throws SQLException {
        final InterruptedException primary = new InterruptedException("primary");
        final InterruptedException handlerFailure = new InterruptedException("close handler");
        final PreparedQuery query = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(handlerFailure));

        query.closeSuppressingFailure(primary);

        assertArrayEquals(new Throwable[] { handlerFailure }, primary.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
    }

    // The drain of a reusable statement (and the streaming-result read of the iterator) rethrowing the primary
    // InterruptedException itself leaves the interrupt flag alone.
    @Test
    void drainRethrowingThePrimaryInterruptedExceptionDoesNotInterrupt() throws SQLException {
        final InterruptedException primary = new InterruptedException("getMoreResults");
        final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, primary);
        final PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false);

        query.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), primary);

        assertArrayEquals(new Throwable[0], primary.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
        verify(stmt, atLeastOnce()).getMoreResults();
        assertFalse(query.isClosed);
    }

    // A distinct InterruptedException of the drain, kept as suppressed on a primary InterruptedException, re-sets the flag.
    @Test
    void drainFailingWithADistinctInterruptedExceptionRestoresTheInterruptStatus() throws SQLException {
        final InterruptedException primary = new InterruptedException("primary");
        final InterruptedException drainFailure = new InterruptedException("getMoreResults");
        final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, drainFailure);
        final PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false);

        query.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), primary);

        assertArrayEquals(new Throwable[] { drainFailure }, primary.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
    }

    /** An iterator of no result set whose {@code closeResource()} throws {@code failure} undeclared. */
    private static ObjIteratorEx<ResultSet> iteratorFailingOnClose(final Throwable failure) {
        return new ObjIteratorEx<>() {
            @Override
            public boolean hasNext() {
                return false;
            }

            @Override
            public ResultSet next() {
                throw new NoSuchElementException();
            }

            @Override
            public void closeResource() {
                throwUndeclared(failure);
            }
        };
    }

    /** A statement with no further results, so the drain after the iterator's close ends at once. */
    private static PreparedStatement statementWithoutFurtherResults() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        return stmt;
    }

    @Test
    void closeAllResults_fatalIteratorClose_preservesTheInterruptedReadAndCompletesQueryCleanup() throws SQLException {
        final InterruptedException read = new InterruptedException("read");
        final InternalError iteratorFailure = new InternalError("iterator close");
        final StackOverflowError handlerFailure = new StackOverflowError("handler");
        final PreparedStatement statement = statementWithoutFurtherResults();
        final PreparedQuery query = new PreparedQuery(statement).onClose(() -> {
            throw handlerFailure;
        });

        assertSame(iteratorFailure,
                assertThrows(InternalError.class, () -> query.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(iteratorFailure), read)));

        assertArrayEquals(new Throwable[] { read, handlerFailure }, iteratorFailure.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
        verify(statement).close();
    }

    @Test
    void query2ResultSets_fatalDrainAfterAFailedRead_preservesTheReadFailure() throws SQLException {
        final SQLException read = new SQLException("advance");
        final InternalError drain = new InternalError("drain");
        final PreparedStatement stmt = statementFailingAfterAnUpdateCount(read, drain);
        try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
            assertSame(drain, assertThrows(InternalError.class, () -> query.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2")));
            assertArrayEquals(new Throwable[] { read }, drain.getSuppressed());
            assertFalse(query.isClosed);
        }
        verify(stmt).close();
    }

    // The iterator's close rethrowing the primary InterruptedException itself leaves the interrupt flag alone.
    @Test
    void iteratorCloseRethrowingThePrimaryInterruptedExceptionDoesNotInterrupt() throws SQLException {
        final InterruptedException primary = new InterruptedException("closeResource");
        final PreparedQuery query = new PreparedQuery(statementWithoutFurtherResults()).closeAfterExecution(false);

        query.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(primary), primary);

        assertArrayEquals(new Throwable[0], primary.getSuppressed());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    // A distinct InterruptedException of the iterator's close, kept as suppressed, re-sets the flag.
    @Test
    void iteratorCloseFailingWithADistinctInterruptedExceptionRestoresTheInterruptStatus() throws SQLException {
        final SQLException primary = new SQLException("primary");
        final InterruptedException closeFailure = new InterruptedException("closeResource");
        final PreparedQuery query = new PreparedQuery(statementWithoutFurtherResults()).closeAfterExecution(false);

        query.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(closeFailure), primary);

        assertArrayEquals(new Throwable[] { closeFailure }, primary.getSuppressed());
        assertTrue(Thread.currentThread().isInterrupted());
    }
}
