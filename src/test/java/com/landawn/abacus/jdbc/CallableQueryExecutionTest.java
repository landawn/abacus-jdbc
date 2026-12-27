package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.mysql.cj.Query;
import com.mysql.cj.conf.RuntimeProperty;
import com.mysql.cj.exceptions.CJException;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.jdbc.StatementImpl;
import com.mysql.cj.jdbc.result.ResultSetImpl;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ResultsetRows;

@Tag("2025")
class CallableQueryExecutionTest extends CallableQueryTestSupport {

    // --- executeQuery() returns the first ResultSet (L2104) ---

    @Test
    public void testStream_ProcedureWithoutResultSet_ClosesEmptyResultSetProxy() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        try (com.landawn.abacus.util.stream.Stream<String> stream = callableQuery.stream(rs -> rs.getString(1))) {
            assertEquals(List.of(), stream.toList());
        }

        verify(callableStatement).close();
    }

    @Test
    public void testExecuteQuery_ReturnsFirstResultSet() throws SQLException {
        ResultSet mockRs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(mockRs);
        ResultSet rs = callableQuery.executeQuery();
        // Wrapped for parity with PreparedQuery/NamedQuery reads: values are normalized by ResultSetProxy.
        assertTrue(rs instanceof com.landawn.abacus.jdbc.ResultSetProxy);
        rs.next();
        verify(mockRs).next(); // the proxy delegates to the procedure's first ResultSet
    }

    // --- executeQuery() else-branch: update count loop (L2106, L2107) ---

    @Test
    public void testExecuteQuery_UpdateCountLoop_ElseBranch() throws SQLException {
        // execute()=false so ret=false; getUpdateCount()=5 first â†’ enters while, hits else branch
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(5, -1);
        when(callableStatement.getMoreResults()).thenReturn(false);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<?, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters();
        assertNotNull(result);
        verify(callableStatement).getMoreResults();
    }

    // executeQuery() with isFetchDirectionSet already true (L2102 pc)
    @Test
    public void testExecuteQuery_FetchDirectionAlreadySet() throws SQLException {
        callableQuery.setFetchDirection(FetchDirection.FORWARD);
        // reset mock to track only executeQuery() calls
        Mockito.reset(callableStatement);
        Connection connection = Mockito.mock(Connection.class);
        when(callableStatement.getConnection()).thenReturn(connection);
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        ResultSet rs = callableQuery.executeQuery();
        assertNotNull(rs);
        assertFalse(rs.next());
        // setFetchDirection should NOT be called by executeQuery since it was already set
        verify(callableStatement, Mockito.never()).setFetchDirection(ResultSet.FETCH_FORWARD);
    }

    // Regression: CallableQuery.executeQuery() override (which walks past update counts to find the
    // first ResultSet) used to set FETCH_FORWARD without capturing the prior driver-default fetch
    // direction. closeStatement() then couldn't restore it on pooled CallableStatement reuse.
    // Fix mirrors the AbstractQuery.executeQuery fix â€” capture before mutating.
    @Test
    public void testExecuteQuery_CapturesDefaultFetchDirectionForRestoration() throws Exception {
        when(callableStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        // Make the result-walk terminate quickly: execute returns false (no first RS), then
        // getUpdateCount -1 means no more results, loop exits returning null.
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        // executeQuery is protected; invoke via reflection.
        final java.lang.reflect.Method m = CallableQuery.class.getDeclaredMethod("executeQuery");
        m.setAccessible(true);
        m.invoke(callableQuery);

        // The fix captures the prior direction before forcing FORWARD.
        verify(callableStatement).getFetchDirection();
        verify(callableStatement).setFetchDirection(ResultSet.FETCH_FORWARD);

        // close() must restore the original FETCH_REVERSE direction. Pre-fix the capture never
        // happened and the restoration in closeStatement was a no-op (default == -1).
        callableQuery.close();
        verify(callableStatement).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    // --- executeQuery() returns an empty ResultSet when no result sets (L2096-2111) ---

    @Test
    public void testExecuteQuery_ReturnsEmptyResultSetWhenNoResultSet() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        // isFetchDirectionSet=false so setFetchDirection is called first
        ResultSet rs = callableQuery.executeQuery();
        assertNotNull(rs);
        assertFalse(rs.next());
        assertTrue(rs.equals(rs));
        assertEquals(System.identityHashCode(rs), rs.hashCode());
        assertTrue(rs.toString().contains("did not return a ResultSet"));
        verify(callableStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
    }

    @Test
    public void testExecuteQuery_SkipsNullResultSetClaimAndFindsLaterResultSet() throws SQLException {
        final ResultSet laterResultSet = mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        when(callableStatement.getResultSet()).thenReturn(null, laterResultSet);
        when(callableStatement.getMoreResults()).thenReturn(true);

        final ResultSet actual = callableQuery.executeQuery();

        assertNotNull(actual);
        assertNotSame(laterResultSet, actual);
        assertFalse(actual.next());
        verify(callableStatement).getMoreResults();
        verify(callableStatement, Mockito.times(2)).getResultSet();
        verify(laterResultSet).next();
    }

    // --- executeThenApply(Function<CallableStatement>) (L2140) ---

    @Test
    public void testExecuteThenApply_WithFunction() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        String result = callableQuery.executeThenApply(stmt -> "done");
        assertEquals("done", result);
        verify(callableStatement).execute();
    }

    // --- executeThenApply(BiFunction<CallableStatement, Boolean>) (L2174) ---

    @Test
    public void testExecuteThenApply_WithBiFunction() throws SQLException {
        when(callableStatement.execute()).thenReturn(true);
        Boolean result = callableQuery.executeThenApply((stmt, isResultSet) -> isResultSet);
        assertTrue(result);
        verify(callableStatement).execute();
    }

    @Test
    public void testExecuteThenApplyCannotClearRegisteredOutParameters() throws SQLException {
        when(callableStatement.execute()).thenReturn(false, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.closeAfterExecution(false).registerOutParameter(1, Types.INTEGER);

        callableQuery.executeThenApply((stmt, definitions, isResultSet) -> {
            definitions.clear();
            return null;
        });

        final Jdbc.OutParamResult result = callableQuery.executeAndGetOutParameters();
        assertEquals(1, result.getOutParams().size());
        assertEquals(1, result.getOutParams().get(0).parameterIndex());
    }

    // executeThenApply(TriFunction) without registered outParams (L2234 pc)
    @Test
    public void testExecuteThenApply_TriFunction_NoOutParams() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        String result = callableQuery.executeThenApply((stmt, outParams, isResultSet) -> {
            assertEquals(0, outParams.size());
            return "no-outparams";
        });
        assertEquals("no-outparams", result);
    }

    // --- executeThenAccept(Consumer<CallableStatement>) (L2264) ---

    @Test
    public void testExecuteThenAccept_WithConsumer() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        final boolean[] called = { false };
        callableQuery.executeThenAccept(stmt -> called[0] = true);
        assertTrue(called[0]);
        verify(callableStatement).execute();
    }

    // --- executeThenAccept(BiConsumer<CallableStatement, Boolean>) (L2295) ---

    @Test
    public void testExecuteThenAccept_WithBiConsumer() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        final boolean[] called = { false };
        callableQuery.executeThenAccept((stmt, isResultSet) -> called[0] = true);
        assertTrue(called[0]);
        verify(callableStatement).execute();
    }

    // --- executeThenAccept(TriConsumer<CallableStatement, OutParams, Boolean>) (L2334) ---

    @Test
    public void testExecuteThenAccept_WithTriConsumer() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        final boolean[] called = { false };
        callableQuery.executeThenAccept((stmt, outParams, isResultSet) -> called[0] = true);
        assertTrue(called[0]);
    }

    // executeThenAccept(TriConsumer) without registered outParams (L2346 pc)
    @Test
    public void testExecuteThenAccept_TriConsumer_NoOutParams() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        final boolean[] called = { false };
        callableQuery.executeThenAccept((stmt, outParams, isResultSet) -> {
            assertEquals(0, outParams.size());
            called[0] = true;
        });
        assertTrue(called[0]);
    }

    // --- executeAndGetOutParameters() (L2374) ---

    @Test
    public void testExecuteAndGetOutParameters() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        // Real drivers return -1 once results are drained; without this stub the post-execute
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        Jdbc.OutParamResult result = callableQuery.executeAndGetOutParameters();
        assertNotNull(result);
    }

    // Regression: executeAndGetOutParameters used to call JdbcUtil.getOutParameters immediately
    // after cstmt.execute(), without draining any side-effect result sets / update counts the
    // procedure may have produced. Per JDBC spec, OUT params are only guaranteed final once all
    // results are consumed â€” SQL Server and Oracle in particular returned stale values pre-fix.
    @Test
    public void testExecuteAndGetOutParameters_DrainsRemainingResultsBeforeReadingOutParams() throws SQLException {
        // Simulate procedure that produced one trailing update count before the drain finds nothing.
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getMoreResults()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(7, -1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(123);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(callableStatement);
        Jdbc.OutParamResult result = callableQuery.executeAndGetOutParameters();

        assertNotNull(result);
        assertEquals(Integer.valueOf(123), result.getOutParamValue(1));
        // The fix drains before reading OUT params: getMoreResults must be called BEFORE getInt(1).
        inOrder.verify(callableStatement).execute();
        inOrder.verify(callableStatement, org.mockito.Mockito.atLeast(1)).getMoreResults();
        inOrder.verify(callableStatement).getInt(1);
    }

    // H2 has no OUT parameters of its own: its getters read the first row of the call's open result set, so discarding
    // that result first left every OUT getter with "No data is available".
    @Test
    void executeAndGetOutParameters_h2FunctionCall_returnsOutParameter() throws SQLException {
        final org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:callable_query_h2_out_parameter");

        try (Connection conn = ds.getConnection()) {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(conn, "{? = call ABS(?)}")) {
                final Jdbc.OutParamResult result = query.registerOutParameter(1, Types.INTEGER).setInt(2, -5).executeAndGetOutParameters();

                assertEquals(Integer.valueOf(5), result.getOutParamValue(1));
                assertTrue(query.isClosed);
            }

            // A reusable query is left ready for its next execution.
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(conn, "{? = call UPPER(?)}").closeAfterExecution(false)) {
                query.registerOutParameter(1, Types.VARCHAR);

                assertEquals("A", query.setString(2, "a").executeAndGetOutParameters().getOutParamValue(1));
                assertEquals("B", query.setString(2, "b").executeAndGetOutParameters().getOutParamValue(1));
                assertEquals(List.of("C"), query.setString(2, "c").list(String.class));
            }
        }
    }

    /** A call whose first result is a result set, on a database of the given product, with an INTEGER OUT parameter. */
    private static CallableStatement outParamStatementWithResultSet(final String productName) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metadata = Mockito.mock(DatabaseMetaData.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        when(cstmt.getInt(1)).thenReturn(123);
        when(cstmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(productName);
        return cstmt;
    }

    @Test
    void executeAndGetOutParameters_h2ResultSet_readsOutParametersBeforeDiscardingResults() throws SQLException {
        for (final boolean reusable : new boolean[] { false, true }) {
            final CallableStatement cstmt = outParamStatementWithResultSet("H2");
            final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable);
            query.registerOutParameter(1, Types.INTEGER);

            assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1));

            final org.mockito.InOrder inOrder = Mockito.inOrder(cstmt);
            inOrder.verify(cstmt).execute();
            inOrder.verify(cstmt).getInt(1);
            // The results are still discarded, so that a reusable statement can be executed again.
            inOrder.verify(cstmt).getMoreResults();
            verify(cstmt).getInt(1);
            assertEquals(!reusable, query.isClosed);
            query.close();
        }
    }

    // The database of a statement never changes: a reusable query looks the product up once.
    @Test
    void executeAndGetOutParameters_reusableQuery_looksUpProductOnce() throws SQLException {
        for (final String productName : new String[] { "H2", "Oracle" }) {
            final CallableStatement cstmt = outParamStatementWithResultSet(productName);
            final DatabaseMetaData metadata = cstmt.getConnection().getMetaData();

            try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false)) {
                query.registerOutParameter(1, Types.INTEGER);

                assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1), productName);
                assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1), productName);
            }

            verify(metadata).getDatabaseProductName();
            verify(cstmt, times(2)).getInt(1);
        }
    }

    @Test
    void executeAndGetOutParameters_otherDatabaseWithResultSet_discardsResultsBeforeReadingOutParameters() throws SQLException {
        final CallableStatement cstmt = outParamStatementWithResultSet("Microsoft SQL Server");
        final CallableQuery query = new CallableQuery(cstmt);
        query.registerOutParameter(1, Types.INTEGER);

        assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1));

        final org.mockito.InOrder inOrder = Mockito.inOrder(cstmt);
        inOrder.verify(cstmt).getMoreResults();
        inOrder.verify(cstmt).getInt(1);
    }

    // The product lookup is an optional probe after the procedure has executed: its failure must not fail the call.
    @Test
    void executeAndGetOutParameters_failedProductLookup_discardsResultsBeforeReadingOutParameters() throws SQLException {
        for (final Throwable lookupFailure : detectionFailures()) {
            final CallableStatement cstmt = outParamStatementWithResultSet("H2");
            when(cstmt.getConnection()).thenAnswer(inv -> {
                throw lookupFailure;
            });
            final CallableQuery query = new CallableQuery(cstmt);
            query.registerOutParameter(1, Types.INTEGER);

            assertEquals(Integer.valueOf(123), query.executeAndGetOutParameters().getOutParamValue(1), lookupFailure.toString());

            final org.mockito.InOrder inOrder = Mockito.inOrder(cstmt);
            inOrder.verify(cstmt).getMoreResults();
            inOrder.verify(cstmt).getInt(1);
        }
    }

    // Without a result set or a registered OUT parameter there is nothing H2 could serve: the product is not looked up.
    @Test
    void executeAndGetOutParameters_noResultSetOrNoOutParameter_skipsProductLookup() throws SQLException {
        final CallableStatement updateOnly = outParamStatementWithResultSet("H2");
        when(updateOnly.execute()).thenReturn(false);
        final CallableQuery updateQuery = new CallableQuery(updateOnly);
        updateQuery.registerOutParameter(1, Types.INTEGER);

        assertEquals(Integer.valueOf(123), updateQuery.executeAndGetOutParameters().getOutParamValue(1));
        verify(updateOnly, never()).getConnection();

        final CallableStatement noOutParameter = outParamStatementWithResultSet("H2");

        assertTrue(new CallableQuery(noOutParameter).executeAndGetOutParameters().getOutParamValues().isEmpty());
        verify(noOutParameter, never()).getConnection();
        verify(noOutParameter).getMoreResults();
    }

    // A reusable statement must not keep the results of a call whose OUT parameters could not be read.
    @Test
    void executeAndGetOutParameters_h2OutParameterReadFails_discardsResultsOfReusableStatement() throws SQLException {
        final SQLException readFailure = new SQLException("No data is available");
        final CallableStatement cstmt = outParamStatementWithResultSet("H2");
        when(cstmt.getInt(1)).thenThrow(readFailure);
        final CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false);
        query.registerOutParameter(1, Types.INTEGER);

        assertSame(readFailure, assertThrows(SQLException.class, query::executeAndGetOutParameters));
        verify(cstmt).getMoreResults();
        assertFalse(query.isClosed);
        query.close();
    }

    // ============================================================================
    // Streaming detection failure handling
    // ============================================================================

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

    /** An update count makes a drain necessary before reading the INTEGER OUT parameter. */
    private static CallableStatement outParamStatementWithFailingDetection(final Throwable detectionFailure) throws SQLException {
        final CallableStatement cstmt = Mockito.mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(false);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(1, -1);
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

    // ============================================================================
    // MySQL Connector/J streaming execution and result draining
    // ============================================================================

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void booleanExecuteDoesNotAdvancePastTheEndOfStreamingResults(final boolean direct) throws Exception {
        final Fixture fixture = new Fixture(true);
        when(fixture.callable.getUpdateCount()).thenReturn(-1);

        if (direct) {
            when(fixture.connection.prepareStatement("CALL empty()")).thenReturn(fixture.callable);
            assertFalse(JdbcUtil.execute(fixture.connection, "CALL empty()"));
        } else {
            assertFalse(new CallableQuery(fixture.callable).execute());
        }

        verify(fixture.callable, never()).getResultSet();
        verify(fixture.callable, never()).getMoreResults();
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @CsvSource({ "false,true", "false,false", "true,true", "true,false" })
    void booleanExecuteDrainsStreamingRowsBeforeClosingTheStatement(final boolean direct, final boolean startsWithRows) throws Exception {
        final Fixture fixture = new Fixture(true, 2, 3);
        if (startsWithRows) {
            fixture.startWithFirstResult();
        }

        if (direct) {
            when(fixture.connection.prepareStatement("CALL get_items()")).thenReturn(fixture.callable);
            assertEquals(startsWithRows, JdbcUtil.execute(fixture.connection, "CALL get_items()"));
        } else {
            assertEquals(startsWithRows, new CallableQuery(fixture.callable).execute());
        }

        assertEquals(2, fixture.cursors.get(0).position);
        assertEquals(3, fixture.cursors.get(1).position);
        fixture.assertExhausted();
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void booleanExecuteReportsAStreamingProcedureFailureDuringAutomaticClose(final boolean startsWithRows) throws Exception {
        final Fixture fixture = new Fixture(true, 2, 3);
        if (startsWithRows) {
            fixture.startWithFirstResult();
        }
        final SQLException failure = new SQLException("later result failed", "45000");
        fixture.cursors.get(1).eofFailure = failure;

        assertSame(failure, assertThrows(SQLException.class, new CallableQuery(fixture.callable)::execute));
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void booleanExecuteLeavesStreamingRowsForTheOwnerOfAnOpenStatement(final boolean borrowed) throws Exception {
        final Fixture fixture = new Fixture(true, 2, 3);
        fixture.startWithFirstResult();
        try (PreparedQuery query = borrowed ? PreparedQuery.borrow(fixture.callable) : new PreparedQuery(fixture.callable).closeAfterExecution(false)) {
            assertTrue(query.execute());
            verify(fixture.callable, never()).getResultSet();
            verify(fixture.callable, never()).getMoreResults();
            assertEquals(0, fixture.cursors.get(0).position);
            JdbcUtil.iterateAllResultSets(fixture.callable, true).closeResource();
            fixture.assertExhausted();
        }
        verify(fixture.callable, times(borrowed ? 0 : 1)).close();
    }

    @ParameterizedTest
    @CsvSource({ "true,true", "true,false", "false,true", "false,false" })
    void failedExecutionLoggingReleasesUnclaimedProcedureResults(final boolean streaming, final boolean startsWithRows) throws Exception {
        final Fixture fixture = new Fixture(streaming, 2, 3);
        if (startsWithRows) {
            fixture.startWithFirstResult();
        }
        final AssertionError failure = new AssertionError("SQL log handler");
        final var previousHandler = JdbcUtil.getSqlLogHandler();

        try (CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false)) {
            try {
                JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    throw failure;
                });
                assertSame(failure, assertThrows(AssertionError.class, () -> query.streamAllResultSets(rs -> 1).toList()));
            } finally {
                JdbcUtilTestSupport.restoreSqlLogHandler(previousHandler);
            }

            assertEquals(0, failure.getSuppressed().length);
            fixture.assertExhausted();
            verify(fixture.callable, never()).close();
            fixture.reset(1);
            assertEquals(List.of(1), query.queryAllResultSets(rs -> read(rs, true)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedExecutionLoggingKeepsTheLaterProcedureFailure(final boolean streaming) throws Exception {
        final Fixture fixture = new Fixture(streaming, 2, 3);
        final SQLException drain = new SQLException("procedure failed");
        failDrainPastFirstResult(fixture, drain);
        final AssertionError failure = new AssertionError("SQL log handler");
        final var previousHandler = JdbcUtil.getSqlLogHandler();

        try (CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false)) {
            try {
                JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    throw failure;
                });
                assertSame(failure, assertThrows(AssertionError.class, query::exists));
            } finally {
                JdbcUtilTestSupport.restoreSqlLogHandler(previousHandler);
            }
            assertTrue(hasSuppressed(failure, drain));
            verify(fixture.callable, never()).close();
        }
    }

    // These executions used to run the statement as if it were closed afterwards: a reusable query whose SQL log handler failed
    // after a successful execution kept the procedure's buffered results pending on the statement.
    @ParameterizedTest(name = "{0}, streaming={1}, startsWithRows={2}")
    @CsvSource({ "apply,true,true", "apply,true,false", "apply,false,true", "apply,false,false", "accept,true,true", "accept,true,false", "accept,false,true",
            "accept,false,false", "outParameters,true,true", "outParameters,true,false", "outParameters,false,true", "outParameters,false,false" })
    void failedExecutionLoggingReleasesTheResultsOfAReusableExecution(final String operation, final boolean streaming, final boolean startsWithRows)
            throws Exception {
        final Fixture fixture = new Fixture(streaming, 2, 3);
        if (startsWithRows) {
            fixture.startWithFirstResult();
        }
        final AssertionError failure = new AssertionError("SQL log handler");
        final var previousHandler = JdbcUtil.getSqlLogHandler();
        final java.util.concurrent.atomic.AtomicBoolean callbackInvoked = new java.util.concurrent.atomic.AtomicBoolean();

        try (CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false)) {
            try {
                JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    throw failure;
                });
                assertSame(failure, assertThrows(AssertionError.class, () -> {
                    switch (operation) {
                        case "apply" -> query.executeThenApply((stmt, outParams, isResultSet) -> callbackInvoked.getAndSet(true));
                        case "accept" -> query.executeThenAccept((stmt, outParams, isResultSet) -> callbackInvoked.set(true));
                        case "outParameters" -> query.executeAndGetOutParameters();
                        default -> throw new IllegalArgumentException(operation);
                    }
                }));
            } finally {
                JdbcUtilTestSupport.restoreSqlLogHandler(previousHandler);
            }

            assertFalse(callbackInvoked.get(), "the callback never sees a statement whose execution failed");
            assertEquals(0, failure.getSuppressed().length);
            fixture.assertExhausted();
            verify(fixture.callable, never()).close();
            fixture.reset(1);
            assertEquals(List.of(1), query.queryAllResultSets(rs -> read(rs, true)));
        }
    }

    @ParameterizedTest(name = "labels={0}, fullRead={1}, streaming={2}")
    @CsvSource({ "false,false,true", "false,true,true", "true,false,true", "true,true,true", "false,false,false", "false,true,false", "true,false,false",
            "true,true,false" })
    void extractsOnlyTheFirstResultAndReleasesTheRemainingResults(final boolean labels, final boolean fullRead, final boolean streaming) throws Exception {
        final Fixture fixture = new Fixture(streaming, 4, 3);
        fixture.startWithFirstResult();
        final CallableQuery query = new CallableQuery(fixture.callable);

        final Tuple2<Integer, Jdbc.OutParamResult> result = extract(query, labels, rs -> {
            assertEquals(0, fixture.cursors.get(0).position, "The first result must reach the extractor unread");
            assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
            return read(rs, fullRead);
        });

        assertEquals(fullRead ? 4 : 1, result._1.intValue());
        assertNotNull(result._2);
        assertEquals(streaming || fullRead ? 4 : 1, fixture.cursors.get(0).position);
        assertEquals(streaming ? 3 : 0, fixture.cursors.get(1).position, "Buffered trailing results need closing, not row reads");
        assertEquals(!streaming, fixture.cursors.get(0).result.isClosed());
        assertTrue(fixture.cursors.get(1).result.isClosed());
        fixture.assertExhausted();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection, "Restore the original statement setting on query close");
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "labels={0}, resultCount={1}")
    @CsvSource({ "false,0", "true,0", "false,1", "true,1", "false,3", "true,3" })
    void handlesNoOneOrSeveralResultsInterleavedWithUpdateCounts(final boolean labels, final int resultCount) throws Exception {
        final int[] rowCounts = new int[resultCount];
        java.util.Arrays.fill(rowCounts, 2);
        final Fixture fixture = new Fixture(true, rowCounts);
        final CallableQuery query = new CallableQuery(fixture.callable);

        final Tuple2<Integer, Jdbc.OutParamResult> result = extract(query, labels, rs -> read(rs, false));

        if (resultCount == 0) {
            assertNull(result._1);
        } else {
            assertEquals(1, result._1.intValue());
            assertTrue(fixture.cursors.get(resultCount - 1).result.isClosed());
        }
        assertNotNull(result._2);
        for (final Cursor cursor : fixture.cursors) {
            assertEquals(2, cursor.position);
        }
        fixture.assertExhausted();
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "labels={0}, failureResult={1}")
    @CsvSource({ "false,0", "true,0", "false,1", "true,1" })
    void propagatesAProcedureErrorAtTheFirstOrLaterResultEnd(final boolean labels, final int failureResult) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException failure = new SQLException("procedure failed at EOF", "45000");
        fixture.cursors.get(failureResult).eofFailure = failure;
        final CallableQuery query = new CallableQuery(fixture.callable);

        assertSame(failure, assertThrows(SQLException.class, () -> extract(query, labels, rs -> read(rs, false))));
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "labels={0}, failureResult={1}")
    @CsvSource({ "false,0", "true,0", "false,1", "true,1" })
    void keepsExtractorFailurePrimaryAndSuppressesTheDrainError(final boolean labels, final int failureResult) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException drainFailure = new SQLException("procedure failed while cleaning up", "45000");
        fixture.cursors.get(failureResult).eofFailure = drainFailure;
        final IllegalStateException extractionFailure = new IllegalStateException("extractor failed");
        final CallableQuery query = new CallableQuery(fixture.callable);

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> extract(query, labels, rs -> {
            assertTrue(rs.next());
            throw extractionFailure;
        }));

        assertSame(extractionFailure, thrown);
        assertTrue(hasSuppressed(thrown, drainFailure), "Preserve the SQL drain failure in the primary exception's suppressed chain");
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void extractorFailureStillDrainsAllRemainingStreamingRows(final boolean labels) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final IllegalStateException failure = new IllegalStateException("extractor failed");
        final CallableQuery query = new CallableQuery(fixture.callable);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> extract(query, labels, rs -> {
            assertTrue(rs.next());
            throw failure;
        })));

        assertEquals(0, failure.getSuppressed().length);
        assertEquals(3, fixture.cursors.get(0).position);
        assertEquals(2, fixture.cursors.get(1).position);
        assertTrue(fixture.cursors.get(1).result.isClosed());
        fixture.assertExhausted();
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void skipsAnInitialNullResultClaimBeforeExtractingAndReadingBufferedOutParameters(final boolean labels) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet resultSet = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(null, resultSet);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getMoreResults()).thenReturn(true, false);
        when(statement.getInt(1)).thenReturn(42);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("value");
        final CallableQuery query = new CallableQuery(statement).registerOutParameter(1, Types.INTEGER);

        final Tuple2<Integer, Jdbc.OutParamResult> result = extract(query, labels, rs -> read(rs, true));

        assertEquals(1, result._1.intValue());
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
        final org.mockito.InOrder order = org.mockito.Mockito.inOrder(statement, resultSet);
        order.verify(statement).execute();
        order.verify(statement).getResultSet();
        order.verify(statement).getMoreResults();
        order.verify(statement).getResultSet();
        order.verify(resultSet).close();
        order.verify(statement).getMoreResults();
        order.verify(statement).getInt(1);
        order.verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void drainsBeforeReusingTheQueryAndRestoresFetchDirectionOnExplicitClose(final boolean labels) throws Exception {
        final Fixture fixture = new Fixture(true, 2, 3);
        final CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false);
        try {
            assertEquals(1, extract(query, labels, rs -> read(rs, false))._1.intValue());
            fixture.assertExhausted();
            verify(fixture.callable, never()).close();
            assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);

            fixture.reset(4);
            assertEquals(4, extract(query, labels, rs -> read(rs, true))._1.intValue());
            fixture.assertExhausted();
            verify(fixture.callable, never()).close();
        } finally {
            query.close();
        }

        verify(fixture.callable, times(2)).execute();
        verify(fixture.callable).close();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void preservesAnExplicitFetchDirection(final boolean labels) throws Exception {
        final Fixture fixture = new Fixture(true, 2);
        final CallableQuery query = new CallableQuery(fixture.callable).setFetchDirection(FetchDirection.REVERSE);

        assertEquals(1, extract(query, labels, rs -> {
            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            return read(rs, false);
        })._1.intValue());

        verify(fixture.callable, never()).setFetchDirection(ResultSet.FETCH_FORWARD);
        fixture.assertExhausted();
    }

    // listAndGetOutParameters used to close the first driver result itself before advancing, which Connector/J
    // rejects while a later result streams (the list call failed), and skipped the drain after a mapper failure.
    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3 })
    void listAndGetOutParameters_streamingMultipleResults_listsTheFirstAndReleasesTheRest(final int variant) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final CallableQuery query = new CallableQuery(fixture.callable);

        final Tuple2<List<Integer>, Jdbc.OutParamResult> result = list(query, variant, rs -> 1);

        assertEquals(List.of(1, 1, 1), result._1);
        assertNotNull(result._2);
        assertEquals(3, fixture.cursors.get(0).position);
        assertEquals(2, fixture.cursors.get(1).position);
        assertTrue(fixture.cursors.get(1).result.isClosed());
        fixture.assertExhausted();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3 })
    void listAndGetOutParameters_streamingMapperFailure_stillDrainsAllRemainingResults(final int variant) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final IllegalStateException failure = new IllegalStateException("mapper failed");
        final CallableQuery query = new CallableQuery(fixture.callable);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> list(query, variant, rs -> {
            throw failure;
        })));

        assertEquals(0, failure.getSuppressed().length);
        assertEquals(3, fixture.cursors.get(0).position);
        assertEquals(2, fixture.cursors.get(1).position);
        fixture.assertExhausted();
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3 })
    void listAndGetOutParameters_streamingProcedureErrorAtLaterResult_propagates(final int variant) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException failure = new SQLException("procedure failed at EOF", "45000");
        fixture.cursors.get(1).eofFailure = failure;
        final CallableQuery query = new CallableQuery(fixture.callable);

        assertSame(failure, assertThrows(SQLException.class, () -> list(query, variant, rs -> 1)));
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3 })
    void inheritedSingleResultMethods_streamingMultipleResults_drainRemainingResultsWithoutCJException(final int variant) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final CallableQuery query = new CallableQuery(fixture.callable);

        switch (variant) {
            case 0 -> assertEquals(List.of(1, 1, 1), query.list(rs -> 1));
            case 1 -> assertEquals(Integer.valueOf(1), query.query(rs -> read(rs, false)));
            case 2 -> assertEquals(Integer.valueOf(1), query.findFirst(rs -> 1).orElse(null));
            default -> assertTrue(query.exists());
        }

        assertEquals(3, fixture.cursors.get(0).position);
        assertEquals(2, fixture.cursors.get(1).position);
        assertTrue(fixture.cursors.get(1).result.isClosed());
        fixture.assertExhausted();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5 })
    void inheritedSingleResultMethods_streamingProcedureErrorAtLaterResult_propagates(final int variant) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException failure = new SQLException("procedure failed at EOF", "45000");
        fixture.cursors.get(1).eofFailure = failure;
        final CallableQuery query = new CallableQuery(fixture.callable);

        if (variant <= 1) {
            assertSame(failure, assertThrows(SQLException.class, () -> {
                if (variant == 0) {
                    query.list(rs -> 1);
                } else {
                    query.query(rs -> read(rs, false));
                }
            }));
        } else {
            // The inherited stream(...) overloads used to close the first result quietly: the error was only logged and
            // the stream looked successful.
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
                switch (variant) {
                    case 2 -> query.stream(rs -> 1).toList();
                    case 3 -> query.stream((rs, labels) -> 1).toList();
                    case 4 -> query.stream(rs -> true, rs -> 1).toList();
                    default -> query.stream((rs, labels) -> true, (rs, labels) -> 1).toList();
                }
            });
            assertSame(failure, thrown.getCause());
        }
        // Every close handler still runs: the query (and a data-source query's connection) is released.
        assertTrue(query.isClosed);
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "partial={0}")
    @ValueSource(booleans = { false, true })
    void stream_streamingProcedureErrorAtLaterResult_propagatesOnEarlyClose(final boolean partial) throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException failure = new SQLException("procedure failed at EOF", "45000");
        fixture.cursors.get(1).eofFailure = failure;
        final CallableQuery query = new CallableQuery(fixture.callable);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
            try (com.landawn.abacus.util.stream.Stream<Integer> stream = query.stream(rs -> 1)) {
                // Closing a partially read stream reads the rest of the streamed results, meeting the error.
                assertEquals(1, partial ? stream.first().orElseThrow().intValue() : stream.limit(1).count());
            }
        });
        assertSame(failure, thrown.getCause());
        assertTrue(query.isClosed);
        verify(fixture.callable).close();
    }

    @org.junit.jupiter.api.Test
    void stream_streamingProcedureErrorAtLaterResult_staysSuppressedUnderTraversalFailure() throws Exception {
        final Fixture fixture = new Fixture(true, 3, 2);
        final SQLException failure = new SQLException("procedure failed at EOF", "45000");
        fixture.cursors.get(1).eofFailure = failure;
        final CallableQuery query = new CallableQuery(fixture.callable);
        final IllegalStateException mapperFailure = new IllegalStateException("mapper failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> query.stream(rs -> {
            throw mapperFailure;
        }).toList());
        assertSame(mapperFailure, thrown);
        assertTrue(hasSuppressed(thrown, failure));
        assertTrue(query.isClosed);
        verify(fixture.callable).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void inheritedSingleResultMethods_reusableQuery_drainsTrailingResultsBeforeReuse(final boolean streaming) throws Exception {
        final Fixture fixture = new Fixture(streaming, 2, 3);
        final CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false);
        try {
            assertEquals(List.of(1, 1), query.list(rs -> 1));
            fixture.assertExhausted();
            assertTrue(fixture.cursors.get(1).result.isClosed());
            verify(fixture.callable, never()).close();

            fixture.reset(4);
            assertEquals(List.of(2, 2, 2, 2), query.list(rs -> 2));
            fixture.assertExhausted();
            verify(fixture.callable, never()).close();
        } finally {
            query.close();
        }

        verify(fixture.callable, times(2)).execute();
        verify(fixture.callable).close();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
    }

    // A reusable (closeAfterExecution(false)) query reads the statement's remaining results when its first result is closed.
    // An error met there (a procedure raising after its first SELECT) failed list(...) but was only logged by stream(...).
    @org.junit.jupiter.api.Test
    void reusableQuery_streamThrowsErrorMetWhileDrainingRemainingResults() throws Exception {
        // One fixture per call: execute() does not recreate the results a previous call consumed, so a second call on the same
        // fixture would fail at execution instead of in the drain.
        final Fixture listFixture = new Fixture(false, 3, 2);
        final SQLException listFailure = new SQLException("procedure failed after its first result", "45000");
        failDrainPastFirstResult(listFixture, listFailure);
        final CallableQuery listQuery = new CallableQuery(listFixture.callable).closeAfterExecution(false);
        final java.util.concurrent.atomic.AtomicInteger listedRows = new java.util.concurrent.atomic.AtomicInteger();

        try {
            final Exception thrown = assertThrows(Exception.class, () -> listQuery.list(rs -> listedRows.incrementAndGet()));
            assertSame(listFailure, rootCause(thrown));
            assertEquals(3, listedRows.get(), "every row of the first result is mapped before the drain fails");
        } finally {
            listQuery.close();
        }

        final Fixture streamFixture = new Fixture(false, 3, 2);
        final SQLException streamFailure = new SQLException("procedure failed after its first result", "45000");
        failDrainPastFirstResult(streamFixture, streamFailure);
        final CallableQuery streamQuery = new CallableQuery(streamFixture.callable).closeAfterExecution(false);
        final java.util.concurrent.atomic.AtomicInteger streamedRows = new java.util.concurrent.atomic.AtomicInteger();

        try {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> streamQuery.stream(rs -> streamedRows.incrementAndGet()).toList());
            // The drain failure itself, not one met while executing or suppressed on another failure.
            assertSame(streamFailure, thrown.getCause());
            assertEquals(3, streamedRows.get(), "every row of the first result is mapped before the drain fails");
            assertEquals(3, streamFixture.cursors.get(0).position);
        } finally {
            streamQuery.close();
        }
    }

    // The OUT-parameter drain after the second/third extracted result uses the iterator's own streaming decision. It detected
    // streaming again from the statement, and a second detection can disagree with the iterator's (a transient
    // getConnection() failure reads as "not streaming"): the statement was then advanced again past its end, and in the
    // opposite case the remaining results were never read. Every streamed result is read to its end, none is closed while a
    // later one streams (the fixture throws a CJException then), and the iterator's close drains the trailing results once.
    @ParameterizedTest(name = "extracted={0}")
    @ValueSource(ints = { 2, 3 })
    void queryNResultSetsAndGetOutParameters_streaming_drainsTrailingResultsOnceByTheIteratorsDecision(final int extracted) throws Exception {
        final Fixture fixture = new Fixture(true, 2, 3, 2, 4);
        // Only the iterator's detection may read the connection: a second detection fails, as a transient failure would.
        when(fixture.callable.getConnection()).thenReturn(fixture.connection).thenThrow(new SQLException("transient getConnection() failure"));
        final java.util.concurrent.atomic.AtomicInteger advancesPastTheEnd = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            if (fixture.driver.getResultSet() == null && fixture.driver.getUpdateCount() == -1) {
                advancesPastTheEnd.incrementAndGet();
            }

            return fixture.driver.getMoreResults();
        }).when(fixture.callable).getMoreResults();
        final CallableQuery query = new CallableQuery(fixture.callable);

        if (extracted == 2) {
            final com.landawn.abacus.util.Tuple.Tuple3<Integer, Integer, Jdbc.OutParamResult> result = query
                    .query2ResultSetsAndGetOutParameters((rs, labels) -> read(rs, false), (rs, labels) -> read(rs, true));
            assertEquals(1, result._1.intValue());
            assertEquals(3, result._2.intValue());
            assertNotNull(result._3);
        } else {
            final com.landawn.abacus.util.Tuple.Tuple4<Integer, Integer, Integer, Jdbc.OutParamResult> result = query
                    .query3ResultSetsAndGetOutParameters((rs, labels) -> read(rs, false), (rs, labels) -> read(rs, true), (rs, labels) -> read(rs, false));
            assertEquals(1, result._1.intValue());
            assertEquals(3, result._2.intValue());
            assertEquals(1, result._3.intValue());
            assertNotNull(result._4);
        }

        assertEquals(List.of(2, 3, 2, 4), fixture.cursors.stream().map(cursor -> cursor.position).toList());
        for (final Cursor cursor : fixture.cursors) {
            assertTrue(cursor.eof, "every streamed result is read to its end");
        }
        assertTrue(fixture.cursors.get(3).result.isClosed(), "the last streamed result is closed once nothing streams");
        fixture.assertExhausted();
        assertEquals(0, advancesPastTheEnd.get(), "the drained statement must not be advanced again (discardRemainingResults(cstmt, false))");
        verify(fixture.callable).close();
    }

    private static Throwable rootCause(final Throwable thrown) {
        Throwable t = thrown;

        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }

        return t;
    }

    // Closed before its rows are all read, the stream of a reusable query still drains the remaining results, and the
    // failure met there is thrown from the close (a short-circuiting terminal operation, or an explicit close).
    @org.junit.jupiter.api.Test
    void reusableQuery_streamClosedEarlyThrowsErrorMetWhileDrainingRemainingResults() throws Exception {
        for (final boolean explicitClose : new boolean[] { false, true }) {
            final Fixture fixture = new Fixture(false, 3, 2);
            final SQLException failure = new SQLException("procedure failed after its first result", "45000");
            failDrainPastFirstResult(fixture, failure);
            final CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false);

            try {
                if (explicitClose) {
                    final com.landawn.abacus.util.stream.Stream<Integer> stream = query.stream(rs -> 1);
                    assertEquals(Integer.valueOf(1), stream.iterator().next());
                    assertTrue(hasCause(assertThrows(UncheckedSQLException.class, stream::close), failure));
                } else {
                    assertTrue(hasCause(assertThrows(UncheckedSQLException.class, () -> query.stream(rs -> 1).limit(1).toList()), failure));
                }
            } finally {
                query.close();
            }
        }
    }

    // A failure of the traversal (the row mapper) stays primary; the drain failure met while closing is attached to it.
    @org.junit.jupiter.api.Test
    void reusableQuery_streamTraversalFailureStaysPrimaryOverDrainFailure() throws Exception {
        final Fixture fixture = new Fixture(false, 3, 2);
        final SQLException failure = new SQLException("procedure failed after its first result", "45000");
        failDrainPastFirstResult(fixture, failure);
        final IllegalStateException mapperFailure = new IllegalStateException("mapper failed");
        final CallableQuery query = new CallableQuery(fixture.callable).closeAfterExecution(false);

        try {
            final java.util.concurrent.atomic.AtomicInteger rows = new java.util.concurrent.atomic.AtomicInteger();
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> query.stream(rs -> {
                if (rows.incrementAndGet() == 2) {
                    throw mapperFailure;
                }

                return 1;
            }).toList());

            assertSame(mapperFailure, thrown);
            assertTrue(hasSuppressed(thrown, failure), "the drain failure must be suppressed on the traversal failure");
        } finally {
            query.close();
        }
    }

    // The driver-default fetch direction is recorded only once FETCH_FORWARD is accepted: recorded before, close replayed a
    // setter the driver had rejected (and logged its failure).
    @org.junit.jupiter.api.Test
    void rejectedForwardFetchDirectionIsNotReplayedOnClose() throws Exception {
        final Fixture fixture = new Fixture(false, 1);
        final SQLException rejected = new SQLException("fetch direction not supported");
        doAnswer(invocation -> {
            final int direction = invocation.getArgument(0);

            if (direction == ResultSet.FETCH_FORWARD) {
                throw rejected;
            }

            fixture.fetchDirection = direction;
            return null;
        }).when(fixture.callable).setFetchDirection(anyInt());
        final CallableQuery query = new CallableQuery(fixture.callable);

        assertTrue(hasCause(assertThrows(Exception.class, () -> query.list(rs -> 1)), rejected));
        query.close();

        verify(fixture.callable, never()).setFetchDirection(ResultSet.FETCH_REVERSE);
    }

    @ParameterizedTest(name = "labels={0}")
    @ValueSource(booleans = { false, true })
    void queryAllResultSetsAndGetOutParameters_streamingEarlyExit_drainsUnreadRowsAndRestoresFetchDirection(final boolean labels) throws Exception {
        final Fixture fixture = new Fixture(true, 4, 3, 2);
        final CallableQuery query = new CallableQuery(fixture.callable);

        final Tuple2<List<Integer>, Jdbc.OutParamResult> result = extractAll(query, labels, rs -> {
            assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
            return read(rs, false);
        });

        assertEquals(List.of(1, 1, 1), result._1);
        assertNotNull(result._2);
        assertEquals(List.of(4, 3, 2), fixture.cursors.stream().map(cursor -> cursor.position).toList());
        for (final Cursor cursor : fixture.cursors) {
            assertTrue(cursor.eof, "every streamed result must be drained to EOF after early extractor exit");
        }
        assertTrue(fixture.cursors.get(2).result.isClosed());
        fixture.assertExhausted();
        assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection, "Restore original fetch direction on query close");
        verify(fixture.callable).close();
    }

    @ParameterizedTest(name = "labels={0}")
    @ValueSource(booleans = { false, true })
    void queryAllResultSetsAndGetOutParameters_streamingExtractorFailure_drainsRemainingAndSuppressesCleanupError(final boolean labels) throws Exception {
        // Case 1: Extractor fails on result 2 -> remaining rows of result 2 and all of result 3 are still drained cleanly.
        {
            final Fixture fixture = new Fixture(true, 4, 3, 2);
            final IllegalStateException failure = new IllegalStateException("extractor failed on result 2");
            final java.util.concurrent.atomic.AtomicInteger resultIndex = new java.util.concurrent.atomic.AtomicInteger();
            final CallableQuery query = new CallableQuery(fixture.callable);

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> extractAll(query, labels, rs -> {
                if (resultIndex.incrementAndGet() == 2) {
                    assertTrue(rs.next());
                    throw failure;
                }
                return read(rs, false);
            }));

            assertSame(failure, thrown);
            assertEquals(0, thrown.getSuppressed().length);
            assertEquals(List.of(4, 3, 2), fixture.cursors.stream().map(cursor -> cursor.position).toList());
            assertTrue(fixture.cursors.get(2).result.isClosed());
            fixture.assertExhausted();
            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            verify(fixture.callable).close();
        }

        // Case 2: Extractor fails on result 1 and draining result 3 fails -> extractor failure stays primary with drain failure suppressed.
        {
            final Fixture fixture = new Fixture(true, 3, 2, 2);
            final SQLException drainFailure = new SQLException("procedure failed while draining trailing result", "45000");
            fixture.cursors.get(2).eofFailure = drainFailure;
            final IllegalStateException extractionFailure = new IllegalStateException("extractor failed on result 1");
            final CallableQuery query = new CallableQuery(fixture.callable);

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> extractAll(query, labels, rs -> {
                assertTrue(rs.next());
                throw extractionFailure;
            }));

            assertSame(extractionFailure, thrown);
            assertTrue(hasSuppressed(thrown, drainFailure), "Preserve the streaming drain failure in the primary exception's suppressed chain");
            assertEquals(List.of(3, 2, 2), fixture.cursors.stream().map(cursor -> cursor.position).toList());
            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            verify(fixture.callable).close();
        }
    }

    @ParameterizedTest(name = "variant={0}")
    @ValueSource(ints = { 0, 1, 2, 3 })
    void listAllResultSetsAndGetOutParameters_streaming_listsAllAndSuppressesDrainFailureOnMapperFailure(final int variant) throws Exception {
        // Case 1: Lists all streamed results and drains/restores cleanly.
        {
            final Fixture fixture = new Fixture(true, 3, 2, 1);
            final CallableQuery query = new CallableQuery(fixture.callable);

            final Tuple2<List<List<Integer>>, Jdbc.OutParamResult> result = listAll(query, variant, rs -> {
                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                return 1;
            });

            assertEquals(List.of(List.of(1, 1, 1), List.of(1, 1), List.of(1)), result._1);
            assertNotNull(result._2);
            assertEquals(List.of(3, 2, 1), fixture.cursors.stream().map(cursor -> cursor.position).toList());
            assertTrue(fixture.cursors.get(2).result.isClosed());
            fixture.assertExhausted();
            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            verify(fixture.callable).close();
        }

        // Case 2: Mapper fails on result 1 and draining result 2 raises SQLException -> mapper failure stays primary with drain failure suppressed.
        {
            final Fixture fixture = new Fixture(true, 3, 2);
            final SQLException drainFailure = new SQLException("procedure failed at later result EOF", "45000");
            fixture.cursors.get(1).eofFailure = drainFailure;
            final IllegalStateException mapperFailure = new IllegalStateException("mapper failed");
            final CallableQuery query = new CallableQuery(fixture.callable);

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> listAll(query, variant, rs -> {
                throw mapperFailure;
            }));

            assertSame(mapperFailure, thrown);
            assertTrue(hasSuppressed(thrown, drainFailure));
            assertEquals(List.of(3, 2), fixture.cursors.stream().map(cursor -> cursor.position).toList());
            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            verify(fixture.callable).close();
        }
    }

    @ParameterizedTest(name = "mode={0}")
    @ValueSource(ints = { 0, 1, 2 })
    void queryAllAndNResultSetsAndGetOutParameters_setsRestoresAndPreservesFetchDirection(final int mode) throws Exception {
        // Implicit FETCH_FORWARD setup during execution and restore to FETCH_REVERSE on close.
        {
            final Fixture fixture = new Fixture(false, 2, 2, 2);
            final CallableQuery query = new CallableQuery(fixture.callable);

            switch (mode) {
                case 0 -> {
                    final Tuple2<List<Integer>, Jdbc.OutParamResult> res = query.queryAllResultSetsAndGetOutParameters((rs, labels) -> {
                        assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                        return read(rs, true);
                    });
                    assertEquals(List.of(2, 2, 2), res._1);
                }
                case 1 -> {
                    final com.landawn.abacus.util.Tuple.Tuple3<Integer, Integer, Jdbc.OutParamResult> res = query
                            .query2ResultSetsAndGetOutParameters((rs, labels) -> {
                                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                                return read(rs, true);
                            }, (rs, labels) -> {
                                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                                return read(rs, true);
                            });
                    assertEquals(Integer.valueOf(2), res._1);
                    assertEquals(Integer.valueOf(2), res._2);
                }
                default -> {
                    final com.landawn.abacus.util.Tuple.Tuple4<Integer, Integer, Integer, Jdbc.OutParamResult> res = query
                            .query3ResultSetsAndGetOutParameters((rs, labels) -> {
                                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                                return read(rs, true);
                            }, (rs, labels) -> {
                                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                                return read(rs, true);
                            }, (rs, labels) -> {
                                assertEquals(ResultSet.FETCH_FORWARD, fixture.fetchDirection);
                                return read(rs, true);
                            });
                    assertEquals(Integer.valueOf(2), res._1);
                    assertEquals(Integer.valueOf(2), res._2);
                    assertEquals(Integer.valueOf(2), res._3);
                }
            }

            assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
            verify(fixture.callable).close();
        }

        // Explicit fetch direction is preserved without requesting FETCH_FORWARD.
        {
            final Fixture fixture = new Fixture(false, 2, 2, 2);
            final CallableQuery query = new CallableQuery(fixture.callable).setFetchDirection(FetchDirection.REVERSE);

            switch (mode) {
                case 0 -> query.queryAllResultSetsAndGetOutParameters((rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                });
                case 1 -> query.query2ResultSetsAndGetOutParameters((rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                }, (rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                });
                default -> query.query3ResultSetsAndGetOutParameters((rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                }, (rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                }, (rs, labels) -> {
                    assertEquals(ResultSet.FETCH_REVERSE, fixture.fetchDirection);
                    return read(rs, true);
                });
            }

            verify(fixture.callable, never()).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(fixture.callable).close();
        }
    }

    @ParameterizedTest(name = "mode={0}")
    @ValueSource(ints = { 0, 1, 2 })
    void queryAllAndNResultSetsAndGetOutParameters_advancePastNullResultSetSkipsFalseResultClaim(final int mode) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rs1 = mockSingleRowResultSet();
        final ResultSet rs2 = mockSingleRowResultSet();
        final ResultSet rs3 = mode == 2 ? mockSingleRowResultSet() : null;

        when(statement.execute()).thenReturn(true);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getInt(1)).thenReturn(42);
        if (mode == 2) {
            when(statement.getResultSet()).thenReturn(null, rs1, rs2, rs3);
            when(statement.getMoreResults()).thenReturn(true, false);
            when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true, false);
        } else {
            when(statement.getResultSet()).thenReturn(null, rs1, rs2);
            when(statement.getMoreResults()).thenReturn(true, false);
            when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        }

        final CallableQuery query = new CallableQuery(statement).registerOutParameter(1, Types.INTEGER);

        switch (mode) {
            case 0 -> {
                final Tuple2<List<Integer>, Jdbc.OutParamResult> result = query.queryAllResultSetsAndGetOutParameters((rs, labels) -> read(rs, true));
                assertEquals(List.of(1, 1), result._1);
                assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
                verify(rs1).close();
                verify(rs2).close();
            }
            case 1 -> {
                final com.landawn.abacus.util.Tuple.Tuple3<Integer, Integer, Jdbc.OutParamResult> result = query
                        .query2ResultSetsAndGetOutParameters((rs, labels) -> read(rs, true), (rs, labels) -> read(rs, true));
                assertEquals(Integer.valueOf(1), result._1);
                assertEquals(Integer.valueOf(1), result._2);
                assertEquals(Integer.valueOf(42), result._3.getOutParamValue(1));
                verify(rs1).close();
                verify(rs2).close();
            }
            default -> {
                final com.landawn.abacus.util.Tuple.Tuple4<Integer, Integer, Integer, Jdbc.OutParamResult> result = query
                        .query3ResultSetsAndGetOutParameters((rs, labels) -> read(rs, true), (rs, labels) -> read(rs, true), (rs, labels) -> read(rs, true));
                assertEquals(Integer.valueOf(1), result._1);
                assertEquals(Integer.valueOf(1), result._2);
                assertEquals(Integer.valueOf(1), result._3);
                assertEquals(Integer.valueOf(42), result._4.getOutParamValue(1));
                verify(rs1).close();
                verify(rs2).close();
                verify(rs3).close();
            }
        }

        verify(statement).close();
    }

    private static ResultSet mockSingleRowResultSet() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("value");
        return rs;
    }

    private static Tuple2<List<List<Integer>>, Jdbc.OutParamResult> listAll(final CallableQuery query, final int variant, final Jdbc.RowMapper<Integer> mapper)
            throws SQLException {
        return switch (variant) {
            case 0 -> query.listAllResultSetsAndGetOutParameters(mapper);
            case 1 -> query.listAllResultSetsAndGetOutParameters(rs -> true, mapper);
            case 2 -> query.listAllResultSetsAndGetOutParameters((rs, labels) -> mapper.apply(rs));
            default -> query.listAllResultSetsAndGetOutParameters((rs, labels) -> true, (rs, labels) -> mapper.apply(rs));
        };
    }

    private static Tuple2<List<Integer>, Jdbc.OutParamResult> extractAll(final CallableQuery query, final boolean labels,
            final Jdbc.ResultExtractor<Integer> extractor) throws SQLException {
        return labels ? query.queryAllResultSetsAndGetOutParameters((rs, names) -> {
            assertEquals(List.of("value"), names);
            return extractor.apply(rs);
        }) : query.queryAllResultSetsAndGetOutParameters(extractor);
    }

    // Execution advances past the leading update count with one getMoreResults() call, as usual; every later call (the drain of
    // the remaining results, once the first result was handed out and closed) fails, as a procedure raising there does.
    private static void failDrainPastFirstResult(final Fixture fixture, final SQLException failure) throws SQLException {
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        doAnswer(invocation -> {
            if (calls.incrementAndGet() > 1) {
                throw failure;
            }

            return fixture.driver.getMoreResults();
        }).when(fixture.callable).getMoreResults();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() > 1) {
                throw failure;
            }

            return fixture.driver.getMoreResults(invocation.getArgument(0));
        }).when(fixture.callable).getMoreResults(anyInt());
    }

    private static boolean hasCause(final Throwable thrown, final Throwable expected) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t == expected || hasSuppressed(t, expected)) {
                return true;
            }
        }

        return false;
    }

    private static Tuple2<List<Integer>, Jdbc.OutParamResult> list(final CallableQuery query, final int variant, final Jdbc.RowMapper<Integer> mapper)
            throws SQLException {
        return switch (variant) {
            case 0 -> query.listAndGetOutParameters(mapper);
            case 1 -> query.listAndGetOutParameters(rs -> true, mapper);
            case 2 -> query.listAndGetOutParameters((rs, labels) -> mapper.apply(rs));
            default -> query.listAndGetOutParameters((rs, labels) -> true, (rs, labels) -> mapper.apply(rs));
        };
    }

    private static Tuple2<Integer, Jdbc.OutParamResult> extract(final CallableQuery query, final boolean labels, final Jdbc.ResultExtractor<Integer> extractor)
            throws SQLException {
        // Streaming Connector/J does not support registered OUT parameters, so only buffered fixtures register them.
        return labels ? query.queryAndGetOutParameters((rs, names) -> {
            assertEquals(List.of("value"), names);
            return extractor.apply(rs);
        }) : query.queryAndGetOutParameters(extractor);
    }

    private static int read(final ResultSet rs, final boolean all) throws SQLException {
        int count = 0;
        while (rs.next()) {
            count++;
            if (!all) {
                break;
            }
        }
        return count;
    }

    private static boolean hasSuppressed(final Throwable primary, final Throwable expected) {
        for (final Throwable suppressed : primary.getSuppressed()) {
            if (suppressed == expected || suppressed.getCause() == expected || hasSuppressed(suppressed, expected)) {
                return true;
            }
        }
        return false;
    }

    // Real Connector/J result close, statement notification and advancement; simulated execution, rows and metadata.
    // Closing an earlier streamed driver result reproduces the close-time SET failure while its successor is active.
    private static final class Fixture {
        final JdbcConnection connection = mock(JdbcConnection.class);
        final StatementImpl driver = mock(StatementImpl.class, CALLS_REAL_METHODS);
        final CallableStatement callable = mock(CallableStatement.class);
        final List<Cursor> cursors = new ArrayList<>();
        final boolean streaming;
        int fetchDirection = ResultSet.FETCH_REVERSE;
        boolean closed;

        Fixture(final boolean streaming, final int... rowCounts) throws Exception {
            this.streaming = streaming;
            when(connection.getConnectionLock()).thenReturn(new ReentrantLock());
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            when(metadata.supportsMultipleOpenResults()).thenReturn(true);
            when(metadata.getDriverName()).thenReturn(com.mysql.cj.Constants.CJ_NAME);
            when(connection.getMetaData()).thenReturn(metadata);

            final Query query = mock(Query.class);
            when(query.getResultType()).thenReturn(Resultset.Type.FORWARD_ONLY);
            when(query.getResultFetchSize()).thenReturn(streaming ? Integer.MIN_VALUE : 0);
            @SuppressWarnings("unchecked")
            final RuntimeProperty<Boolean> dontTrack = mock(RuntimeProperty.class);
            when(dontTrack.getValue()).thenReturn(false);
            set(driver, "connection", connection);
            set(driver, "query", query);
            set(driver, "resultSetConcurrency", ResultSet.CONCUR_READ_ONLY);
            set(driver, "dontTrackOpenResources", dontTrack);
            set(driver, "openResultSets", new HashSet<>());

            when(callable.getConnection()).thenReturn(connection);
            when(callable.getFetchSize()).thenAnswer(invocation -> driver.getFetchSize());
            when(callable.getResultSetType()).thenAnswer(invocation -> driver.getResultSetType());
            when(callable.getResultSetConcurrency()).thenAnswer(invocation -> driver.getResultSetConcurrency());
            when(callable.getResultSet()).thenAnswer(invocation -> driver.getResultSet());
            when(callable.getMoreResults()).thenAnswer(invocation -> driver.getMoreResults());
            when(callable.getMoreResults(anyInt())).thenAnswer(invocation -> driver.getMoreResults(invocation.getArgument(0)));
            when(callable.getUpdateCount()).thenAnswer(invocation -> driver.getUpdateCount());
            when(callable.execute()).thenAnswer(invocation -> driver.getResultSet() != null);
            when(callable.getFetchDirection()).thenAnswer(invocation -> fetchDirection);
            doAnswer(invocation -> {
                fetchDirection = invocation.getArgument(0);
                return null;
            }).when(callable).setFetchDirection(anyInt());
            when(callable.isClosed()).thenAnswer(invocation -> closed);
            doAnswer(invocation -> {
                closed = true;
                return null;
            }).when(callable).close();
            reset(rowCounts);
        }

        void reset(final int... rowCounts) throws Exception {
            cursors.clear();
            ResultSetImpl next = updateCount(0, null);
            for (int i = rowCounts.length - 1; i >= 0; i--) {
                final Cursor cursor = new Cursor(this, rowCounts[i], next);
                cursors.add(0, cursor);
                next = updateCount(7, cursor.result);
            }
            set(driver, "results", next);
            set(driver, "updateCount", next.getUpdateCount());
        }

        void startWithFirstResult() throws Exception {
            set(driver, "results", cursors.get(0).result);
            set(driver, "updateCount", -1L);
        }

        private ResultSetImpl updateCount(final long count, final ResultSetImpl next) throws Exception {
            final ResultSetImpl result = mock(ResultSetImpl.class, CALLS_REAL_METHODS);
            set(result, "lock", new ReentrantLock());
            set(result, "connection", connection);
            set(result, "owningStatement", driver);
            set(result, "updateCount", count);
            result.setNextResultset(next);
            return result;
        }

        void assertExhausted() throws SQLException {
            assertNull(driver.getResultSet());
            assertEquals(-1, driver.getUpdateCount());
            assertEquals(0, driver.getOpenResultSetCount());
        }
    }

    private static final class Cursor {
        final ResultSetImpl result = mock(ResultSetImpl.class, CALLS_REAL_METHODS);
        final ResultSetImpl successor;
        final int rowCount;
        int position;
        boolean eof;
        SQLException eofFailure;

        Cursor(final Fixture fixture, final int rowCount, final ResultSetImpl successor) throws Exception {
            this.rowCount = rowCount;
            this.successor = successor;
            set(result, "lock", new ReentrantLock());
            set(result, "connection", fixture.connection);
            set(result, "owningStatement", fixture.driver);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("value");
            doAnswer(invocation -> metadata).when(result).getMetaData();
            doAnswer(invocation -> readNext()).when(result).next();

            final ResultsetRows rows = mock(ResultsetRows.class);
            doAnswer(invocation -> {
                if (fixture.streaming) {
                    while (readNext()) {
                        // Discover subsequent results while draining, as the driver does at EOF.
                    }
                    final int index = fixture.cursors.indexOf(this);
                    if (result.getNextResultset() != null
                            && fixture.cursors.subList(index + 1, fixture.cursors.size()).stream().anyMatch(cursor -> !cursor.eof)) {
                        throw new CJException("Cannot restore streaming session settings while a later result streams");
                    }
                }
                return null;
            }).when(rows).close();
            set(result, "rowData", rows);
            if (!fixture.streaming) {
                result.setNextResultset(successor);
            }
        }

        private boolean readNext() throws SQLException {
            if (result.isClosed()) {
                throw new SQLException("ResultSet is closed");
            }
            if (eof) {
                return false;
            }
            if (position < rowCount) {
                position++;
                return true;
            }
            eof = true;
            if (eofFailure != null) {
                // Connector/J marks the stream exhausted after a server error; repeating next() does not rethrow it.
                throw eofFailure;
            }
            result.setNextResultset(successor);
            return false;
        }
    }

    private static void set(final Object target, final String name, final Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                final Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                // Driver row and update-count state is inherited from NativeResultset.
            }
        }
        throw new NoSuchFieldException(name);
    }
}
