package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.stream.ObjIteratorEx;

class AbstractQueryLifecycleTest extends AbstractQueryTestSupport {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void builtInDatasetExtractorsAcceptAnAbsentCursor(final boolean labels) throws SQLException {
        when(preparedStatement.executeQuery()).thenReturn(null);

        final var dataset = labels ? query.query(Jdbc.BiResultExtractor.TO_DATASET) : query.query();
        assertEquals(0, dataset.size());
        assertTrue(dataset.columnNames().isEmpty());
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 5, 10 })
    void largeResult_cappedHintDoesNotReduceOrReapplyTheCurrentFetchSize(final int rowLimit) throws SQLException {
        when(preparedStatement.getFetchSize()).thenReturn(10);
        when(preparedStatement.getMaxRows()).thenReturn(rowLimit);

        assertTrue(AbstractQuery.applyAutomaticFetchSize(preparedStatement, 50, true, true).isEmpty());
        verify(preparedStatement, never()).setFetchSize(anyInt());
    }

    @Test
    void applyAutomaticFetchSize_returnsOptionalIntWithoutNegativeSentinelAmbiguity() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getFetchSize()).thenReturn(0);
        assertEquals(u.OptionalInt.of(0), AbstractQuery.applyAutomaticFetchSize(stmt, 100, true, true));
        verify(stmt).setFetchSize(100);

        // Negative fetch size (MySQL streaming Integer.MIN_VALUE) with preserveStreaming=false
        final PreparedStatement streamingStmt = mock(PreparedStatement.class);
        when(streamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        assertEquals(u.OptionalInt.of(Integer.MIN_VALUE), AbstractQuery.applyAutomaticFetchSize(streamingStmt, 50, true, false));
        verify(streamingStmt).setFetchSize(50);

        // preserveStreaming=true leaves negative streaming fetch size untouched -> OptionalInt.empty()
        final PreparedStatement preservedStmt = mock(PreparedStatement.class);
        when(preservedStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        assertEquals(u.OptionalInt.empty(), AbstractQuery.applyAutomaticFetchSize(preservedStmt, 50, true, true));
        verify(preservedStmt, never()).setFetchSize(anyInt());

        // Exact -1 fetch size with preserveStreaming=false returns OptionalInt.of(-1) rather than treating -1 as absent
        final PreparedStatement minusOneStmt = mock(PreparedStatement.class);
        when(minusOneStmt.getFetchSize()).thenReturn(-1);
        assertEquals(u.OptionalInt.of(-1), AbstractQuery.applyAutomaticFetchSize(minusOneStmt, 50, true, false));
        verify(minusOneStmt).setFetchSize(50);

        // Exact -1 fetch size with preserveStreaming=true leaves fetch size untouched
        final PreparedStatement minusOnePreservedStmt = mock(PreparedStatement.class);
        when(minusOnePreservedStmt.getFetchSize()).thenReturn(-1);
        assertEquals(u.OptionalInt.empty(), AbstractQuery.applyAutomaticFetchSize(minusOnePreservedStmt, 50, true, true));
        verify(minusOnePreservedStmt, never()).setFetchSize(anyInt());

        // Already at preferred size -> no-op OptionalInt.empty()
        final PreparedStatement unchangedStmt = mock(PreparedStatement.class);
        when(unchangedStmt.getFetchSize()).thenReturn(100);
        assertEquals(u.OptionalInt.empty(), AbstractQuery.applyAutomaticFetchSize(unchangedStmt, 100, true, true));
        verify(unchangedStmt, never()).setFetchSize(anyInt());

        // Unsupported feature -> OptionalInt.empty()
        final PreparedStatement unsupportedStmt = mock(PreparedStatement.class);
        when(unsupportedStmt.getFetchSize()).thenReturn(0);
        doThrow(new SQLFeatureNotSupportedException("no fetch size")).when(unsupportedStmt).setFetchSize(100);
        assertEquals(u.OptionalInt.empty(), AbstractQuery.applyAutomaticFetchSize(unsupportedStmt, 100, true, true));
    }

    @Test
    void close_keepsTheFirstVmErrorWhenResetAndCloseAreBothFatal() throws SQLException {
        final OutOfMemoryError primary = new OutOfMemoryError("simulated primary");
        final StackOverflowError secondary = new StackOverflowError("simulated cleanup");
        when(preparedStatement.getFetchSize()).thenReturn(10);
        query.setFetchSize(20);
        doThrow(primary).when(preparedStatement).setFetchSize(10);
        doThrow(secondary).when(preparedStatement).close();

        assertSame(primary, assertThrows(OutOfMemoryError.class, query::close));
        assertArrayEquals(new Throwable[] { secondary }, primary.getSuppressed());
    }

    @Test
    void closeStatement_preservesPrimaryErrorAndPrioritizesVirtualMachineError() throws SQLException {
        // Case 1: Reset throws AssertionError, close throws AssertionError -> primary preserved, close suppressed
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            when(ps.getFetchSize()).thenReturn(10);
            final AssertionError resetErr = new AssertionError("reset error");
            final AssertionError closeErr = new AssertionError("close error");
            doThrow(resetErr).when(ps).setFetchSize(10);
            doThrow(closeErr).when(ps).close();

            final PreparedQuery pq = new PreparedQuery(ps).setFetchSize(50);
            final AssertionError thrown = assertThrows(AssertionError.class, pq::close);
            assertSame(resetErr, thrown);
            assertArrayEquals(new Throwable[] { closeErr }, thrown.getSuppressed());
        }

        // Case 2: Reset throws AssertionError, close throws OutOfMemoryError -> VME takes precedence
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            when(ps.getFetchSize()).thenReturn(10);
            final AssertionError resetErr = new AssertionError("reset error");
            final OutOfMemoryError closeVme = new OutOfMemoryError("close oom");
            doThrow(resetErr).when(ps).setFetchSize(10);
            doThrow(closeVme).when(ps).close();

            final PreparedQuery pq = new PreparedQuery(ps).setFetchSize(50);
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, pq::close);
            assertSame(closeVme, thrown);
            assertArrayEquals(new Throwable[] { resetErr }, thrown.getSuppressed());
        }

        // Case 3: Reset throws OutOfMemoryError, close throws AssertionError -> primary VME stays primary
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            when(ps.getFetchSize()).thenReturn(10);
            final OutOfMemoryError resetVme = new OutOfMemoryError("reset oom");
            final AssertionError closeErr = new AssertionError("close error");
            doThrow(resetVme).when(ps).setFetchSize(10);
            doThrow(closeErr).when(ps).close();

            final PreparedQuery pq = new PreparedQuery(ps).setFetchSize(50);
            final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, pq::close);
            assertSame(resetVme, thrown);
            assertArrayEquals(new Throwable[] { closeErr }, thrown.getSuppressed());
        }

        // Case 4: Same Error instance thrown by reset and close -> no self-suppression
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            when(ps.getFetchSize()).thenReturn(10);
            final AssertionError shared = new AssertionError("shared");
            doThrow(shared).when(ps).setFetchSize(10);
            doThrow(shared).when(ps).close();

            final PreparedQuery pq = new PreparedQuery(ps).setFetchSize(50);
            final AssertionError thrown = assertThrows(AssertionError.class, pq::close);
            assertSame(shared, thrown);
            assertEquals(0, thrown.getSuppressed().length);
        }
    }

    @Test
    void close_restoresReducedRowLimitBeforeLargerFetchSize() throws SQLException {
        when(preparedStatement.getFetchSize()).thenReturn(10);
        when(preparedStatement.getMaxRows()).thenReturn(20);
        query.setFetchSize(2).setMaxRows(3);

        query.close();

        final var order = Mockito.inOrder(preparedStatement);
        order.verify(preparedStatement).setMaxRows(20);
        order.verify(preparedStatement).setFetchSize(10);
        order.verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void close_winsRaceWithAnOperationThatAlreadyCheckedTheOpenState(final boolean registerHandler) throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        query.onClose(calls::incrementAndGet);
        final FutureTask<Void> operation = new FutureTask<>(() -> {
            if (registerHandler) {
                query.onClose(calls::incrementAndGet);
            } else {
                query.close();
            }
            return null;
        });

        // Hold the query monitor until the other operation reaches its synchronized state recheck.
        synchronized (query) {
            final Thread worker = Thread.ofPlatform().daemon().start(operation);
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (worker.isAlive() && worker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertEquals(Thread.State.BLOCKED, worker.getState());
            query.close();
        }

        if (registerHandler) {
            final ExecutionException thrown = assertThrows(ExecutionException.class, () -> operation.get(5, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalStateException);
        } else {
            assertNull(operation.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, calls.get());
        verify(preparedStatement).close();
    }

    @Test
    public void testCloseAfterExecution_ClosedQuery() throws SQLException {
        query.close();

        // Changing the automatic-close policy only stores a flag and does not access the statement.
        assertSame(query, query.closeAfterExecution(false));
    }

    @Test
    public void testOnCloseChecksClosedStateBeforeNullHandler() throws SQLException {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.onClose(null));

        verify(preparedStatement, times(1)).close();
    }

    @Tag("2025")
    @DisplayName("onClose handler registered after close should throw IllegalStateException")
    @Test
    public void testOnClose_AfterClose_ThrowsIllegalStateException() {
        query.close();

        assertThrows(IllegalStateException.class, () -> query.onClose(() -> {
        }));
    }

    @Test
    public void testOnCloseRegistrationCannotRacePastClose() throws Exception {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final CoordinatedCloseQuery coordinatedQuery = new CoordinatedCloseQuery(stmt);
        final AtomicInteger closeCalls = new AtomicInteger();
        final Thread registration = new Thread(() -> coordinatedQuery.onClose(closeCalls::incrementAndGet), "query-close-handler-registration");

        registration.start();
        assertTrue(coordinatedQuery.stateChecked.await(1, TimeUnit.SECONDS));

        final Thread closer = new Thread(coordinatedQuery::close, "query-close");
        closer.start();

        // The synchronized registration section holds the same monitor used by close() until the callback has
        // been linked. The pre-fix implementation let close() finish here and then installed a
        // callback into an already-closed query, so the callback was permanently lost.
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (closer.isAlive() && closer.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield();
        }

        coordinatedQuery.continueRegistration.countDown();
        registration.join(TimeUnit.SECONDS.toMillis(1));
        closer.join(TimeUnit.SECONDS.toMillis(1));

        assertFalse(registration.isAlive());
        assertFalse(closer.isAlive());
        assertEquals(1, closeCalls.get());
        verify(stmt).close();
    }

    @Test
    void onClose_whenTransactionCompletesBeforeMonitorReentry_doesNotDeadlock() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        try {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TransactionalOnCloseTestQuery txQuery = new TransactionalOnCloseTestQuery(stmt, tran);

            final AtomicBoolean heldLockInHandler = new AtomicBoolean(true);
            final AtomicBoolean secondaryThreadAcquiredMonitor = new AtomicBoolean(false);
            final AtomicInteger firstHandlerCalls = new AtomicInteger();
            final AtomicInteger secondHandlerCalls = new AtomicInteger();

            // Register the first handler before commit while commitAfterOuterCheck is still disabled.
            txQuery.commitAfterOuterCheck = false;
            txQuery.onClose(() -> {
                firstHandlerCalls.incrementAndGet();
                heldLockInHandler.set(Thread.holdsLock(txQuery));

                final Thread helper = new Thread(() -> {
                    synchronized (txQuery) {
                        secondaryThreadAcquiredMonitor.set(true);
                    }
                    txQuery.close();
                }, "onClose-deadlock-probe");
                helper.start();
                try {
                    helper.join(TimeUnit.SECONDS.toMillis(2));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                assertFalse(helper.isAlive(), "close handler deadlocked waiting for query monitor");
            });

            // Now enable committing between onClose's outer check and its synchronized (this) check.
            txQuery.commitAfterOuterCheck = true;

            assertThrows(IllegalStateException.class, () -> txQuery.onClose(secondHandlerCalls::incrementAndGet));

            assertFalse(heldLockInHandler.get(), "close handler must run outside synchronized (this)");
            assertTrue(secondaryThreadAcquiredMonitor.get(), "another thread must be able to acquire query monitor during close handler");
            assertEquals(1, firstHandlerCalls.get());
            assertEquals(0, secondHandlerCalls.get());
            assertTrue(txQuery.isClosed);
            verify(stmt, times(1)).close();
        } finally {
            tran.close();
        }
    }

    @Test
    void onClose_deferredTransactionExpiry_honorsCloseAfterExecutionAndSuppressesHandlerFailure() throws Exception {
        // 1) closeAfterExecution(false): query stays open on deferred transaction expiry
        {
            final DataSource ds = mock(DataSource.class);
            final Connection conn = mock(Connection.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getAutoCommit()).thenReturn(true);
            when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

            final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
            try {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final TransactionalOnCloseTestQuery txQuery = new TransactionalOnCloseTestQuery(stmt, tran).closeAfterExecution(false);
                final AtomicInteger firstCalls = new AtomicInteger();
                final AtomicInteger secondCalls = new AtomicInteger();

                txQuery.commitAfterOuterCheck = false;
                txQuery.onClose(firstCalls::incrementAndGet);
                txQuery.commitAfterOuterCheck = true;

                assertThrows(IllegalStateException.class, () -> txQuery.onClose(secondCalls::incrementAndGet));
                assertFalse(txQuery.isClosed, "reusable query must stay open when closeAfterExecution is false");
                assertEquals(0, firstCalls.get());
                assertEquals(0, secondCalls.get());
                verify(stmt, never()).close();

                txQuery.close();
                assertEquals(1, firstCalls.get());
                assertEquals(0, secondCalls.get());
                verify(stmt, times(1)).close();
            } finally {
                tran.close();
            }
        }

        // 2) Failing close handler is suppressed on txFailure when closeAfterExecution is true
        {
            final DataSource ds = mock(DataSource.class);
            final Connection conn = mock(Connection.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getAutoCommit()).thenReturn(true);
            when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

            final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
            try {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final TransactionalOnCloseTestQuery txQuery = new TransactionalOnCloseTestQuery(stmt, tran);
                final RuntimeException handlerFailure = new RuntimeException("close handler exploded");

                txQuery.commitAfterOuterCheck = false;
                txQuery.onClose(() -> {
                    throw handlerFailure;
                });
                txQuery.commitAfterOuterCheck = true;

                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> txQuery.onClose(() -> {
                }));
                assertArrayEquals(new Throwable[] { handlerFailure }, thrown.getSuppressed());
                assertTrue(txQuery.isClosed);
                verify(stmt, times(1)).close();
            } finally {
                tran.close();
            }
        }
    }

    @Test
    void onClose_deferredTransactionExpiryInsideParameterSetter_leavesReusableQueryOpen() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        try {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TransactionalOnCloseTestQuery txQuery = new TransactionalOnCloseTestQuery(stmt, tran).closeAfterExecution(false);
            final AtomicInteger handlerCalls = new AtomicInteger();

            // The transaction completes between onClose's check outside the monitor and the one inside it. The rejection
            // leaves a query kept for reuse open, so the parameter setter it passes through must not close the query either,
            // exactly as for a rejection by the check outside the monitor.
            assertThrows(IllegalStateException.class, () -> txQuery.settParameters(q -> q.onClose(handlerCalls::incrementAndGet)));

            assertFalse(txQuery.isClosed, "a rejected onClose must not close a reusable query through the setter it was called from");
            verify(stmt, never()).close();

            txQuery.close();
            assertEquals(0, handlerCalls.get(), "the rejected handler was not registered");
            verify(stmt, times(1)).close();
        } finally {
            tran.close();
        }
    }

    @Test
    void onClose_transactionExpiredBeforeCallInsideParameterSetter_leavesReusableQueryOpen() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        try {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TransactionalOnCloseTestQuery txQuery = new TransactionalOnCloseTestQuery(stmt, tran).closeAfterExecution(false);
            txQuery.commitAfterOuterCheck = false;
            tran.commit();

            assertThrows(IllegalStateException.class, () -> txQuery.settParameters(q -> q.onClose(() -> {
            })));

            assertFalse(txQuery.isClosed);
            verify(stmt, never()).close();
            txQuery.close();
        } finally {
            tran.close();
        }
    }

    @Test
    void clearParametersAndClearBatch_fluentClosedAndFailureLifecycle() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final PreparedQuery pq = new PreparedQuery(ps);

        assertSame(pq, pq.clearParameters().clearBatch());
        verify(ps, times(1)).clearParameters();
        verify(ps, times(1)).clearBatch();

        pq.close();
        assertThrows(IllegalStateException.class, pq::clearParameters);
        assertThrows(IllegalStateException.class, pq::clearBatch);

        // SQLException from clearParameters closes query
        final PreparedStatement failingPs1 = mock(PreparedStatement.class);
        final SQLException sqlEx1 = new SQLException("clearParameters failed");
        doThrow(sqlEx1).when(failingPs1).clearParameters();
        final PreparedQuery failingQ1 = new PreparedQuery(failingPs1);
        assertSame(sqlEx1, assertThrows(SQLException.class, failingQ1::clearParameters));
        assertTrue(failingQ1.isClosed);
        verify(failingPs1).close();

        // SQLException from clearBatch closes query
        final PreparedStatement failingPs2 = mock(PreparedStatement.class);
        final SQLException sqlEx2 = new SQLException("clearBatch failed");
        doThrow(sqlEx2).when(failingPs2).clearBatch();
        final PreparedQuery failingQ2 = new PreparedQuery(failingPs2);
        assertSame(sqlEx2, assertThrows(SQLException.class, failingQ2::clearBatch));
        assertTrue(failingQ2.isClosed);
        verify(failingPs2).close();
    }

    // close() logs warning when stmt.setFetchDirection throws during reset (L9919-9920)
    @Test
    public void testClose_WhenResetFetchDirectionFails_LogsWarning() throws SQLException {
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        // Only throw on reset call (FETCH_REVERSE), not on the initial set call (FETCH_FORWARD)
        doThrow(new SQLException("reset fetch dir failed")).when(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);

        query.setFetchDirection(FetchDirection.FORWARD); // stores defaultFetchDirection = FETCH_REVERSE

        // close() resets to FETCH_REVERSE which throws, but is swallowed
        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // close() logs warning when stmt.setFetchSize throws during reset (L9927-9928)
    @Test
    public void testClose_WhenResetFetchSizeFails_LogsWarning() throws SQLException {
        when(preparedStatement.getFetchSize()).thenReturn(100);
        doThrow(new SQLException("reset fetch size failed")).when(preparedStatement).setFetchSize(100);

        query.setFetchSize(500); // stores defaultFetchSize = 100

        // close() resets to 100 which throws, but is swallowed
        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // close() logs warning when stmt.setQueryTimeout throws during reset (L9943-9944)
    @Test
    public void testClose_WhenResetQueryTimeoutFails_LogsWarning() throws SQLException {
        when(preparedStatement.getQueryTimeout()).thenReturn(30);
        doThrow(new SQLException("reset timeout failed")).when(preparedStatement).setQueryTimeout(30);

        query.setQueryTimeout(60); // stores defaultQueryTimeout = 30

        // close() resets to 30 which throws, but is swallowed
        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // close() logs warning when stmt.setMaxFieldSize throws during reset (L9935-9936)
    @Test
    public void testClose_WhenResetMaxFieldSizeFails_LogsWarning() throws SQLException {
        when(preparedStatement.getMaxFieldSize()).thenReturn(100);
        doThrow(new SQLException("reset maxFieldSize failed")).when(preparedStatement).setMaxFieldSize(100);

        query.setMaxFieldSize(512); // stores defaultMaxFieldSize = 100

        // close() resets to 100 which throws, but is swallowed
        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // Regression: setMaxRows used to skip both capture and restore (twin-divergence with the four
    // sibling setters). When the underlying PreparedStatement comes from a statement pool (the
    // closeAfterExecution(false) path, or driver-side statement caching), a stale max-rows limit
    // from a prior caller would silently truncate later result sets.
    @Test
    public void testClose_RestoresMaxRows() throws SQLException {
        when(preparedStatement.getMaxRows()).thenReturn(50);

        query.setMaxRows(200); // capture default = 50, then apply 200

        verify(preparedStatement).setMaxRows(200);

        query.close();

        verify(preparedStatement).setMaxRows(50); // restored on close
    }

    @Test
    public void testClose_WhenResetMaxRowsFails_LogsWarning() throws SQLException {
        when(preparedStatement.getMaxRows()).thenReturn(50);
        doThrow(new SQLException("reset maxRows failed")).when(preparedStatement).setMaxRows(50);

        query.setMaxRows(200);

        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    // Regression: setLargeMaxRows used to skip both capture and restore.
    @Test
    public void testClose_RestoresLargeMaxRows() throws SQLException {
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);

        query.setLargeMaxRows(500L);

        verify(preparedStatement).setLargeMaxRows(500L);

        query.close();

        verify(preparedStatement).setLargeMaxRows(75L);
    }

    @Test
    public void testClose_RestoresOriginalLimitAfterMixingMaxRowsSetters() throws SQLException {
        final AtomicReference<Long> rowLimit = new AtomicReference<>(50L);
        when(preparedStatement.getMaxRows()).thenAnswer(invocation -> rowLimit.get().intValue());
        when(preparedStatement.getLargeMaxRows()).thenAnswer(invocation -> rowLimit.get());
        Mockito.doAnswer(invocation -> {
            rowLimit.set(((Integer) invocation.getArgument(0)).longValue());
            return null;
        }).when(preparedStatement).setMaxRows(anyInt());
        Mockito.doAnswer(invocation -> {
            rowLimit.set(invocation.getArgument(0));
            return null;
        }).when(preparedStatement).setLargeMaxRows(anyLong());

        query.setMaxRows(200).setLargeMaxRows(300L).setMaxRows(400);
        assertEquals(400L, rowLimit.get().longValue());

        query.close();

        assertEquals(50L, rowLimit.get().longValue());
        verify(preparedStatement, never()).getLargeMaxRows();
    }

    @Test
    public void testClose_RestoresOriginalLargeLimitAfterUsingMaxRows() throws SQLException {
        final long originalLimit = (long) Integer.MAX_VALUE + 100;
        when(preparedStatement.getLargeMaxRows()).thenReturn(originalLimit);
        when(preparedStatement.getMaxRows()).thenThrow(new SQLException("Row limit exceeds the int range"));

        query.setLargeMaxRows(500L).setMaxRows(200).setLargeMaxRows(300L);
        query.close();

        verify(preparedStatement).setLargeMaxRows(originalLimit);
        verify(preparedStatement, never()).getMaxRows();
        verify(preparedStatement).close();
    }

    @Test
    public void testClose_WhenResetLargeMaxRowsFails_LogsWarning() throws SQLException {
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);
        doThrow(new SQLException("reset largeMaxRows failed")).when(preparedStatement).setLargeMaxRows(75L);

        query.setLargeMaxRows(500L);

        assertDoesNotThrow((org.junit.jupiter.api.function.Executable) query::close);
    }

    @Test
    public void testCloseReleasesCapturedHandlerChain() {
        query.onClose(() -> {
        });

        query.close();

        assertNull(query.closeHandler);
    }

    @Test
    void close_manyHandlers_runsEveryHandlerInReverseRegistrationOrder() throws SQLException {
        final int handlerCount = 50_000;
        final AtomicInteger nextHandler = new AtomicInteger(handlerCount - 1);

        for (int i = 0; i < handlerCount; i++) {
            final int registrationIndex = i;
            query.onClose(() -> assertEquals(registrationIndex, nextHandler.getAndDecrement()));
        }

        assertDoesNotThrow(query::close);
        assertEquals(-1, nextHandler.get());
        assertNull(query.closeHandler);
        verify(preparedStatement).close();
        assertDoesNotThrow(query::close);
        assertEquals(-1, nextHandler.get());
    }

    @Test
    void close_multipleFailingHandlers_preservesFirstFailureAndRunsEveryHandler() throws SQLException {
        final RuntimeException firstFailure = new RuntimeException("newest handler failed");
        final AssertionError secondFailure = new AssertionError("middle handler failed");
        final RuntimeException thirdFailure = new RuntimeException("oldest handler failed");
        final AtomicInteger handlerCalls = new AtomicInteger();
        query.onClose(() -> {
            handlerCalls.incrementAndGet();
            throw thirdFailure;
        }).onClose(() -> {
            handlerCalls.incrementAndGet();
            throw secondFailure;
        }).onClose(() -> {
            handlerCalls.incrementAndGet();
            throw firstFailure;
        }).onClose(() -> {
            handlerCalls.incrementAndGet();
            throw firstFailure;
        });

        assertSame(firstFailure, assertThrows(RuntimeException.class, query::close));
        assertEquals(4, handlerCalls.get());
        assertArrayEquals(new Throwable[] { secondFailure, thirdFailure }, firstFailure.getSuppressed());
        assertNull(query.closeHandler);
        verify(preparedStatement).close();
    }

    @Test
    void close_vmFailureInMiddleHandler_keepsStatementAndHandlerFailuresAndRunsRemainingHandlers() throws SQLException {
        final AssertionError statementFailure = new AssertionError("statement");
        final IllegalStateException handlerFailure = new IllegalStateException("handler");
        final InternalError fatal = new InternalError("fatal handler");
        final AtomicInteger releases = new AtomicInteger();
        doThrow(statementFailure).when(preparedStatement).close();
        query.onClose(releases::incrementAndGet).onClose(() -> {
            throw fatal;
        }).onClose(() -> {
            throw handlerFailure;
        });

        assertSame(fatal, assertThrows(InternalError.class, query::close));
        assertArrayEquals(new Throwable[] { handlerFailure, statementFailure }, fatal.getSuppressed());
        assertEquals(1, releases.get());
        verify(preparedStatement).close();
        assertDoesNotThrow(query::close);
    }

    @Test
    void queryForInt_fatalCursorCloseAfterFailedRead_keepsReadFailureAndClosesStatement() throws SQLException {
        final ResultSet rows = Mockito.mock(ResultSet.class);
        final SQLException read = new SQLException("read");
        final InternalError fatal = new InternalError("cursor close");
        when(preparedStatement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenThrow(read);
        doThrow(fatal).when(rows).close();

        assertSame(fatal, assertThrows(InternalError.class, query::queryForInt));
        assertArrayEquals(new Throwable[] { read }, fatal.getSuppressed());
        verify(rows).close();
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void stream_failedReadAndFatalClose_propagatesVmFailureAfterClosingCursor(final boolean cursorFails) throws SQLException {
        final ResultSet rows = Mockito.mock(ResultSet.class);
        final IllegalStateException read = new IllegalStateException("read");
        final AssertionError cursor = new AssertionError("cursor");
        final InternalError fatal = new InternalError("close");
        when(preparedStatement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenThrow(read);
        if (cursorFails) {
            doThrow(cursor).when(rows).close();
        }
        query.onClose(() -> {
            throw fatal;
        });

        try (var stream = query.stream(rs -> rs.getString(1))) {
            assertSame(fatal, assertThrows(InternalError.class, stream::first));
        }
        assertArrayEquals(cursorFails ? new Throwable[] { cursor, read } : new Throwable[] { read }, fatal.getSuppressed());
        verify(rows).close();
        verify(preparedStatement).close();
    }

    // A Runnable written in Kotlin (or using a sneaky throw) can throw a checked exception. It must not skip the older
    // handlers, such as the one that returns a data-source query's connection.
    @Test
    void close_handlerThrowsUndeclaredCheckedException_runsOlderHandlersAndRethrowsIt() throws SQLException {
        final java.io.IOException checkedFailure = new java.io.IOException("handler failed with a checked exception");
        final RuntimeException olderFailure = new RuntimeException("older handler failed");
        final AtomicInteger connectionReleases = new AtomicInteger();

        query.onClose(connectionReleases::incrementAndGet).onClose(() -> {
            throw olderFailure;
        }).onClose(() -> throwUndeclared(checkedFailure));

        final Throwable thrown = assertThrows(Throwable.class, query::close);

        assertSame(checkedFailure, thrown);
        assertArrayEquals(new Throwable[] { olderFailure }, thrown.getSuppressed());
        assertEquals(1, connectionReleases.get());
        assertNull(query.closeHandler);
        verify(preparedStatement).close();
    }

    // The cleanup after a failed argument check must keep the argument failure primary also when a close handler throws
    // an undeclared checked exception, which close() rethrows unchanged.
    @Test
    void checkArgNotNull_handlerThrowsUndeclaredCheckedException_keepsTheArgumentFailurePrimary() throws SQLException {
        final java.io.IOException checkedFailure = new java.io.IOException("handler failed with a checked exception");

        query.onClose(() -> throwUndeclared(checkedFailure));

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> query.checkArgNotNull(null, "rowMapper"));

        assertArrayEquals(new Throwable[] { checkedFailure }, thrown.getSuppressed());
        verify(preparedStatement).close();
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void throwUndeclared(final Throwable failure) throws X {
        throw (X) failure;
    }

    @Test
    public void testClosePreservesFailuresFromEveryCloseHandler() {
        final RuntimeException olderFailure = new RuntimeException("older handler failed");
        final RuntimeException newerFailure = new RuntimeException("newer handler failed");

        query.onClose(() -> {
            throw olderFailure;
        }).onClose(() -> {
            throw newerFailure;
        });

        final RuntimeException thrown = assertThrows(RuntimeException.class, query::close);

        assertSame(newerFailure, thrown);
        assertArrayEquals(new Throwable[] { olderFailure }, thrown.getSuppressed());
    }

    // Statement cleanup logs SQL and runtime exceptions from the driver, so an Error is
    // used to exercise a cleanup failure that still propagates.
    @Test
    public void testClosePreservesStatementCleanupFailureWhenCloseHandlerAlsoFails() throws SQLException {
        final Error statementFailure = new Error("statement reset failed");
        final AssertionError handlerFailure = new AssertionError("close handler failed");
        when(preparedStatement.getFetchSize()).thenReturn(10);
        query.setFetchSize(20);
        doThrow(statementFailure).when(preparedStatement).setFetchSize(10);
        query.onClose(() -> {
            throw handlerFailure;
        });

        final Error thrown = assertThrows(Error.class, query::close);

        assertSame(statementFailure, thrown);
        assertArrayEquals(new Throwable[] { handlerFailure }, thrown.getSuppressed());
        verify(preparedStatement).close();
        assertDoesNotThrow(query::close);
    }

    // A handler's undeclared checked exception escaped the RuntimeException | Error catch that suppresses handler failures
    // onto a statement cleanup failure, and replaced that failure. The older handlers must still run.
    @Test
    void close_statementCleanupFailsAndHandlerThrowsUndeclaredCheckedException_keepsTheCleanupFailurePrimary() throws SQLException {
        final Error statementFailure = new Error("statement reset failed");
        final java.io.IOException checkedFailure = new java.io.IOException("handler failed with a checked exception");
        final AtomicInteger connectionReleases = new AtomicInteger();
        when(preparedStatement.getFetchSize()).thenReturn(10);
        query.setFetchSize(20);
        doThrow(statementFailure).when(preparedStatement).setFetchSize(10);
        query.onClose(connectionReleases::incrementAndGet).onClose(() -> throwUndeclared(checkedFailure));

        final Error thrown = assertThrows(Error.class, query::close);

        assertSame(statementFailure, thrown);
        assertArrayEquals(new Throwable[] { checkedFailure }, thrown.getSuppressed());
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
        assertDoesNotThrow(query::close);
    }

    @Test
    public void testCloseDoesNotSuppressStatementCleanupFailureOntoItself() throws SQLException {
        final AssertionError failure = new AssertionError("cleanup failed");
        when(preparedStatement.getFetchSize()).thenReturn(10);
        query.setFetchSize(20);
        doThrow(failure).when(preparedStatement).setFetchSize(10);
        query.onClose(() -> {
            throw failure;
        });

        final AssertionError thrown = assertThrows(AssertionError.class, query::close);

        assertSame(failure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        verify(preparedStatement).close();
    }

    @ParameterizedTest(name = "sameFailure={0}")
    @ValueSource(booleans = { false, true })
    void close_newerHandlerFails_stillRunsOlderHandlerWithoutSelfSuppression(final boolean sameFailure) throws SQLException {
        final IllegalStateException failure = new IllegalStateException("close failed");
        final AtomicInteger olderCalls = new AtomicInteger();
        query.onClose(() -> {
            olderCalls.incrementAndGet();
            if (sameFailure) {
                throw failure;
            }
        }).onClose(() -> {
            throw failure;
        });

        assertSame(failure, assertThrows(IllegalStateException.class, query::close));
        assertEquals(1, olderCalls.get());
        assertEquals(0, failure.getSuppressed().length);
        verify(preparedStatement).close();
    }

    // An Error is used because statement cleanup logs SQL and runtime exceptions from the driver.
    @Test
    void close_statementCleanupFails_stillRunsSuccessfulHandler() throws SQLException {
        final Error failure = new Error("statement reset failed");
        final AtomicInteger handlerCalls = new AtomicInteger();
        when(preparedStatement.getFetchSize()).thenReturn(10);
        query.setFetchSize(20).onClose(handlerCalls::incrementAndGet);
        doThrow(failure).when(preparedStatement).setFetchSize(10);

        assertSame(failure, assertThrows(Error.class, query::close));
        assertEquals(1, handlerCalls.get());
        assertEquals(0, failure.getSuppressed().length);
        verify(preparedStatement).close();
    }

    @ParameterizedTest(name = "returnsValue={0}")
    @ValueSource(booleans = { false, true })
    void async_callbackFails_preservesFailureAndSuppressesCleanup(final boolean returnsValue) throws Exception {
        final SQLException failure = new SQLException("callback failed");
        final IllegalStateException cleanup = new IllegalStateException("close failed");
        query.onClose(() -> {
            throw cleanup;
        });

        final var future = returnsValue ? query.callAsync(q -> {
            throw failure;
        }, Runnable::run) : query.runAsync(q -> {
            throw failure;
        }, Runnable::run);
        final ExecutionException thrown = assertThrows(ExecutionException.class, () -> future.get(1, TimeUnit.SECONDS));

        assertSame(failure, thrown.getCause());
        assertArrayEquals(new Throwable[] { cleanup }, failure.getSuppressed());
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
    }

    @Test
    void cancel_beforeExecution_survivesCleanupFailureAndDoesNotRunCallback() throws Exception {
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final AtomicInteger callbackCalls = new AtomicInteger();
        query.onClose(() -> {
            throw new IllegalStateException("close failed");
        });
        final var future = query.runAsync(q -> callbackCalls.incrementAndGet(), scheduled::set);

        assertTrue(future.cancel(false));
        scheduled.get().run();

        assertTrue(future.isCancelled());
        assertTrue(query.isClosed);
        assertEquals(0, callbackCalls.get());
        verify(preparedStatement).close();
    }

    // The cancellation cleanup caught only RuntimeException | Error, so a close handler's undeclared checked exception (which
    // close() rethrows unchanged) escaped Future.cancel(), which has no failure channel for cleanup.
    @Test
    void cancel_beforeExecution_handlerThrowsUndeclaredCheckedException_cancelStillReturnsNormally() throws Exception {
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final AtomicInteger callbackCalls = new AtomicInteger();
        final AtomicInteger connectionReleases = new AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet).onClose(() -> throwUndeclared(new java.io.IOException("handler failed with a checked exception")));
        final var future = query.runAsync(q -> callbackCalls.incrementAndGet(), scheduled::set);

        assertTrue(future.cancel(false));
        scheduled.get().run();

        assertTrue(future.isCancelled());
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        assertEquals(0, callbackCalls.get());
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void asyncSubmission_throwsAfterWorkerClaimsOwnership_doesNotCloseActiveQuery(final boolean useRunAsync) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery pq = new PreparedQuery(stmt);

        final CountDownLatch workerStarted = new CountDownLatch(1);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final AtomicBoolean closedWhileRunning = new AtomicBoolean(true);
        final AtomicReference<Thread> workerRef = new AtomicReference<>();
        final RuntimeException postSubmitFailure = new RuntimeException("executor threw after dispatching worker");

        final Executor throwingAfterStartExecutor = command -> {
            final Thread worker = new Thread(command, "async-worker-claimed-ownership");
            workerRef.set(worker);
            worker.start();
            try {
                assertTrue(workerStarted.await(2, TimeUnit.SECONDS));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            throw postSubmitFailure;
        };

        final RuntimeException thrown;
        if (useRunAsync) {
            thrown = assertThrows(RuntimeException.class, () -> pq.runAsync(q -> {
                workerStarted.countDown();
                try {
                    assertTrue(releaseWorker.await(2, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                closedWhileRunning.set(q.isClosed);
            }, throwingAfterStartExecutor));
        } else {
            thrown = assertThrows(RuntimeException.class, () -> pq.callAsync(q -> {
                workerStarted.countDown();
                try {
                    assertTrue(releaseWorker.await(2, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                closedWhileRunning.set(q.isClosed);
                return "ok";
            }, throwingAfterStartExecutor));
        }

        assertSame(postSubmitFailure, thrown);
        // The worker already claimed ownership; submitting thread MUST NOT close the active query.
        assertFalse(pq.isClosed);
        verify(stmt, never()).close();

        releaseWorker.countDown();
        workerRef.get().join(TimeUnit.SECONDS.toMillis(2));
        assertFalse(workerRef.get().isAlive());
        assertFalse(closedWhileRunning.get(), "query must remain open while worker is still executing");
        assertTrue(pq.isClosed, "worker must close query upon completion");
        verify(stmt, times(1)).close();
    }

    @Test
    void asyncSubmission_throwsBeforeWorkerStarts_closesQueryAndNeutralizesTask() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery pq = new PreparedQuery(stmt);
        final AtomicReference<Runnable> capturedTask = new AtomicReference<>();
        final AtomicInteger actionCalls = new AtomicInteger();
        final RejectedExecutionException rejected = new RejectedExecutionException("queue full");

        final Executor rejectingExecutor = command -> {
            capturedTask.set(command);
            throw rejected;
        };

        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> pq.callAsync(q -> {
            actionCalls.incrementAndGet();
            return "never";
        }, rejectingExecutor)));

        assertTrue(pq.isClosed);
        verify(stmt, times(1)).close();
        assertNotNull(capturedTask.get());

        // Even if the rejected task is later executed manually, detach() neutralized it.
        capturedTask.get().run();
        assertEquals(0, actionCalls.get());
        verify(stmt, times(1)).close();
    }

    @Test
    void asyncCancel_donePropagatesVirtualMachineError() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final OutOfMemoryError vme = new OutOfMemoryError("simulated OOM during cancel close");
        final PreparedQuery pq = new PreparedQuery(stmt).onClose(() -> {
            throw vme;
        });

        final Executor deferringExecutor = command -> {
            // Do not run; keep pending so cancel(false) runs done() on caller thread.
        };

        final ContinuableFuture<String> future = pq.callAsync(q -> "never", deferringExecutor);

        assertSame(vme, assertThrows(OutOfMemoryError.class, () -> future.cancel(false)));
        assertTrue(pq.isClosed);
        verify(stmt, times(1)).close();
    }

    // An executor that throws a checked exception undeclared (Kotlin, a sneaky throw) bypassed the RuntimeException | Error
    // catches of the submission: the query (and a data-source query's connection) was left open, and the retained task
    // still ran the callback.
    //
    // Only the Executor overloads are exercised. The default-executor overloads callAsync(fn)/runAsync(consumer) submit to
    // JdbcUtil.asyncExecutor, a static final AsyncExecutor shared by the whole JVM; it cannot be replaced from a test, and making
    // its pool throw on submission (e.g. a throwing ThreadFactory or rejection handler) would change global state that other
    // tests use, and only throws while the pool still creates core threads. Both overloads share submitAsyncTask and the same
    // catch (Throwable) / closeAfterFailedAsyncSubmission code as the Executor overloads, which these tests pin.
    @ParameterizedTest(name = "returnsValue={0}")
    @ValueSource(booleans = { false, true })
    void async_executorThrowsUndeclaredCheckedException_closesQueryAndDetachesTheTask(final boolean returnsValue) throws Exception {
        final java.io.IOException submissionFailure = new java.io.IOException("executor failed with a checked exception");
        final AtomicReference<Runnable> retained = new AtomicReference<>();
        final AtomicInteger callbackCalls = new AtomicInteger();
        final AtomicInteger connectionReleases = new AtomicInteger();
        final java.util.concurrent.Executor executor = task -> {
            retained.set(task);
            throwUndeclared(submissionFailure);
        };
        query.onClose(connectionReleases::incrementAndGet);

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            if (returnsValue) {
                query.callAsync(q -> callbackCalls.incrementAndGet(), executor);
            } else {
                query.runAsync(q -> {
                    callbackCalls.incrementAndGet();
                }, executor);
            }
        });

        assertSame(submissionFailure, thrown);
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();

        retained.get().run();

        assertEquals(0, callbackCalls.get());
    }

    // With closeAfterExecution(false) the caller keeps ownership of the query: a failed submission must leave it open (no
    // close handler runs), keep the undeclared checked exception primary, and still detach the task the executor retained.
    @ParameterizedTest(name = "returnsValue={0}")
    @ValueSource(booleans = { false, true })
    void async_executorThrowsUndeclaredCheckedException_withoutCloseAfterExecution_keepsQueryOpenAndDetachesTheTask(final boolean returnsValue)
            throws Exception {
        final java.io.IOException submissionFailure = new java.io.IOException("executor failed with a checked exception");
        final AtomicReference<Runnable> retained = new AtomicReference<>();
        final AtomicInteger callbackCalls = new AtomicInteger();
        final AtomicInteger connectionReleases = new AtomicInteger();
        final java.util.concurrent.Executor executor = task -> {
            retained.set(task);
            throwUndeclared(submissionFailure);
        };
        query.closeAfterExecution(false).onClose(connectionReleases::incrementAndGet);

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            if (returnsValue) {
                query.callAsync(q -> callbackCalls.incrementAndGet(), executor);
            } else {
                query.runAsync(q -> {
                    callbackCalls.incrementAndGet();
                }, executor);
            }
        });

        assertSame(submissionFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertFalse(query.isClosed);
        assertEquals(0, connectionReleases.get());
        verify(preparedStatement, never()).close();

        retained.get().run();

        assertEquals(0, callbackCalls.get());
        assertFalse(query.isClosed);
        assertEquals(0, connectionReleases.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cancel_runningCallbackDefersCloseUntilItExits(final boolean mayInterrupt) throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Thread> worker = new AtomicReference<>();
        final var future = query.runAsync(q -> {
            started.countDown();
            boolean interrupted = false;
            try {
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (final InterruptedException e) {
                        // Keep the callback running after cancel(true) to check that cleanup waits for its exit.
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }, task -> {
            final Thread thread = new Thread(task, "query-cancellation-test");
            worker.set(thread);
            thread.start();
        });

        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(future.cancel(mayInterrupt));
            assertTrue(future.isCancelled());
            assertFalse(query.isClosed);
            verify(preparedStatement, never()).close();
        } finally {
            release.countDown();
            worker.get().join(5000);
        }

        assertFalse(worker.get().isAlive());
        assertTrue(query.isClosed);
        verify(preparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cancel_beforeExecutionRespectsAutomaticClosePolicy(final boolean closeAutomatically) throws Exception {
        final AtomicReference<Runnable> scheduled = new AtomicReference<>();
        final AtomicInteger callbackCalls = new AtomicInteger();
        query.closeAfterExecution(closeAutomatically);
        final var future = query.runAsync(q -> callbackCalls.incrementAndGet(), scheduled::set);

        try {
            assertTrue(future.cancel(true));
            scheduled.get().run();
            assertEquals(0, callbackCalls.get());
            assertEquals(closeAutomatically, query.isClosed);
            verify(preparedStatement, times(closeAutomatically ? 1 : 0)).close();
        } finally {
            query.close();
        }
    }

    static final class CoordinatedCloseQuery extends AbstractQuery<PreparedStatement, CoordinatedCloseQuery> {
        final CountDownLatch stateChecked = new CountDownLatch(1);
        final CountDownLatch continueRegistration = new CountDownLatch(1);

        CoordinatedCloseQuery(final PreparedStatement stmt) {
            super(stmt);
        }

        @Override
        void assertNotClosed() {
            super.assertNotClosed();
            if (!Thread.holdsLock(this)) {
                return;
            }
            stateChecked.countDown();

            try {
                continueRegistration.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    // -------------------------------------------------------------------------
    // RuntimeException / Error handling during statement property resets on close
    // -------------------------------------------------------------------------

    @Test
    public void testClose_RuntimeExceptionFromFirstResetDoesNotSkipRemainingResets() throws SQLException {
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(preparedStatement.getFetchSize()).thenReturn(10);
        when(preparedStatement.getMaxFieldSize()).thenReturn(100);
        when(preparedStatement.getQueryTimeout()).thenReturn(30);
        when(preparedStatement.getMaxRows()).thenReturn(50);
        doThrow(new IllegalStateException("driver failed to reset fetch direction")).when(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);

        query.setFetchDirection(FetchDirection.FORWARD).setFetchSize(500).setMaxFieldSize(512).setQueryTimeout(60).setMaxRows(200);

        assertDoesNotThrow(() -> query.close());

        verify(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);
        verify(preparedStatement).setFetchSize(10);
        verify(preparedStatement).setMaxFieldSize(100);
        verify(preparedStatement).setQueryTimeout(30);
        verify(preparedStatement).setMaxRows(50);
        verify(preparedStatement).close();
    }

    @Test
    public void testClose_RuntimeExceptionFromEveryResetIsSwallowedAndCloseHandlerRuns() throws SQLException {
        when(preparedStatement.getFetchSize()).thenReturn(10);
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);
        doThrow(new IllegalStateException("driver failed to reset fetch size")).when(preparedStatement).setFetchSize(10);
        doThrow(new UnsupportedOperationException("driver failed to reset large max rows")).when(preparedStatement).setLargeMaxRows(75L);
        final AtomicInteger closeHandlerCalls = new AtomicInteger();

        query.setFetchSize(500).setLargeMaxRows(1000L).onClose(closeHandlerCalls::incrementAndGet);

        assertDoesNotThrow(() -> query.close());

        verify(preparedStatement).setLargeMaxRows(75L);
        verify(preparedStatement).close();
        assertEquals(1, closeHandlerCalls.get());
    }

    @Test
    public void testClose_ErrorFromResetStillPropagates() throws SQLException {
        when(preparedStatement.getQueryTimeout()).thenReturn(30);
        final AssertionError failure = new AssertionError("fatal reset failure");
        doThrow(failure).when(preparedStatement).setQueryTimeout(30);

        query.setQueryTimeout(60);

        assertSame(failure, assertThrows(AssertionError.class, () -> query.close()));
        verify(preparedStatement).close();
    }

    // -------------------------------------------------------------------------
    // Undeclared checked exceptions on close / reset / stream cleanup
    // -------------------------------------------------------------------------

    private static <T> T throwUndeclaredValue(final Throwable failure) {
        throwUndeclared(failure);
        return null;
    }

    @ParameterizedTest(name = "failing reset: {0}")
    @ValueSource(strings = { "fetchDirection", "fetchSize", "maxFieldSize", "queryTimeout", "maxRows", "largeMaxRows" })
    void close_resetThrowsUndeclaredCheckedException_runsRemainingResetsClosesStatementAndRunsHandler(final String failingReset) throws SQLException {
        final IOException resetFailure = new IOException("reset failed, undeclared");
        final boolean large = "largeMaxRows".equals(failingReset);
        final AtomicInteger connectionReleases = new AtomicInteger();
        when(preparedStatement.getFetchDirection()).thenReturn(ResultSet.FETCH_REVERSE);
        when(preparedStatement.getFetchSize()).thenReturn(100);
        when(preparedStatement.getMaxFieldSize()).thenReturn(200);
        when(preparedStatement.getQueryTimeout()).thenReturn(30);
        when(preparedStatement.getMaxRows()).thenReturn(50);
        when(preparedStatement.getLargeMaxRows()).thenReturn(75L);

        query.setFetchDirection(FetchDirection.FORWARD).setFetchSize(500).setMaxFieldSize(400).setQueryTimeout(60);

        if (large) {
            query.setLargeMaxRows(500L);
        } else {
            query.setMaxRows(500);
        }

        query.onClose(connectionReleases::incrementAndGet);

        final Answer<Object> fail = invocation -> {
            throw resetFailure;
        };

        switch (failingReset) {
            case "fetchDirection" -> doAnswer(fail).when(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);
            case "fetchSize" -> doAnswer(fail).when(preparedStatement).setFetchSize(100);
            case "maxFieldSize" -> doAnswer(fail).when(preparedStatement).setMaxFieldSize(200);
            case "queryTimeout" -> doAnswer(fail).when(preparedStatement).setQueryTimeout(30);
            case "maxRows" -> doAnswer(fail).when(preparedStatement).setMaxRows(50);
            default -> doAnswer(fail).when(preparedStatement).setLargeMaxRows(75L);
        }

        assertDoesNotThrow(query::close);

        verify(preparedStatement).setFetchDirection(ResultSet.FETCH_REVERSE);
        verify(preparedStatement).setFetchSize(100);
        verify(preparedStatement).setMaxFieldSize(200);
        verify(preparedStatement).setQueryTimeout(30);

        if (large) {
            verify(preparedStatement).setLargeMaxRows(75L);
        } else {
            verify(preparedStatement).setMaxRows(50);
        }

        verify(preparedStatement).close();
        assertEquals(1, connectionReleases.get());
        assertTrue(query.isClosed);
        assertEquals(0, resetFailure.getSuppressed().length);
    }

    @Test
    void close_resetThrowsUndeclaredInterruptedException_restoresInterruptStatus() throws SQLException {
        final AtomicInteger connectionReleases = new AtomicInteger();
        when(preparedStatement.getFetchSize()).thenReturn(100);
        query.setFetchSize(500).onClose(connectionReleases::incrementAndGet);
        doAnswer(invocation -> {
            throw new InterruptedException("interrupted while resetting");
        }).when(preparedStatement).setFetchSize(100);

        try {
            assertDoesNotThrow(query::close);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(preparedStatement).close();
        assertEquals(1, connectionReleases.get());
    }

    @ParameterizedTest(name = "handlerFails={0}")
    @ValueSource(booleans = { false, true })
    void close_closeStatementThrowsUndeclaredCheckedException_runsHandlerAndKeepsItPrimary(final boolean handlerFails) {
        final IOException cleanupFailure = new IOException("statement cleanup failed, undeclared");
        final IllegalStateException handlerFailure = new IllegalStateException("close handler failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        final FailingCleanupQuery failingQuery = new FailingCleanupQuery(preparedStatement, cleanupFailure);
        failingQuery.onClose(() -> {
            connectionReleases.incrementAndGet();

            if (handlerFails) {
                throw handlerFailure;
            }
        });

        assertSame(cleanupFailure, assertThrows(Throwable.class, failingQuery::close));

        assertEquals(1, connectionReleases.get());
        assertArrayEquals(handlerFails ? new Throwable[] { handlerFailure } : new Throwable[0], cleanupFailure.getSuppressed());
        assertDoesNotThrow(failingQuery::close);
    }

    static final class FailingCleanupQuery extends AbstractQuery<PreparedStatement, FailingCleanupQuery> {
        private final Throwable cleanupFailure;

        FailingCleanupQuery(final PreparedStatement stmt, final Throwable cleanupFailure) {
            super(stmt);
            this.cleanupFailure = cleanupFailure;
        }

        @Override
        protected void closeStatement() {
            super.closeStatement();
            throwUndeclared(cleanupFailure);
        }
    }

    @ParameterizedTest(name = "{0}, {2}, autoClose={3}")
    @MethodSource("streamTraversalFailures")
    void stream_undeclaredCheckedTraversalFailure_closesAndStaysPrimaryOverCloseHandlerFailure(final String operationName,
            final Throwables.BiFunction<TestQuery, IOException, com.landawn.abacus.util.stream.Stream<?>, SQLException> streamFactory,
            final Consumption consumption, final boolean autoClose) throws SQLException {
        final IOException traversalFailure = new IOException("row mapping failed, undeclared");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        final ResultSet rs = mockSimpleResultSet();
        when(rs.next()).thenReturn(true);
        when(preparedStatement.executeQuery()).thenReturn(rs);
        query.closeAfterExecution(autoClose).onClose(() -> {
            throw cleanup;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> consumption.consume(streamFactory.apply(query, traversalFailure)));

        assertSame(traversalFailure, thrown);
        assertArrayEquals(autoClose ? new Throwable[] { cleanup } : new Throwable[0], thrown.getSuppressed());
        assertEquals(autoClose, query.isClosed);
        verify(rs).close();

        if (!autoClose) {
            assertSame(cleanup, assertThrows(IllegalStateException.class, query::close));
        }
    }

    private static Stream<Arguments> streamTraversalFailures() {
        return Stream
                .<Arguments> of(
                        Arguments.of("stream(rowMapper)",
                                (Throwables.BiFunction<TestQuery, IOException, com.landawn.abacus.util.stream.Stream<?>, SQLException>) (q, e) -> q
                                        .stream(rs -> throwUndeclaredValue(e))),
                        Arguments.of("stream(biRowMapper)",
                                (Throwables.BiFunction<TestQuery, IOException, com.landawn.abacus.util.stream.Stream<?>, SQLException>) (q, e) -> q
                                        .stream((rs, labels) -> throwUndeclaredValue(e))),
                        Arguments
                                .of("stream(rowFilter,rowMapper)",
                                        (Throwables.BiFunction<TestQuery, IOException, com.landawn.abacus.util.stream.Stream<?>, SQLException>) (q, e) -> q
                                                .stream(rs -> throwUndeclaredValue(e), rs -> "x")))
                .flatMap(AbstractQueryLifecycleTest::withConsumptionAndAutoClose);
    }

    @ParameterizedTest(name = "{0}, {2}, autoClose={3}")
    @MethodSource("streamExecutionFailures")
    void stream_executionThrowsUndeclaredCheckedException_closesAndStaysPrimaryOverCloseHandlerFailure(final String operationName,
            final Throwables.Function<TestQuery, com.landawn.abacus.util.stream.Stream<?>, SQLException> streamFactory, final Consumption consumption,
            final boolean autoClose) throws SQLException {
        final IOException executionFailure = new IOException("execution failed, undeclared");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        doAnswer(invocation -> {
            throw executionFailure;
        }).when(preparedStatement).executeQuery();
        doAnswer(invocation -> {
            throw executionFailure;
        }).when(preparedStatement).execute();
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
        query.closeAfterExecution(autoClose).onClose(() -> {
            throw cleanup;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> consumption.consume(streamFactory.apply(query)));

        assertSame(executionFailure, thrown);
        assertArrayEquals(autoClose ? new Throwable[] { cleanup } : new Throwable[0], thrown.getSuppressed());
        assertEquals(autoClose, query.isClosed);

        if (autoClose) {
            verify(preparedStatement).close();
        } else {
            verify(preparedStatement, never()).close();
            assertSame(cleanup, assertThrows(IllegalStateException.class, query::close));
        }
    }

    private static Stream<Arguments> streamExecutionFailures() {
        return Stream
                .<Arguments> of(
                        Arguments.of("stream()", (Throwables.Function<TestQuery, com.landawn.abacus.util.stream.Stream<?>, SQLException>) TestQuery::stream),
                        Arguments.of("stream(rowMapper)",
                                (Throwables.Function<TestQuery, com.landawn.abacus.util.stream.Stream<?>, SQLException>) q -> q.stream(rs -> rs.getString(1))),
                        Arguments.of("streamAllResultSets",
                                (Throwables.Function<TestQuery, com.landawn.abacus.util.stream.Stream<?>, SQLException>) q -> q
                                        .streamAllResultSets((Jdbc.ResultExtractor<Integer>) rs -> 1)))
                .flatMap(AbstractQueryLifecycleTest::withConsumptionAndAutoClose);
    }

    private static Stream<Arguments> withConsumptionAndAutoClose(final Arguments arguments) {
        return Stream.of(Consumption.values())
                .flatMap(consumption -> Stream.of(false, true).map(autoClose -> Arguments.of(arguments.get()[0], arguments.get()[1], consumption, autoClose)));
    }

    enum Consumption {
        TO_LIST, ITERATOR;

        void consume(final com.landawn.abacus.util.stream.Stream<?> stream) {
            if (this == TO_LIST) {
                stream.toList();
            } else {
                stream.iterator().next();
            }
        }
    }

    @Test
    void query2ResultSets_streamingDrainThrowsUndeclaredCheckedException_isSuppressedOnTheExtractionFailure() throws SQLException {
        final SQLException extractionFailure = new SQLException("extraction failed");
        final IOException drainFailure = new IOException("reading the remaining streamed results failed, undeclared");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        final ResultSet rs1 = mockSimpleResultSet();
        mockConnectorJStreaming();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getMoreResults()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1).thenAnswer(invocation -> {
            throw drainFailure;
        });
        query.onClose(connectionReleases::incrementAndGet).onClose(() -> {
            throw cleanup;
        });

        final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((rs, labels) -> {
            throw extractionFailure;
        }, (rs, labels) -> "second"));

        assertSame(extractionFailure, thrown);
        assertArrayEquals(new Throwable[] { drainFailure, cleanup }, thrown.getSuppressed());
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
    }

    @Test
    void query2ResultSets_streamingDrainThrowsUndeclaredCheckedException_isThrownAndClosesQuery() throws SQLException {
        final IOException drainFailure = new IOException("reading the remaining streamed results failed, undeclared");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        final ResultSet rs1 = mockSimpleResultSet();
        final ResultSet rs2 = mockSimpleResultSet();
        mockConnectorJStreaming();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getMoreResults()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1, rs2).thenAnswer(invocation -> {
            throw drainFailure;
        });
        query.onClose(connectionReleases::incrementAndGet).onClose(() -> {
            throw cleanup;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> query.query2ResultSets((rs, labels) -> "first", (rs, labels) -> "second"));

        assertSame(drainFailure, thrown);
        assertArrayEquals(new Throwable[] { cleanup }, thrown.getSuppressed());
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
    }

    @Test
    void streamAllResultSets_closedEarly_streamingDrainThrowsUndeclaredCheckedException_isThrownAndClosesQuery() throws SQLException {
        final IOException drainFailure = new IOException("reading the remaining streamed results failed, undeclared");
        final IllegalStateException cleanup = new IllegalStateException("close handler failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        final ResultSet rs1 = mockSimpleResultSet();
        mockConnectorJStreaming();
        when(preparedStatement.execute()).thenReturn(true);
        when(preparedStatement.getMoreResults()).thenReturn(true);
        when(preparedStatement.getResultSet()).thenReturn(rs1).thenAnswer(invocation -> {
            throw drainFailure;
        });
        query.onClose(connectionReleases::incrementAndGet).onClose(() -> {
            throw cleanup;
        });

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            try (com.landawn.abacus.util.stream.Stream<String> results = query.streamAllResultSets((Jdbc.ResultExtractor<String>) rs -> "first")) {
                assertEquals("first", results.iterator().next());
            }
        });

        assertSame(drainFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { cleanup }, drainFailure.getSuppressed());
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
    }

    private void mockConnectorJStreaming() throws SQLException {
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData databaseMetaData = mock(DatabaseMetaData.class);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.getDriverName()).thenReturn("MySQL Connector/J");
        when(preparedStatement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(preparedStatement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(preparedStatement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(preparedStatement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet mockSimpleResultSet() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("c");
        return rs;
    }

    // -------------------------------------------------------------------------
    // Invalid entity class arguments close the query before execution
    // -------------------------------------------------------------------------

    public static class DatasetRow {
        private int id;
        private String name;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Nested
    class InvalidClassArgumentClose {
        private static void runEntityMethod(final AbstractQuery<?, ?> q, final int method, final Class<?> cls) throws SQLException {
            switch (method) {
                case 0 -> q.query(cls);
                case 1 -> q.queryThenApply(cls, dataset -> dataset);
                case 2 -> q.queryThenAccept(cls, dataset -> {
                });
                default -> q.foreach(cls, row -> {
                });
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void nonBeanClassClosesTheQueryBeforeItRuns(final boolean closeAfterExecution) throws SQLException {
            for (int method = 0; method < 4; method++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final AtomicInteger handlerRuns = new AtomicInteger();
                final TestQuery q = new TestQuery(stmt).closeAfterExecution(closeAfterExecution).onClose(handlerRuns::incrementAndGet);
                final int m = method;

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class),
                        "method " + method);

                assertTrue(thrown.getMessage().contains("not a valid entity class"), thrown.getMessage());
                assertTrue(q.isClosed, "method " + method);
                assertEquals(1, handlerRuns.get(), "method " + method);
                verify(stmt).close();
                verify(stmt, never()).executeQuery();
                verify(stmt, never()).execute();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void beanClassWithInvalidPropertyMetadataClosesTheQueryBeforeItRuns(final boolean closeAfterExecution) throws SQLException {
            for (int method = 0; method < 4; method++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final AtomicInteger handlerRuns = new AtomicInteger();
                final TestQuery q = new TestQuery(stmt).closeAfterExecution(closeAfterExecution).onClose(handlerRuns::incrementAndGet);
                final int m = method;

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                        () -> runEntityMethod(q, m, AbstractQueryStreamTest.BlankPaddedColumnBean.class), "method " + method);

                assertTrue(thrown.getMessage().contains("whitespace"), thrown.getMessage());
                assertTrue(q.isClosed, "method " + method);
                assertEquals(1, handlerRuns.get(), "method " + method);
                verify(stmt).close();
                verify(stmt, never()).executeQuery();
                verify(stmt, never()).execute();
            }
        }

        @Test
        void nullCallbackIsReportedBeforeInvalidPropertyMetadata() throws SQLException {
            final TestQuery nullFunction = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException functionFailure = assertThrows(IllegalArgumentException.class, () -> nullFunction
                    .queryThenApply(AbstractQueryStreamTest.BlankPaddedColumnBean.class, (Throwables.Function<Dataset, Object, RuntimeException>) null));
            assertTrue(functionFailure.getMessage().contains("func"), functionFailure.getMessage());
            assertTrue(nullFunction.isClosed);

            final TestQuery nullConsumer = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException consumerFailure = assertThrows(IllegalArgumentException.class, () -> nullConsumer
                    .queryThenAccept(AbstractQueryStreamTest.BlankPaddedColumnBean.class, (Throwables.Consumer<Dataset, RuntimeException>) null));
            assertTrue(consumerFailure.getMessage().contains("consumer"), consumerFailure.getMessage());
            assertTrue(nullConsumer.isClosed);

            final TestQuery nullForeachConsumer = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException foreachFailure = assertThrows(IllegalArgumentException.class,
                    () -> nullForeachConsumer.foreach(AbstractQueryStreamTest.BlankPaddedColumnBean.class, null));
            assertTrue(foreachFailure.getMessage().contains("rowConsumer"), foreachFailure.getMessage());
            assertTrue(nullForeachConsumer.isClosed);

            for (int method = 0; method < 4; method++) {
                final TestQuery closed = new TestQuery(mock(PreparedStatement.class));
                closed.close();
                final int m = method;
                assertThrows(IllegalStateException.class, () -> runEntityMethod(closed, m, AbstractQueryStreamTest.BlankPaddedColumnBean.class),
                        "method " + method);
            }
        }

        @Test
        void closeFailureIsSuppressedOnTheNonBeanClassFailure() throws SQLException {
            for (int method = 0; method < 4; method++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + method);
                doThrow(closeFailure).when(stmt).close();
                final TestQuery q = new TestQuery(stmt);
                final int m = method;

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class),
                        "method " + method);

                assertTrue(q.isClosed, "method " + method);
                assertTrue(Arrays.asList(thrown.getSuppressed()).contains(closeFailure), "method " + method);
            }
        }

        @Test
        void validationOrderIsClosedThenNullArgumentsThenClassMetadata() throws SQLException {
            final TestQuery nullClass = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException nullClassFailure = assertThrows(IllegalArgumentException.class,
                    () -> nullClass.queryThenApply((Class<?>) null, dataset -> dataset));
            assertTrue(nullClassFailure.getMessage().contains("entityClassForExtractor"), nullClassFailure.getMessage());
            assertTrue(nullClass.isClosed);

            final TestQuery nonBeanAndNullFunction = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException nullFunctionFailure = assertThrows(IllegalArgumentException.class,
                    () -> nonBeanAndNullFunction.queryThenApply(String.class, (Throwables.Function<Dataset, Object, RuntimeException>) null));
            assertTrue(nullFunctionFailure.getMessage().contains("func"), nullFunctionFailure.getMessage());
            assertTrue(nonBeanAndNullFunction.isClosed);

            final TestQuery nonBeanAndNullConsumer = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException nullConsumerFailure = assertThrows(IllegalArgumentException.class,
                    () -> nonBeanAndNullConsumer.queryThenAccept(String.class, (Throwables.Consumer<Dataset, RuntimeException>) null));
            assertTrue(nullConsumerFailure.getMessage().contains("consumer"), nullConsumerFailure.getMessage());
            assertTrue(nonBeanAndNullConsumer.isClosed);

            final TestQuery nonBeanWithFunction = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException classFailure = assertThrows(IllegalArgumentException.class,
                    () -> nonBeanWithFunction.queryThenApply(String.class, dataset -> dataset));
            assertTrue(classFailure.getMessage().contains("not a valid entity class"), classFailure.getMessage());
            assertTrue(nonBeanWithFunction.isClosed);

            final TestQuery beanAndNullFunction = new TestQuery(mock(PreparedStatement.class));
            final IllegalArgumentException functionFailure = assertThrows(IllegalArgumentException.class,
                    () -> beanAndNullFunction.queryThenApply(DatasetRow.class, (Throwables.Function<Dataset, Object, RuntimeException>) null));
            assertTrue(functionFailure.getMessage().contains("func"), functionFailure.getMessage());
            assertTrue(beanAndNullFunction.isClosed);

            for (int method = 0; method < 4; method++) {
                final TestQuery closed = new TestQuery(mock(PreparedStatement.class));
                closed.close();
                final int m = method;
                assertThrows(IllegalStateException.class, () -> runEntityMethod(closed, m, String.class), "method " + method);
            }
        }

        @Test
        void beanClassStillRunsTheQuery() throws SQLException {
            for (int method = 0; method < 3; method++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final ResultSet rs = mock(ResultSet.class);
                final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
                when(metaData.getColumnCount()).thenReturn(2);
                when(metaData.getColumnLabel(1)).thenReturn("id");
                when(metaData.getColumnLabel(2)).thenReturn("name");
                when(rs.getMetaData()).thenReturn(metaData);
                when(rs.next()).thenReturn(true, false);
                when(rs.getInt(1)).thenReturn(7);
                when(rs.getString(2)).thenReturn("seven");
                when(stmt.executeQuery()).thenReturn(rs);
                final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);
                final List<Dataset> datasets = new ArrayList<>();

                switch (method) {
                    case 0 -> datasets.add(q.query(DatasetRow.class));
                    case 1 -> datasets.add(q.queryThenApply(DatasetRow.class, dataset -> dataset));
                    default -> q.queryThenAccept(DatasetRow.class, datasets::add);
                }

                assertEquals(1, datasets.size(), "method " + method);
                assertEquals(1, datasets.get(0).size(), "method " + method);
                assertEquals(List.of("id", "name"), datasets.get(0).columnNames(), "method " + method);
                assertEquals(Integer.valueOf(7), datasets.get(0).get(0, 0), "method " + method);
                assertEquals("seven", datasets.get(0).get(0, 1), "method " + method);
                assertFalse(q.isClosed, "method " + method);
                q.close();
            }
        }

        private static DataSource countingDataSource(final DataSource delegate, final AtomicInteger openConnections) {
            return (DataSource) Proxy.newProxyInstance(AbstractQueryLifecycleTest.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (proxy, method, args) -> {
                        try {
                            if (!"getConnection".equals(method.getName())) {
                                return method.invoke(delegate, args);
                            }

                            final Connection conn = (Connection) method.invoke(delegate, args);
                            openConnections.incrementAndGet();

                            return Proxy.newProxyInstance(AbstractQueryLifecycleTest.class.getClassLoader(), new Class<?>[] { Connection.class },
                                    (connProxy, connMethod, connArgs) -> {
                                        if ("close".equals(connMethod.getName()) && !conn.isClosed()) {
                                            openConnections.decrementAndGet();
                                        }

                                        try {
                                            return connMethod.invoke(conn, connArgs);
                                        } catch (final InvocationTargetException e) {
                                            throw e.getCause();
                                        }
                                    });
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        @Test
        void nonBeanClassReleasesTheConnectionOfADataSourceQuery() throws SQLException {
            final JdbcDataSource h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:aq_invalid_class_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            final AtomicInteger openConnections = new AtomicInteger();
            final DataSource ds = countingDataSource(h2, openConnections);

            try {
                try (Connection conn = h2.getConnection();
                     Statement st = conn.createStatement()) {
                    st.execute("CREATE TABLE aq_row (id INT PRIMARY KEY, name VARCHAR(20))");
                    st.execute("INSERT INTO aq_row VALUES (1, 'a'), (2, 'b')");
                }

                for (int method = 0; method < 4; method++) {
                    final PreparedQuery q = JdbcUtil.prepareQuery(ds, "SELECT id, name FROM aq_row ORDER BY id");
                    assertEquals(1, openConnections.get(), "method " + method);
                    final int m = method;

                    assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class), "method " + method);

                    assertTrue(q.isClosed, "method " + method);
                    assertEquals(0, openConnections.get(), "method " + method);
                }

                assertEquals(2, JdbcUtil.prepareQuery(ds, "SELECT id, name FROM aq_row ORDER BY id").query(DatasetRow.class).size());
                assertEquals(0, openConnections.get());
            } finally {
                try (Connection conn = h2.getConnection();
                     Statement st = conn.createStatement()) {
                    st.execute("SHUTDOWN");
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cleanup interrupt-status restoration
    // -------------------------------------------------------------------------

    @Nested
    class CleanupInterruptRestore {

        @AfterEach
        void clearInterruptFlag() {
            Thread.interrupted();
        }

        private static PreparedStatement statementFailingAfterAnUpdateCount(final SQLException advanceFailure, final Throwable drainFailure)
                throws SQLException {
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

        @Test
        void interruptedDrainKeptAsSuppressedRestoresTheInterruptStatus() throws SQLException {
            final SQLException advanceFailure = new SQLException("advance failed");
            final InterruptedException drainFailure = new InterruptedException("getMoreResults");
            final PreparedStatement stmt = statementFailingAfterAnUpdateCount(advanceFailure, drainFailure);
            final PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false);

            final SQLException thrown = assertThrows(SQLException.class, () -> pq.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2"));

            assertSame(advanceFailure, thrown);
            assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
            verify(stmt, times(2)).getMoreResults();
            assertFalse(pq.isClosed);
        }

        @Test
        void otherDrainFailureKeptAsSuppressedDoesNotInterrupt() throws SQLException {
            final SQLException advanceFailure = new SQLException("advance failed");
            final SQLException drainFailure = new SQLException("drain failed");
            final PreparedQuery pq = new PreparedQuery(statementFailingAfterAnUpdateCount(advanceFailure, drainFailure)).closeAfterExecution(false);

            final SQLException thrown = assertThrows(SQLException.class, () -> pq.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2"));

            assertSame(advanceFailure, thrown);
            assertArrayEquals(new Throwable[] { drainFailure }, thrown.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void interruptedDrainWithoutPrimaryFailurePropagates() throws SQLException {
            final InterruptedException drainFailure = new InterruptedException("getMoreResults");
            final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, drainFailure);
            final PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false);

            assertSame(drainFailure,
                    assertThrows(InterruptedException.class, () -> pq.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), null)));
            assertFalse(Thread.currentThread().isInterrupted());
            assertFalse(pq.isClosed);
        }

        @Test
        void interruptedCloseHandlerKeptAsSuppressedRestoresTheInterruptStatus() throws SQLException {
            final InterruptedException handlerFailure = new InterruptedException("close handler");
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException executionFailure = new SQLException("execute failed");
            when(stmt.executeUpdate()).thenThrow(executionFailure);
            final PreparedQuery pq = new PreparedQuery(stmt).onClose(() -> throwUndeclared(handlerFailure));

            final SQLException thrown = assertThrows(SQLException.class, pq::update);

            assertSame(executionFailure, thrown);
            assertArrayEquals(new Throwable[] { handlerFailure }, thrown.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(pq.isClosed);
            verify(stmt).close();
        }

        @Test
        void closeSuppressingFailureRestoresTheInterruptStatusOnlyForAnInterruptedException() throws SQLException {
            final InterruptedException handlerFailure = new InterruptedException("close handler");
            final PreparedQuery pq = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(handlerFailure));
            final IllegalStateException primary = new IllegalStateException("primary");

            pq.closeSuppressingFailure(primary);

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

        @Test
        void closeSuppressingFailureLeavesTheInterruptStatusForTheRethrownPrimary() throws SQLException {
            final InterruptedException primary = new InterruptedException("primary");
            final PreparedQuery pq = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(primary));

            pq.closeSuppressingFailure(primary);

            assertArrayEquals(new Throwable[0], primary.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
            assertTrue(pq.isClosed);
        }

        @Test
        void closeSuppressingFailureRestoresTheInterruptStatusForADistinctInterruptedException() throws SQLException {
            final InterruptedException primary = new InterruptedException("primary");
            final InterruptedException handlerFailure = new InterruptedException("close handler");
            final PreparedQuery pq = new PreparedQuery(mock(PreparedStatement.class)).onClose(() -> throwUndeclared(handlerFailure));

            pq.closeSuppressingFailure(primary);

            assertArrayEquals(new Throwable[] { handlerFailure }, primary.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
        }

        @Test
        void drainRethrowingThePrimaryInterruptedExceptionDoesNotInterrupt() throws SQLException {
            final InterruptedException primary = new InterruptedException("getMoreResults");
            final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, primary);
            final PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false);

            pq.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), primary);

            assertArrayEquals(new Throwable[0], primary.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
            verify(stmt, atLeastOnce()).getMoreResults();
            assertFalse(pq.isClosed);
        }

        @Test
        void drainFailingWithADistinctInterruptedExceptionRestoresTheInterruptStatus() throws SQLException {
            final InterruptedException primary = new InterruptedException("primary");
            final InterruptedException drainFailure = new InterruptedException("getMoreResults");
            final PreparedStatement stmt = statementFailingAfterAnUpdateCount(null, drainFailure);
            final PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false);

            pq.closeAllResultsAndQueryIfAllowed(JdbcUtil.iterateAllResultSets(stmt, false), primary);

            assertArrayEquals(new Throwable[] { drainFailure }, primary.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
        }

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
            final PreparedQuery pq = new PreparedQuery(statement).onClose(() -> {
                throw handlerFailure;
            });

            assertSame(iteratorFailure,
                    assertThrows(InternalError.class, () -> pq.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(iteratorFailure), read)));

            assertArrayEquals(new Throwable[] { read, handlerFailure }, iteratorFailure.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
            verify(statement).close();
        }

        @Test
        void query2ResultSets_fatalDrainAfterAFailedRead_preservesTheReadFailure() throws SQLException {
            final SQLException read = new SQLException("advance");
            final InternalError drain = new InternalError("drain");
            final PreparedStatement stmt = statementFailingAfterAnUpdateCount(read, drain);
            try (PreparedQuery pq = new PreparedQuery(stmt).closeAfterExecution(false)) {
                assertSame(drain, assertThrows(InternalError.class, () -> pq.query2ResultSets((rs, labels) -> "r1", (rs, labels) -> "r2")));
                assertArrayEquals(new Throwable[] { read }, drain.getSuppressed());
                assertFalse(pq.isClosed);
            }
            verify(stmt).close();
        }

        @Test
        void iteratorCloseRethrowingThePrimaryInterruptedExceptionDoesNotInterrupt() throws SQLException {
            final InterruptedException primary = new InterruptedException("closeResource");
            final PreparedQuery pq = new PreparedQuery(statementWithoutFurtherResults()).closeAfterExecution(false);

            pq.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(primary), primary);

            assertArrayEquals(new Throwable[0], primary.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void iteratorCloseFailingWithADistinctInterruptedExceptionRestoresTheInterruptStatus() throws SQLException {
            final SQLException primary = new SQLException("primary");
            final InterruptedException closeFailure = new InterruptedException("closeResource");
            final PreparedQuery pq = new PreparedQuery(statementWithoutFurtherResults()).closeAfterExecution(false);

            pq.closeAllResultsAndQueryIfAllowed(iteratorFailingOnClose(closeFailure), primary);

            assertArrayEquals(new Throwable[] { closeFailure }, primary.getSuppressed());
            assertTrue(Thread.currentThread().isInterrupted());
        }
    }

    @Test
    void assertNotClosedAfterTransactionCompletionWhileHoldingMonitorWithoutDeferFlagClosesImmediately() throws SQLException {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:aq_sync_tran_close_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try {
            final PreparedQuery pq;
            final SqlTransaction tran = JdbcUtil.beginTransaction(h2);
            try {
                pq = JdbcUtil.prepareQuery(h2, "SELECT 1");
                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }

            synchronized (pq) {
                assertThrows(IllegalStateException.class, pq::list);
            }
            assertTrue(pq.isClosed);
        } finally {
            try (Connection conn = h2.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }
    }

    private static final class TransactionalOnCloseTestQuery extends AbstractQuery<PreparedStatement, TransactionalOnCloseTestQuery> {
        private final SqlTransaction tran;
        private boolean commitAfterOuterCheck = true;

        TransactionalOnCloseTestQuery(final PreparedStatement stmt, final SqlTransaction tran) {
            super(stmt);
            this.tran = tran;
            this.transaction = tran.context();
        }

        @Override
        void assertNotClosed() throws IllegalStateException {
            super.assertNotClosed();
            // Simulate the transaction completing right between onClose's outer check and
            // its synchronized (this) re-check.
            if (commitAfterOuterCheck && !Thread.holdsLock(this)) {
                commitAfterOuterCheck = false;
                tran.commit();
            }
        }
    }
}
