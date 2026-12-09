package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;

/**
 * CallableQuery cleanup observations that must not fail a read: {@code isClosed()} of the statement when the first result
 * set of a reusable or MySQL Connector/J streaming query closes, and the Connector/J streaming detection run by the cleanup
 * of a multi-result read whose iterator stopped before the end of the results without seeing a result set (none is run once
 * the iterator found that end).
 */
class CallableQueryCleanupObservationFailureTest extends TestBase {

    private static List<Throwable> isClosedFailures() {
        return List.of(new SQLFeatureNotSupportedException("isClosed"), new AbstractMethodError("isClosed"), new java.io.IOException("undeclared"));
    }

    private static Answer<Boolean> throwing(final Throwable failure) {
        return inv -> {
            throw failure;
        };
    }

    /** A statement whose execution returns one result set with one row, followed by no further results. */
    private static CallableStatement statementWithOneRow(final Answer<Boolean> isClosed) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.isClosed()).thenAnswer(isClosed);
        when(rs.next()).thenReturn(true, false);
        return cstmt;
    }

    private static void makeConnectorJStreaming(final CallableStatement cstmt) throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(cstmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(cstmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(cstmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(cstmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
    }

    // BUG FIX (regression in 4.10.1 development): closing the first result set of a reusable query drains its trailing
    // results after asking isClosed(); a driver or pool proxy whose isClosed() throws made exists()/list()/findFirst()/...
    // fail after all rows were read. Such a failure now counts as "not closed": the statement is drained.
    @Test
    void reusableQueryDrainsWhenIsClosedFails() throws SQLException {
        for (final Throwable isClosedFailure : isClosedFailures()) {
            final CallableStatement cstmt = statementWithOneRow(throwing(isClosedFailure));
            final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

            assertTrue(query.exists(), isClosedFailure.toString());
            verify(cstmt).getMoreResults();
            assertFalse(query.isClosed, isClosedFailure.toString());

            final CallableStatement listStmt = statementWithOneRow(throwing(isClosedFailure));
            final CallableQuery listQuery = new CallableQuery(listStmt).closeAfterExecution(false);

            assertEquals(List.of("row"), listQuery.list(rs -> "row"), isClosedFailure.toString());
            verify(listStmt).getMoreResults();
        }
    }

    @Test
    void reusableQuerySkipsTheDrainOfAClosedStatement() throws SQLException {
        final CallableStatement cstmt = statementWithOneRow(inv -> true);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        assertTrue(query.exists());
        verify(cstmt, never()).getMoreResults();
    }

    @Test
    void reusableQueryRestoresTheInterruptStatusOfAnInterruptedIsClosed() throws SQLException {
        final CallableStatement cstmt = statementWithOneRow(throwing(new InterruptedException("isClosed")));
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        try {
            assertTrue(query.exists());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(cstmt).getMoreResults();
    }

    @Test
    void reusableQueryPropagatesAVirtualMachineErrorFromIsClosed() throws SQLException {
        final StackOverflowError vmError = new StackOverflowError("isClosed");
        final CallableStatement cstmt = statementWithOneRow(throwing(vmError));
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        assertSame(vmError, assertThrows(StackOverflowError.class, query::exists));
        verify(cstmt, never()).getMoreResults();
    }

    // The Connector/J streaming close of the first result set reads the remaining results also when isClosed() fails.
    @Test
    void streamingQueryReadsTheRemainingResultsWhenIsClosedFails() throws SQLException {
        for (final Throwable isClosedFailure : isClosedFailures()) {
            final CallableStatement cstmt = statementWithOneRow(throwing(isClosedFailure));
            makeConnectorJStreaming(cstmt);
            final CallableQuery query = new CallableQuery(cstmt);

            assertTrue(query.exists(), isClosedFailure.toString());
            verify(cstmt).getMoreResults();
            assertTrue(query.isClosed, isClosedFailure.toString());
        }
    }

    @Test
    void streamingQuerySkipsReadingTheResultsOfAClosedStatement() throws SQLException {
        final CallableStatement cstmt = statementWithOneRow(inv -> true);
        makeConnectorJStreaming(cstmt);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        assertTrue(query.exists());
        verify(cstmt, never()).getMoreResults();
    }

    /**
     * A statement producing no result set (only the end-of-results update count), an INTEGER OUT parameter 1 whose read
     * fails with {@code outReadFailure} (if not {@code null}), and a streaming detection failing with
     * {@code detectionFailure}.
     */
    private static CallableStatement statementWithoutResultSets(final SQLException outReadFailure, final Throwable detectionFailure) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getFetchSize()).thenAnswer(throwing(detectionFailure));

        if (outReadFailure != null) {
            when(cstmt.getInt(1)).thenThrow(outReadFailure);
            when(cstmt.getObject(1)).thenThrow(outReadFailure);
        } else {
            when(cstmt.getInt(1)).thenReturn(7);
            when(cstmt.getObject(1)).thenReturn(7);
        }

        return cstmt;
    }

    /**
     * A statement whose execution reports an update count, advancing past which fails with {@code advanceFailure}: the
     * multi-result iterator neither sees a result set nor finds the end of the results. The streaming detection fails with
     * {@code detectionFailure}.
     */
    private static CallableStatement statementFailingAfterAnUpdateCount(final SQLException advanceFailure, final Throwable detectionFailure)
            throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(3);
        when(cstmt.getMoreResults()).thenThrow(advanceFailure);
        when(cstmt.getFetchSize()).thenAnswer(throwing(detectionFailure));
        return cstmt;
    }

    // A reusable multi-result read whose iterator found the end of the results (here without ever seeing a result set) needs
    // neither the Connector/J streaming detection nor a drain of the statement: 4.10.0 ran no detection there, and a failing
    // one (getFetchSize(), getConnection(), getMetaData()) must neither fail a completed read nor attach itself to its failure.
    @Test
    void exhaustedIteratorRunsNoStreamingDetectionAndNoDrain() throws SQLException {
        final IllegalStateException detectionFailure = new IllegalStateException("pool proxy closed");

        final CallableStatement okStmt = statementWithoutResultSets(null, detectionFailure);
        final CallableQuery okQuery = new CallableQuery(okStmt).closeAfterExecution(false).registerOutParameter(1, Types.INTEGER);

        assertEquals(List.of(), okQuery.listAllResultSetsAndGetOutParameters(rs -> "row")._1);
        verify(okStmt, never()).getFetchSize();
        verify(okStmt, never()).getMoreResults();
        assertFalse(okQuery.isClosed);

        final SQLException outReadFailure = new SQLException("OUT read failed");
        final CallableStatement failingStmt = statementWithoutResultSets(outReadFailure, detectionFailure);
        final CallableQuery failingQuery = new CallableQuery(failingStmt).closeAfterExecution(false).registerOutParameter(1, Types.INTEGER);

        final SQLException thrown = assertThrows(SQLException.class, () -> failingQuery.listAllResultSetsAndGetOutParameters(rs -> "row"));
        assertSame(outReadFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        verify(failingStmt, never()).getFetchSize();
        verify(failingStmt, never()).getMoreResults();
    }

    // BUG FIX: the cleanup of a reusable multi-result read whose iterator stopped before the end of the results without
    // seeing a result set runs the Connector/J streaming detection; a runtime exception, Error or undeclared checked
    // exception from it (getFetchSize(), getConnection(), getMetaData()) is only logged, never replacing or joining the
    // real failure, here the advance past an update count, and the statement is drained as for an unidentified driver.
    // The failing detection is run once.
    @Test
    void streamingDetectionFailureDoesNotReplaceThePrimaryFailure() throws SQLException {
        final List<Throwable> detectionFailures = List.of(new IllegalStateException("pool proxy closed"), new LinkageError("driver"),
                new java.io.IOException("undeclared"));

        for (final Throwable detectionFailure : detectionFailures) {
            final SQLException advanceFailure = new SQLException("advance failed");
            final CallableStatement cstmt = statementFailingAfterAnUpdateCount(advanceFailure, detectionFailure);
            final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

            final SQLException thrown = assertThrows(SQLException.class, () -> query.listAllResultSetsAndGetOutParameters(rs -> "row"));

            assertSame(advanceFailure, thrown, detectionFailure.toString());
            assertEquals(0, thrown.getSuppressed().length, detectionFailure.toString());
            verify(cstmt, times(1)).getFetchSize();
            // The iterator's advance, then the drain.
            verify(cstmt, times(2)).getMoreResults();
            assertFalse(query.isClosed);
        }
    }

    @Test
    void interruptedStreamingDetectionRestoresTheInterruptStatus() throws SQLException {
        final InterruptedException detectionFailure = new InterruptedException("getFetchSize");
        final SQLException advanceFailure = new SQLException("advance failed");
        final CallableStatement cstmt = statementFailingAfterAnUpdateCount(advanceFailure, detectionFailure);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        try {
            final SQLException thrown = assertThrows(SQLException.class, () -> query.listAllResultSetsAndGetOutParameters(rs -> "row"));
            assertSame(advanceFailure, thrown);
            assertEquals(0, thrown.getSuppressed().length);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    // BUG FIX: without a primary failure, a failing detection (the iterator was closed before the end of the results,
    // without having seen a result set) does not fail the cleanup of a statement that executed successfully: the results
    // count as not streamed, as for CallableQuery's single-result reads, so a statement kept for reuse is drained (here
    // the drain's own failure is what is reported). A VirtualMachineError still propagates.
    @Test
    void streamingDetectionFailureWithoutPrimaryFailureCountsAsNotStreamed() throws SQLException {
        final IllegalStateException detectionFailure = new IllegalStateException("pool proxy closed");
        final SQLException drainFailure = new SQLException("drain failed");
        final CallableStatement cstmt = statementFailingAfterAnUpdateCount(drainFailure, detectionFailure);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class,
                () -> query.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(cstmt, false), null));
        assertSame(drainFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        verify(cstmt, times(1)).getFetchSize();
        assertFalse(query.isClosed);

        final CallableStatement closingStmt = statementFailingAfterAnUpdateCount(new SQLException("not reached"), detectionFailure);
        final CallableQuery closingQuery = new CallableQuery(closingStmt);

        closingQuery.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(closingStmt, false), null);
        assertTrue(closingQuery.isClosed);
        verify(closingStmt).close();

        final OutOfMemoryError vmError = new OutOfMemoryError("detection");
        final CallableStatement vmStmt = statementFailingAfterAnUpdateCount(new SQLException("not reached"), vmError);
        final CallableQuery vmQuery = new CallableQuery(vmStmt).closeAfterExecution(false);

        assertSame(vmError,
                assertThrows(OutOfMemoryError.class, () -> vmQuery.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(vmStmt, false), null)));
    }

    // A statement closed after the read is never drained, so the cleanup no longer runs the streaming detection for it:
    // the read succeeds, or keeps its own failure without a suppressed detection failure.
    @Test
    void streamingDetectionIsSkippedForAStatementClosedAfterExecution() throws SQLException {
        final IllegalStateException detectionFailure = new IllegalStateException("pool proxy closed");

        final CallableStatement okStmt = statementWithoutResultSets(null, detectionFailure);
        final CallableQuery okQuery = new CallableQuery(okStmt).registerOutParameter(1, Types.INTEGER);

        assertEquals(List.of(), okQuery.listAllResultSetsAndGetOutParameters(rs -> "row")._1);
        verify(okStmt, never()).getFetchSize();
        assertTrue(okQuery.isClosed);

        final SQLException outReadFailure = new SQLException("OUT read failed");
        final CallableStatement failingStmt = statementWithoutResultSets(outReadFailure, detectionFailure);
        final CallableQuery failingQuery = new CallableQuery(failingStmt).registerOutParameter(1, Types.INTEGER);

        final SQLException thrown = assertThrows(SQLException.class, () -> failingQuery.listAllResultSetsAndGetOutParameters(rs -> "row"));
        assertSame(outReadFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        verify(failingStmt, never()).getFetchSize();
    }

    // The close of the first result set of a Connector/J streaming query reads the remaining results only while the query is
    // open: a query closed before its result set (closing its statement) has nothing left to read, also when the statement's
    // isClosed() cannot tell.
    @Test
    void streamingResultSetClosedAfterItsQueryReadsNoRemainingResults() throws SQLException {
        for (final Throwable isClosedFailure : isClosedFailures()) {
            final CallableStatement cstmt = statementWithOneRow(throwing(isClosedFailure));
            makeConnectorJStreaming(cstmt);
            final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

            final ResultSet rs = query.executeQuery();
            query.close();
            rs.close();

            verify(cstmt, never()).getMoreResults();
            verify(cstmt, never()).isClosed();
        }
    }

    @Test
    void streamingResultSetClosedBeforeItsQueryReadsTheRemainingResults() throws SQLException {
        final CallableStatement cstmt = statementWithOneRow(inv -> false);
        makeConnectorJStreaming(cstmt);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        final ResultSet rs = query.executeQuery();
        rs.close();

        verify(cstmt).getMoreResults();
        query.close();
    }
}
