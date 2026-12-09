package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;

/**
 * A single-result read of a {@link CallableQuery} ({@code exists()}, {@code list(...)}, {@code executeQuery()}, ...) asks,
 * after the procedure has executed, whether MySQL Connector/J streams the statement's results. A driver or pool proxy that
 * fails that detection with something other than the {@code SQLException}/{@code UnsupportedOperationException}/
 * {@code AbstractMethodError} the detection itself reports as "not streamed" must not fail the read (4.10.0 ran no
 * detection for these reads): the results count as not streamed.
 */
class CallableQueryStreamingDetectionFailureTest extends TestBase {

    private static List<Throwable> detectionFailures() {
        return List.of(new IllegalStateException("proxy"), new NoSuchMethodError("getFetchSize"), new java.io.IOException("undeclared"));
    }

    /** A statement returning one result set with one row, whose streaming detection fails in {@code getFetchSize()}. */
    private static CallableStatement statementWithFailingDetection(final Throwable detectionFailure, final ResultSet rs) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getFetchSize()).thenAnswer(inv -> {
            throw detectionFailure;
        });
        when(rs.next()).thenReturn(true, false);
        return cstmt;
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void singleResultReadsTreatAFailedDetectionAsNotStreamed() throws SQLException {
        for (final Throwable detectionFailure : detectionFailures()) {
            for (final boolean reusable : new boolean[] { false, true }) {
                final String label = detectionFailure + ", reusable=" + reusable;

                final ResultSet rs = Mockito.mock(ResultSet.class);
                final CallableStatement cstmt = statementWithFailingDetection(detectionFailure, rs);
                final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable);

                assertTrue(query.exists(), label);
                // Not streamed: the result set is closed by the read instead of being read to its end.
                verify(rs).close();
                assertEquals(!reusable, query.isClosed, label);

                final ResultSet listRs = Mockito.mock(ResultSet.class);
                final CallableQuery listQuery = new CallableQuery(statementWithFailingDetection(detectionFailure, listRs)).closeAfterExecution(!reusable);

                assertEquals(List.of("row"), listQuery.list(r -> "row"), label);
                verify(listRs).close();

                if (reusable) {
                    query.close();
                    listQuery.close();
                }

                assertFalse(Thread.currentThread().isInterrupted(), label);
            }
        }
    }

    @Test
    void executeQueryTreatsAFailedDetectionAsNotStreamed() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final CallableStatement cstmt = statementWithFailingDetection(new IllegalStateException("proxy"), rs);

        try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);
             ResultSet result = query.executeQuery()) {
            assertTrue(result.next());
            assertFalse(result.next());
        }

        verify(rs).close();
    }

    // An undeclared InterruptedException of the detection is swallowed with the thread's interrupt status restored.
    @Test
    void interruptedDetectionRestoresTheInterruptStatus() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final CallableQuery query = new CallableQuery(statementWithFailingDetection(new InterruptedException("getFetchSize"), rs));

        assertTrue(query.exists());
        assertTrue(Thread.currentThread().isInterrupted());
        verify(rs).close();
    }

    // A VirtualMachineError is no detection answer: it propagates, and the query is still closed.
    @Test
    void virtualMachineErrorOfTheDetectionPropagates() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final StackOverflowError vmError = new StackOverflowError("getFetchSize");
        final CallableQuery query = new CallableQuery(statementWithFailingDetection(vmError, rs));

        assertSame(vmError, assertThrows(StackOverflowError.class, query::exists));
        assertTrue(query.isClosed);
    }

    // A successful detection still decides: Connector/J streaming results are read to their end instead of being closed
    // before the statement's remaining results are read.
    @Test
    void successfulDetectionStillSelectsStreamingCleanup() throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(cstmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(cstmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(cstmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        when(rs.next()).thenReturn(true, false);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);

        assertTrue(query.exists());
        // The streaming cleanup advanced the statement past its results.
        verify(cstmt).getMoreResults();
        verify(metadata).getDriverName();
        query.close();
    }

    /** A statement of a procedure that returns no result set and one INTEGER OUT parameter, whose detection fails. */
    private static CallableStatement outParamStatementWithFailingDetection(final Throwable detectionFailure) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(false);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getInt(1)).thenReturn(123);
        when(cstmt.getFetchSize()).thenAnswer(inv -> {
            throw detectionFailure;
        });
        return cstmt;
    }

    // BUG FIX: the drain before the OUT parameters are read ran the unguarded detection (as in 4.10.0), so a pool proxy
    // failing getFetchSize() failed executeAndGetOutParameters() after the procedure had executed.
    @Test
    void executeAndGetOutParametersTreatsAFailedDetectionAsNotStreamed() throws SQLException {
        for (final Throwable detectionFailure : detectionFailures()) {
            for (final boolean reusable : new boolean[] { false, true }) {
                final String label = detectionFailure + ", reusable=" + reusable;
                final CallableStatement cstmt = outParamStatementWithFailingDetection(detectionFailure);
                final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable);
                query.registerOutParameter(1, java.sql.Types.INTEGER);

                final Jdbc.OutParamResult result = query.executeAndGetOutParameters();

                assertEquals(Integer.valueOf(123), result.getOutParamValue(1), label);
                // Not streamed: the remaining results are advanced past without being read.
                verify(cstmt).getMoreResults();
                verify(cstmt, never()).getResultSet();
                assertEquals(!reusable, query.isClosed, label);
                assertFalse(Thread.currentThread().isInterrupted(), label);

                query.close();
            }
        }
    }

    @Test
    void executeAndGetOutParametersRestoresTheInterruptStatusOfAnInterruptedDetection() throws SQLException {
        final CallableQuery query = new CallableQuery(outParamStatementWithFailingDetection(new InterruptedException("getFetchSize")));
        query.registerOutParameter(1, java.sql.Types.INTEGER);

        assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1));
        assertTrue(Thread.currentThread().isInterrupted());
    }

    // A VirtualMachineError is no detection answer here either: it propagates, the OUT parameters are not read, and the
    // query is closed.
    @Test
    void executeAndGetOutParametersPropagatesAVirtualMachineErrorOfTheDetection() throws SQLException {
        final StackOverflowError vmError = new StackOverflowError("getFetchSize");
        final CallableStatement cstmt = outParamStatementWithFailingDetection(vmError);
        final CallableQuery query = new CallableQuery(cstmt);
        query.registerOutParameter(1, java.sql.Types.INTEGER);

        assertSame(vmError, assertThrows(StackOverflowError.class, query::executeAndGetOutParameters));
        verify(cstmt, never()).getInt(1);
        assertTrue(query.isClosed);
    }

    // A successful detection still decides for executeAndGetOutParameters(): Connector/J streamed results are read to
    // their end before the statement is advanced.
    @Test
    void executeAndGetOutParametersStillReadsStreamedResultsToTheirEnd() throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getInt(1)).thenReturn(123);
        when(cstmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(cstmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(cstmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(cstmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");
        when(rs.next()).thenReturn(true, false);
        final CallableQuery query = new CallableQuery(cstmt);
        query.registerOutParameter(1, java.sql.Types.INTEGER);

        assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1));
        verify(rs, Mockito.times(2)).next();
    }

    // A detection failure of the kind the detection reports itself (SQLException) keeps working as before.
    @Test
    void sqlExceptionOfTheDetectionIsStillNotStreamed() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final CallableStatement cstmt = statementWithFailingDetection(new SQLException("getFetchSize"), rs);
        final CallableQuery query = new CallableQuery(cstmt);

        assertTrue(query.exists());
        verify(rs).close();
        verify(cstmt, never()).getConnection();
    }
}
