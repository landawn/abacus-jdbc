package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

/**
 * Closing the multi-result iterator of {@link JdbcUtil#iterateAllResultSets(Statement, boolean)}: the remaining MySQL
 * Connector/J streamed results are read also when the statement's {@code isClosed()} fails, the streaming detection is run
 * once, and the end-of-results report used by the query cleanup.
 */
class JdbcUtilAllResultSetsIteratorCloseTest extends TestBase {

    private static Answer<Boolean> throwing(final Throwable failure) {
        return inv -> {
            throw failure;
        };
    }

    /** A Connector/J streaming statement whose current result set has no rows left, followed by no further results. */
    private static Statement streamingStatement(final ResultSet current) throws SQLException {
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        when(stmt.getResultSet()).thenReturn(current);
        when(stmt.getMoreResults()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);
        return stmt;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void multiResultStreamPreservesExtractorFailureWhenDrainingAlsoFails(final boolean withLabels) throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        final IllegalStateException extraction = new IllegalStateException("cannot map this result");
        final SQLException drain = new SQLException("later result failed");
        when(current.getMetaData()).thenReturn(mock(java.sql.ResultSetMetaData.class));
        when(stmt.getMoreResults()).thenThrow(drain);

        final Stream<Integer> stream = withLabels ? JdbcUtil.streamAllResultSets(stmt, (rows, labels) -> {
            throw extraction;
        }) : JdbcUtil.streamAllResultSets(stmt, rows -> {
            throw extraction;
        });

        try (stream) {
            verify(stmt, never()).getResultSet();
            assertSame(extraction, assertThrows(IllegalStateException.class, stream::toList));
        }

        assertEquals(1, extraction.getSuppressed().length);
        assertSame(drain, ((UncheckedSQLException) extraction.getSuppressed()[0]).getCause());
        verify(current).close();
        verify(stmt, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "drain", "advance", "count" })
    void failedTraversalStillClosesTheLastStreamingDelegate(final String phase) throws SQLException {
        final ResultSet result = mock(ResultSet.class);
        final Statement stmt = streamingStatement(result);
        final SQLException failure = new SQLException(phase);
        switch (phase) {
            case "drain" -> when(result.next()).thenThrow(failure).thenReturn(false);
            case "advance" -> when(stmt.getMoreResults()).thenThrow(failure).thenReturn(false);
            case "count" -> when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(-1);
            default -> throw new AssertionError(phase);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        iterator.next();
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        iterator.closeResource();
        iterator.closeResource();
        verify(stmt, times(phase.equals("advance") ? 2 : 1)).getMoreResults();
        verify(result).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void firstLookupDuringCloseStillReleasesTheStreamingCursor(final boolean startsWithRows) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(rows);
        final SQLException failure = new SQLException("lookup failed");
        if (startsWithRows) {
            when(stmt.getResultSet()).thenThrow(failure).thenReturn(rows);
        } else {
            when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(0, -1);
            when(stmt.getMoreResults()).thenReturn(true, false);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, startsWithRows);
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        iterator.closeResource();
        verify(stmt, times(startsWithRows ? 2 : 1)).getResultSet();
        verify(stmt, times(startsWithRows ? 1 : 2)).getMoreResults();
        verify(rows).next();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retryOfAnUnconsumedCursorStillHonorsTheNullCursorRule(final boolean advancePastNull) throws SQLException {
        final Statement stmt = streamingStatement(null);
        final SQLException failure = new SQLException("lookup failed");
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(null);
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true, advancePastNull);

        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(2)).getResultSet();
        verify(stmt, times(advancePastNull ? 1 : 0)).getMoreResults();
        verify(stmt).getUpdateCount();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aNullCursorOnRetryAfterFailedTraversalChecksTheCountBeforeAdvancing(final boolean atEnd) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(null);
        final SQLException failure = new SQLException("cursor lookup");
        // The caller supplied an already executed statement. The first result could be an update count.
        when(stmt.getResultSet()).thenThrow(failure).thenReturn(null, rows);
        when(stmt.getUpdateCount()).thenReturn(atEnd ? -1 : 0, -1);
        when(stmt.getMoreResults()).thenReturn(true, false);

        try (Stream<Integer> stream = JdbcUtil.streamAllResultSets(stmt, rs -> 1)) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
        }

