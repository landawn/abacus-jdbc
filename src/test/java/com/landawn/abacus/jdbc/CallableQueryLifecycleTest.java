package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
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
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

class CallableQueryLifecycleTest extends CallableQueryTestSupport {

    private static final String PROBE_DIAGNOSTIC = "Failed to identify Connector/J streaming results";

    // ============================================================================
    // closeStatement() & clearParameters() best-effort cleanup
    // ============================================================================

    @Test
    public void testCloseStatement_ClearParametersThrows() throws SQLException {
        doThrow(new SQLException("clear failed")).when(callableStatement).clearParameters();
        // close() calls closeStatement(), which calls clearParameters()
        callableQuery.close();
        // No exception should propagate - warning is logged and super.closeStatement() is called
        verify(callableStatement).clearParameters();
        verify(callableStatement).close();
    }

    @Test
    public void testCloseStatement_ClearParametersRuntimeException_swallowed() throws SQLException {
        doThrow(new RuntimeException("driver failed to clear parameters")).when(callableStatement).clearParameters();

        assertDoesNotThrow(() -> callableQuery.close());

        verify(callableStatement).clearParameters();
        verify(callableStatement).close();
    }

    @Test
    public void testCloseStatement_RuntimeExceptionsFromClearAndResetAreSwallowed() throws SQLException {
        when(callableStatement.getFetchSize()).thenReturn(10);
        when(callableStatement.getQueryTimeout()).thenReturn(30);
        doThrow(new IllegalStateException("driver failed to clear parameters")).when(callableStatement).clearParameters();
        doThrow(new IllegalStateException("driver failed to reset fetch size")).when(callableStatement).setFetchSize(10);
        final AtomicInteger closeHandlerCalls = new AtomicInteger();

        callableQuery.setFetchSize(500).setQueryTimeout(60).onClose(closeHandlerCalls::incrementAndGet);

        assertDoesNotThrow(() -> callableQuery.close());

        verify(callableStatement).setFetchSize(10);
        verify(callableStatement).setQueryTimeout(30);
        verify(callableStatement).close();
        assertEquals(1, closeHandlerCalls.get());
    }

    @Test
    void closeStatement_preservesPrimaryErrorAndPrioritizesVirtualMachineError() throws SQLException {
        // Case 1: clearParameters throws AssertionError, close throws AssertionError -> primary preserved
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final AssertionError clearErr = new AssertionError("clear error");
            final AssertionError closeErr = new AssertionError("close error");
            doThrow(clearErr).when(cs).clearParameters();
            doThrow(closeErr).when(cs).close();

            final CallableQuery cq = new CallableQuery(cs);
            final AssertionError thrown = assertThrows(AssertionError.class, cq::close);
            assertSame(clearErr, thrown);
            assertArrayEquals(new Throwable[] { closeErr }, thrown.getSuppressed());
        }

        // Case 2: clearParameters throws AssertionError, close throws OutOfMemoryError -> VME takes precedence
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final AssertionError clearErr = new AssertionError("clear error");
            final OutOfMemoryError closeVme = new OutOfMemoryError("close oom");
            doThrow(clearErr).when(cs).clearParameters();
            doThrow(closeVme).when(cs).close();