        verify(stmt, times(atEnd ? 1 : 2)).getUpdateCount();
        verify(stmt, times(atEnd ? 0 : 2)).getMoreResults();
        verify(rows, times(atEnd ? 0 : 1)).next();
        verify(rows, times(atEnd ? 0 : 1)).close();
        verify(stmt, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closingBeforeTraversalDoesNotReadACursorAlreadyClosedByTheCaller(final boolean advancePastNull) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = streamingStatement(rows);
        when(rows.isClosed()).thenReturn(true);
        when(rows.next()).thenThrow(new SQLException("closed cursor"));

        JdbcUtil.iterateAllResultSets(stmt, true, advancePastNull).closeResource();

        verify(rows, never()).next();
        verify(stmt).getMoreResults();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void unsuccessfulRetryDuringCloseDoesNotRestartCleanup(final boolean cursor) throws SQLException {
        final Statement stmt = streamingStatement(null);
        final SQLException first = new SQLException("lookup");
        final SQLException second = new SQLException("retry");
        if (cursor) {
            when(stmt.getResultSet()).thenThrow(first, second);
        } else {
            when(stmt.getUpdateCount()).thenThrow(first, second);
        }
        final var iterator = JdbcUtil.iterateAllResultSets(stmt, cursor);
        assertSame(first, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        assertSame(second, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(cursor ? 2 : 0)).getResultSet();
        verify(stmt, times(cursor ? 0 : 2)).getUpdateCount();
        verify(stmt, never()).getMoreResults();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void retryingATrailingCountNeverAdvancesPastMinusOne(final boolean end) throws SQLException {
        final ResultSet first = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        final Statement stmt = streamingStatement(first);
        final SQLException failure = new SQLException("trailing count");
        when(stmt.getUpdateCount()).thenThrow(failure).thenReturn(end ? -1 : 0, -1);
        when(stmt.getMoreResults()).thenReturn(false, true, false);
        when(stmt.getResultSet()).thenReturn(first, last);

        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        assertTrue(iterator.hasNext());
        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        verify(stmt, times(end ? 2 : 3)).getUpdateCount();
        verify(stmt, times(end ? 1 : 3)).getMoreResults();
        verify(first, times(end ? 1 : 0)).close();
        verify(last, times(end ? 0 : 1)).next();
        verify(last, times(end ? 0 : 1)).close();
    }

    @Test
    void laterLookupFailuresCannotReplaceTheFirstOneOrCauseUnboundedRetries() throws SQLException {
        final ResultSet first = mock(ResultSet.class);
        final Statement stmt = streamingStatement(first);
        final SQLException count = new SQLException("count");
        final SQLException claim = new SQLException("claim");
        final SQLException retry = new SQLException("retry");
        when(stmt.getUpdateCount()).thenThrow(count).thenReturn(0, -1);
        when(stmt.getMoreResults()).thenReturn(false, true, false);
        when(stmt.getResultSet()).thenReturn(first).thenThrow(claim, retry);

        final var iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        final SQLException thrown = assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause();
        assertSame(count, thrown);
        assertEquals(List.of(claim, retry), List.of(thrown.getSuppressed()));
        verify(stmt, times(2)).getMoreResults();
        verify(stmt, times(3)).getResultSet();
        verify(first).close();
    }

    @Test
    void failingDiagnosticCannotPreventDrainingAStreamingCursor() throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        when(stmt.isClosed()).thenThrow(new SQLFeatureNotSupportedException("isClosed"));
        final var failures = new java.util.concurrent.atomic.AtomicInteger();

        FailingLogAppender.withLoggerFailingOn("Failed to check whether the statement is closed", failures,
                () -> JdbcUtil.iterateAllResultSets(stmt, true).closeResource());

        assertTrue(failures.get() > 0);
        verify(current).next();
        verify(stmt).getMoreResults();
        verify(current).close();
    }

    // BUG FIX (also in 4.10.0): closeResource() asked the raw isClosed() before reading the remaining streamed results; one
    // that throws (an older driver or pool proxy) was logged as a failure to close the unconsumed result set and the remaining
    // results were never read, leaving them on the connection (an AbstractMethodError escaped). It now counts as "not closed".
    @Test
    void closeReadsTheRemainingStreamedResultsWhenIsClosedFails() throws SQLException {
        for (final Throwable isClosedFailure : List.of(new SQLFeatureNotSupportedException("isClosed"), new AbstractMethodError("isClosed"),
                new java.io.IOException("undeclared"))) {
            final ResultSet current = mock(ResultSet.class);
            final Statement stmt = streamingStatement(current);
            when(stmt.isClosed()).thenAnswer(throwing(isClosedFailure));

            JdbcUtil.iterateAllResultSets(stmt, true).closeResource();

            verify(current).next();
            verify(stmt).getMoreResults();
            verify(current).close();
        }
    }

    @Test
    void closeRestoresTheInterruptStatusOfAnInterruptedIsClosedAndReadsTheResults() throws SQLException {
        final ResultSet current = mock(ResultSet.class);
        final Statement stmt = streamingStatement(current);
        when(stmt.isClosed()).thenAnswer(throwing(new InterruptedException("isClosed")));

        try {
            JdbcUtil.iterateAllResultSets(stmt, true).closeResource();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(stmt).getMoreResults();
    }

    @Test
    void closePropagatesAVirtualMachineErrorFromIsClosed() throws SQLException {
        final StackOverflowError vmError = new StackOverflowError("isClosed");
        final Statement stmt = streamingStatement(mock(ResultSet.class));
        when(stmt.isClosed()).thenThrow(vmError);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);

        assertSame(vmError, assertThrows(StackOverflowError.class, iter::closeResource));
        verify(stmt, never()).getMoreResults();
    }

    @Test
    void closeReadsNothingOfAClosedStatement() throws SQLException {
        final Statement stmt = streamingStatement(mock(ResultSet.class));
        when(stmt.isClosed()).thenReturn(true);

        JdbcUtil.iterateAllResultSets(stmt, true).closeResource();

        verify(stmt, never()).getMoreResults();
        verify(stmt, never()).getResultSet();
    }

    @Test
    void close_unconsumedResultLookupFails_stillEndsTheIterator() throws SQLException {
        final Statement statement = mock(Statement.class);
        when(statement.getResultSet()).thenThrow(new SQLException("cursor unavailable"));
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);

        iterator.closeResource();

        assertFalse(iterator.hasNext());
        assertFalse(JdbcUtil.hasReachedEndOfResults(iterator));
        verify(statement).getResultSet();
        verify(statement, never()).close();
    }

    @ParameterizedTest(name = "isClosed is unimplemented: {0}")
    @ValueSource(booleans = { false, true })
    void advance_resultSetClosureCannotBeObserved_keepsTheDeliveredResult(final boolean unimplemented) throws SQLException {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final ResultSet cursor = mock(ResultSet.class);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.supportsMultipleOpenResults()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(cursor);
        when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(cursor.isClosed()).thenThrow(unimplemented ? new AbstractMethodError("isClosed") : new SQLFeatureNotSupportedException("isClosed"));

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet delivered = iterator.next()) {
            assertFalse(iterator.hasNext());
            verify(statement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            verify(statement, never()).getMoreResults();
            verify(cursor, never()).close();
        } finally {
            iterator.closeResource();
        }
        verify(cursor).close();
    }

    @Test
    void isStatementKnownClosedIsTrueOnlyForAStatementReportingItselfClosed() throws SQLException {
        final Statement closed = mock(Statement.class);
        when(closed.isClosed()).thenReturn(true);
        assertTrue(JdbcUtil.isStatementKnownClosed(closed));

        final Statement open = mock(Statement.class);
        assertFalse(JdbcUtil.isStatementKnownClosed(open));

        final Statement failing = mock(Statement.class);
        when(failing.isClosed()).thenThrow(new SQLException("closed?"));
        assertFalse(JdbcUtil.isStatementKnownClosed(failing));
    }

    // ---- the streaming detection is run once, also when it fails

    // BUG FIX: a runtime exception from the detection (a pool proxy's getFetchSize()) no longer escapes from the first
    // call that needs the decision; the results count as not streamed. A VirtualMachineError still propagates.
    @Test
    void failingStreamingDetectionCountsAsNotStreamedAndIsNotRepeated() throws SQLException {
        final IllegalStateException detectionFailure = new IllegalStateException("pool proxy closed");
        final Statement stmt = mock(Statement.class);
        when(stmt.getFetchSize()).thenThrow(detectionFailure);
        when(stmt.getUpdateCount()).thenReturn(3);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);

        iter.closeResource();
        assertFalse(JdbcUtil.streamsMySqlResults(iter));
        verify(stmt, times(1)).getFetchSize();

        final OutOfMemoryError vmError = new OutOfMemoryError("detection");
        final Statement vmStmt = mock(Statement.class);
        when(vmStmt.getFetchSize()).thenThrow(vmError);
        when(vmStmt.getUpdateCount()).thenReturn(3);

        assertSame(vmError, assertThrows(OutOfMemoryError.class, JdbcUtil.iterateAllResultSets(vmStmt, false)::closeResource));
    }

    // ---- hasReachedEndOfResults(ObjIteratorEx)

    @Test
    void hasReachedEndOfResultsOnlyOnceHasNextFoundTheEnd() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.getUpdateCount()).thenReturn(5, -1);
        when(stmt.getMoreResults()).thenReturn(false);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);
        assertFalse(JdbcUtil.hasReachedEndOfResults(iter));

        assertFalse(iter.hasNext());
        assertTrue(JdbcUtil.hasReachedEndOfResults(iter));

        iter.closeResource();
        assertTrue(JdbcUtil.hasReachedEndOfResults(iter));
        // No streaming detection was needed.
        verify(stmt, never()).getFetchSize();
    }

    @Test
    void hasReachedEndOfResultsIsFalseForAnIteratorClosedBeforeTheEnd() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.getUpdateCount()).thenReturn(5);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, false);
        iter.closeResource();

        assertFalse(iter.hasNext());
        assertFalse(JdbcUtil.hasReachedEndOfResults(iter));
    }

    @Test
    void hasReachedEndOfResultsIsFalseForAnotherIterator() {
        assertFalse(JdbcUtil.hasReachedEndOfResults(ObjIteratorEx.empty()));
        assertFalse(JdbcUtil.hasReachedEndOfResults(null));
    }
}