            final CallableQuery cq = new CallableQuery(cs);
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, cq::close);
            assertSame(closeVme, thrown);
            assertArrayEquals(new Throwable[] { clearErr }, thrown.getSuppressed());
        }

        // Case 3: clearParameters throws OutOfMemoryError, close throws AssertionError -> primary VME stays primary
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final OutOfMemoryError clearVme = new OutOfMemoryError("clear oom");
            final AssertionError closeErr = new AssertionError("close error");
            doThrow(clearVme).when(cs).clearParameters();
            doThrow(closeErr).when(cs).close();

            final CallableQuery cq = new CallableQuery(cs);
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, cq::close);
            assertSame(clearVme, thrown);
            assertArrayEquals(new Throwable[] { closeErr }, thrown.getSuppressed());
        }
    }

    @Test
    void clearParameters_clearsOutParamsAndClosesOnFailure() throws SQLException {
        // 1) CallableQuery with no registered OUT parameters does not NPE
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final CallableQuery cq = new CallableQuery(cs);
            assertNull(cq.outParams);
            assertSame(cq, cq.clearParameters());
            verify(cs, times(1)).clearParameters();
            assertFalse(cq.isClosed);
            cq.close();
            assertThrows(IllegalStateException.class, cq::clearParameters);
        }

        // 2) CallableQuery with registered OUT parameters clears outParams on success
        {
            final CallableStatement cs = mock(CallableStatement.class);
            when(cs.getUpdateCount()).thenReturn(-1);
            final CallableQuery cq = new CallableQuery(cs).registerOutParameter(1, Types.INTEGER).registerOutParameter("outName", Types.VARCHAR);
            assertEquals(2, cq.outParams.size());

            assertSame(cq, cq.clearParameters());
            verify(cs, times(1)).clearParameters();
            assertTrue(cq.outParams.isEmpty());

            cq.executeAndGetOutParameters();
            verify(cs, never()).getInt(anyInt());
            verify(cs, never()).getString(anyString());
        }

        // 3) CallableQuery.clearParameters() failure closes query, suppresses close-handler failure, and does not clear outParams
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final SQLException clearFailure = new SQLException("clearParameters failed");
            final RuntimeException closeFailure = new RuntimeException("close handler failed");
            doThrow(clearFailure).when(cs).clearParameters();

            final CallableQuery cq = new CallableQuery(cs).registerOutParameter(1, Types.INTEGER).onClose(() -> {
                throw closeFailure;
            });

            final SQLException thrown = assertThrows(SQLException.class, cq::clearParameters);
            assertSame(clearFailure, thrown);
            assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            assertTrue(cq.isClosed);
            assertEquals(1, cq.outParams.size());
            verify(cs).close();
        }
    }

    @Test
    void callableBatchReplacementClearsOutParametersForBothRowShapes() throws SQLException {
        for (final List<?> rows : List.of(List.of(List.of(1), List.of(2)), List.of(new Object[] { 1 }, new Object[] { 2 }))) {
            final CallableStatement cs = mock(CallableStatement.class);
            when(cs.getUpdateCount()).thenReturn(-1);
            try (CallableQuery query = new CallableQuery(cs)) {
                query.registerOutParameter(2, Types.INTEGER).registerOutParameter("outName", Types.VARCHAR);
                query.addBatchParameters(rows).clearBatch();
                verify(cs, times(2)).clearParameters();
                assertTrue(query.outParams.isEmpty());
                query.registerOutParameter(3, Types.INTEGER).executeAndGetOutParameters();
                verify(cs, never()).getInt(2);
                verify(cs, never()).getString("outName");
                verify(cs).getInt(3);
            }
        }
    }

    @Test
    void callableEmptyAndScalarBatchesRetainOutParameters() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        when(cs.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(cs)) {
            query.registerOutParameter(2, Types.INTEGER);
            query.addBatchParameters(List.of()).addBatchParameters(List.of(1, 2).iterator()).clearBatch();
            verify(cs, never()).clearParameters();
            query.executeAndGetOutParameters();
            verify(cs).getInt(2);
        }
    }

    // ============================================================================
    // First ResultSet close failure after streaming probe failure
    // ============================================================================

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

    // ============================================================================
    // Cleanup observation failures (isClosed() and multi-result streaming detection)
    // ============================================================================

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

    private static CallableStatement statementWithFailingProbe(final ResultSet rs) throws SQLException {
        final CallableStatement cstmt = mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getFetchSize()).thenThrow(new IllegalStateException("proxy"));
        return cstmt;
    }

    private static List<Throwable> isClosedFailures() {
        return List.of(new SQLFeatureNotSupportedException("isClosed"), new AbstractMethodError("isClosed"), new java.io.IOException("undeclared"));
    }

    private static Answer<Boolean> throwing(final Throwable failure) {
        return inv -> {
            throw failure;
        };
    }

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

    private static CallableStatement statementFailingAfterAnUpdateCount(final SQLException advanceFailure, final Throwable detectionFailure)
            throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(3);
        when(cstmt.getMoreResults()).thenThrow(advanceFailure);
        when(cstmt.getFetchSize()).thenAnswer(throwing(detectionFailure));
        return cstmt;
    }
}
