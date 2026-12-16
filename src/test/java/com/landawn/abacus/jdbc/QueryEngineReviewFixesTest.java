/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.OutParamResult;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.TypeReference;
import com.landawn.abacus.util.u;

/**
 * Targeted regression tests for Module 5 (Query Engine) Stage 2 fixes, consistency alignment,
 * performance/memory optimizations, and edge cases across {@link AbstractQuery}, {@link NamedQuery},
 * {@link CallableQuery}, and {@link PositionalBindings}.
 */
@Tag("base-test")
class QueryEngineReviewFixesTest extends TestBase {

    public static class SimpleRow {
        private int id;
        private String name;

        public SimpleRow() {
        }

        public SimpleRow(final int id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    public static class ExtendedRow extends SimpleRow {
        public ExtendedRow(final int id, final String name) {
            super(id, name);
        }
    }

    public static class SiblingRow extends SimpleRow {
        public SiblingRow(final int id, final String name) {
            super(id, name);
        }
    }

    private static final class UnresolvableBatchClass {
    }

    private static final class FlakyTypeValue {
    }

    public static class HolderStreamBean {
        private Optional<InputStream> jdkOptStream;
        private Optional<InputStream> secondOptStream;
        private u.Optional<Reader> abacusOptReader;
        private u.Nullable<InputStream> nullableStream;
        private Holder<Reader> holderReader;
        private Optional<Object> optObjStream;

        public Optional<InputStream> getJdkOptStream() {
            return jdkOptStream;
        }

        public void setJdkOptStream(final Optional<InputStream> jdkOptStream) {
            this.jdkOptStream = jdkOptStream;
        }

        public Optional<InputStream> getSecondOptStream() {
            return secondOptStream;
        }

        public void setSecondOptStream(final Optional<InputStream> secondOptStream) {
            this.secondOptStream = secondOptStream;
        }

        public u.Optional<Reader> getAbacusOptReader() {
            return abacusOptReader;
        }

        public void setAbacusOptReader(final u.Optional<Reader> abacusOptReader) {
            this.abacusOptReader = abacusOptReader;
        }

        public u.Nullable<InputStream> getNullableStream() {
            return nullableStream;
        }

        public void setNullableStream(final u.Nullable<InputStream> nullableStream) {
            this.nullableStream = nullableStream;
        }

        public Holder<Reader> getHolderReader() {
            return holderReader;
        }

        public void setHolderReader(final Holder<Reader> holderReader) {
            this.holderReader = holderReader;
        }

        public Optional<Object> getOptObjStream() {
            return optObjStream;
        }

        public void setOptObjStream(final Optional<Object> optObjStream) {
            this.optObjStream = optObjStream;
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

    // -------------------------------------------------------------------------
    // 1. LocalDate overflow checking across AbstractQuery / NamedQuery / CallableQuery
    // -------------------------------------------------------------------------

    @Test
    void testSetDateLocalDateOverflowClosesQueryAcrossAllQueryTypes() throws SQLException {
        for (final LocalDate outOfRange : List.of(LocalDate.MAX, LocalDate.MIN)) {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            final IllegalArgumentException pqEx = assertThrows(IllegalArgumentException.class, () -> pq.setDate(1, outOfRange));
            assertTrue(pqEx.getMessage().contains("java.sql.Date"));
            assertSame(closeFailure, pqEx.getSuppressed()[0]);
            assertTrue(pq.isClosed);
            verify(ps).close();
            verify(ps, never()).setDate(anyInt(), any());

            for (final String sql : List.of("SELECT :d1, :d2", "SELECT :d1, :d2, :d3, :d4, :d5")) {
                final PreparedStatement nps = mock(PreparedStatement.class);
                final NamedQuery nq = new NamedQuery(nps, ParsedSql.parse(sql));
                final IllegalArgumentException nqEx = assertThrows(IllegalArgumentException.class, () -> nq.setDate("d1", outOfRange));
                assertTrue(nqEx.getMessage().contains("java.sql.Date"));
                assertTrue(nq.isClosed);
                verify(nps).close();
                verify(nps, never()).setDate(anyInt(), any());
            }

            final CallableStatement cs = mock(CallableStatement.class);
            final CallableQuery cq = new CallableQuery(cs);
            final IllegalArgumentException cqEx = assertThrows(IllegalArgumentException.class, () -> cq.setDate("d1", outOfRange));
            assertTrue(cqEx.getMessage().contains("java.sql.Date"));
            assertTrue(cq.isClosed);
            verify(cs).close();
            verify(cs, never()).setDate(anyString(), any());
        }
    }

    @Test
    void extremeLocalDatesUseNativeObjectBindingForDirectRepeatedAndBatchParameters() throws SQLException {
        for (final LocalDate date : List.of(LocalDate.MIN, LocalDate.MAX)) {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (PreparedQuery query = new PreparedQuery(ps)) {
                query.setObject(1, date);
                query.setObjectForIndices(date, 2, 3);
                query.addBatchParameters(List.of(date), LocalDate.class);
                query.addBatchParameters(List.of(date));
            }
            verify(ps, times(3)).setObject(1, date);
            verify(ps).setObject(2, date);
            verify(ps).setObject(3, date);
            verify(ps, times(2)).addBatch();
            verify(ps, never()).setDate(anyInt(), any());
        }
    }

    @Test
    void testSetDateLocalDateValidAndNullBindNormally() throws SQLException {
        final LocalDate valid = LocalDate.of(2026, 6, 15);
        final Date expected = Date.valueOf(valid);

        final PreparedStatement ps = mock(PreparedStatement.class);
        try (PreparedQuery pq = new PreparedQuery(ps)) {
            pq.setDate(1, valid).setDate(2, (LocalDate) null);
        }
        verify(ps).setDate(1, expected);
        verify(ps).setDate(2, null);

        final PreparedStatement nps = mock(PreparedStatement.class);
        try (NamedQuery nq = new NamedQuery(nps, ParsedSql.parse("SELECT :d, :d, :n"))) {
            nq.setDate("d", valid).setDate("n", (LocalDate) null);
        }
        verify(nps).setDate(1, expected);
        verify(nps).setDate(2, expected);
        verify(nps).setDate(3, null);

        final CallableStatement cs = mock(CallableStatement.class);
        try (CallableQuery cq = new CallableQuery(cs)) {
            cq.setDate("d", valid).setDate("n", (LocalDate) null);
        }
        verify(cs).setDate("d", expected);
        verify(cs).setDate("n", null);
    }

    // -------------------------------------------------------------------------
    // 2. AbstractQuery.onClose(Runnable) deadlock fix
    // -------------------------------------------------------------------------

    @Test
    void testOnCloseWhenTransactionCompletesBeforeMonitorReentryDoesNotDeadlock() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        try {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final TransactionalOnCloseTestQuery query = new TransactionalOnCloseTestQuery(stmt, tran);

            final AtomicBoolean heldLockInHandler = new AtomicBoolean(true);
            final AtomicBoolean secondaryThreadAcquiredMonitor = new AtomicBoolean(false);
            final AtomicInteger firstHandlerCalls = new AtomicInteger();
            final AtomicInteger secondHandlerCalls = new AtomicInteger();

            // Register the first handler before commit while commitAfterOuterCheck is still disabled.
            query.commitAfterOuterCheck = false;
            query.onClose(() -> {
                firstHandlerCalls.incrementAndGet();
                heldLockInHandler.set(Thread.holdsLock(query));

                final Thread helper = new Thread(() -> {
                    synchronized (query) {
                        secondaryThreadAcquiredMonitor.set(true);
                    }
                    query.close();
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
            query.commitAfterOuterCheck = true;

            assertThrows(IllegalStateException.class, () -> query.onClose(secondHandlerCalls::incrementAndGet));

            assertFalse(heldLockInHandler.get(), "close handler must run outside synchronized (this)");
            assertTrue(secondaryThreadAcquiredMonitor.get(), "another thread must be able to acquire query monitor during close handler");
            assertEquals(1, firstHandlerCalls.get());
            assertEquals(0, secondHandlerCalls.get());
            assertTrue(query.isClosed);
            verify(stmt, times(1)).close();
        } finally {
            tran.close();
        }
    }

    // -------------------------------------------------------------------------
    // 3. Async submission ownership race & AsyncQueryFutureTask.done() VME
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void testAsyncSubmissionThrowsAfterWorkerClaimsOwnershipDoesNotCloseActiveQuery(final boolean useRunAsync) throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);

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
            thrown = assertThrows(RuntimeException.class, () -> query.runAsync(q -> {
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
            thrown = assertThrows(RuntimeException.class, () -> query.callAsync(q -> {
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
        assertFalse(query.isClosed);
        verify(stmt, never()).close();

        releaseWorker.countDown();
        workerRef.get().join(TimeUnit.SECONDS.toMillis(2));
        assertFalse(workerRef.get().isAlive());
        assertFalse(closedWhileRunning.get(), "query must remain open while worker is still executing");
        assertTrue(query.isClosed, "worker must close query upon completion");
        verify(stmt, times(1)).close();
    }

    @Test
    void testAsyncSubmissionThrowsBeforeWorkerStartsClosesQueryAndNeutralizesTask() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final PreparedQuery query = new PreparedQuery(stmt);
        final AtomicReference<Runnable> capturedTask = new AtomicReference<>();
        final AtomicInteger actionCalls = new AtomicInteger();
        final RejectedExecutionException rejected = new RejectedExecutionException("queue full");

        final Executor rejectingExecutor = command -> {
            capturedTask.set(command);
            throw rejected;
        };

        assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> query.callAsync(q -> {
            actionCalls.incrementAndGet();
            return "never";
        }, rejectingExecutor)));

        assertTrue(query.isClosed);
        verify(stmt, times(1)).close();
        assertNotNull(capturedTask.get());

        // Even if the rejected task is later executed manually, detach() neutralized it.
        capturedTask.get().run();
        assertEquals(0, actionCalls.get());
        verify(stmt, times(1)).close();
    }

    @Test
    void testAsyncQueryFutureTaskDonePropagatesVirtualMachineError() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final OutOfMemoryError vme = new OutOfMemoryError("simulated OOM during cancel close");
        final PreparedQuery query = new PreparedQuery(stmt).onClose(() -> {
            throw vme;
        });

        final Executor deferringExecutor = command -> {
            // Do not run; keep pending so cancel(false) runs done() on caller thread.
        };

        final ContinuableFuture<String> future = query.callAsync(q -> "never", deferringExecutor);

        assertSame(vme, assertThrows(OutOfMemoryError.class, () -> future.cancel(false)));
        assertTrue(query.isClosed);
        verify(stmt, times(1)).close();
    }

    // -------------------------------------------------------------------------
    // 4. applyAutomaticFetchSize OptionalInt return & -1 sentinel elimination
    // -------------------------------------------------------------------------

    @Test
    void testApplyAutomaticFetchSizeReturnsOptionalIntWithoutNegativeSentinelAmbiguity() throws SQLException {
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

    // -------------------------------------------------------------------------
    // 5. closeStatement() Error preservation & VirtualMachineError precedence
    // -------------------------------------------------------------------------

    @Test
    void testAbstractQueryCloseStatementErrorPreservationAndVmePrecedence() throws SQLException {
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
    void testCallableQueryCloseStatementErrorPreservationAndVmePrecedence() throws SQLException {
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

    // -------------------------------------------------------------------------
    // 6. PECS, validation order, clearParameters/clearBatch, fetch direction, listAllResultSets
    // -------------------------------------------------------------------------

    @Test
    void testUpdateAndBatchUpdateReturnGeneratedKeysAcceptCovariantMappers() throws SQLException {
        final RowMapper<Integer> rowMapper = rs -> rs.getInt(1);
        final BiRowMapper<Integer> biRowMapper = (rs, labels) -> rs.getInt(1);

        // updateAndReturnGeneratedKeys(RowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(7);
            when(ps.executeUpdate()).thenReturn(1);
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<Integer, List<Number>> result = new PreparedQuery(ps).updateAndReturnGeneratedKeys(rowMapper);
            assertEquals(1, result._1);
            assertEquals(List.of(7), result._2);
        }

        // updateAndReturnGeneratedKeys(BiRowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(8);
            when(ps.executeUpdate()).thenReturn(1);
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<Integer, List<Number>> result = new PreparedQuery(ps).updateAndReturnGeneratedKeys(biRowMapper);
            assertEquals(1, result._1);
            assertEquals(List.of(8), result._2);
        }

        // batchUpdateAndReturnGeneratedKeys(RowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(9);
            when(ps.executeBatch()).thenReturn(new int[] { 1 });
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<int[], List<Number>> result = new PreparedQuery(ps).batchUpdateAndReturnGeneratedKeys(rowMapper);
            assertArrayEquals(new int[] { 1 }, result._1);
            assertEquals(List.of(9), result._2);
        }

        // batchUpdateAndReturnGeneratedKeys(BiRowMapper<? extends T>)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet keys = mockSingleIntResultSet(10);
            when(ps.executeBatch()).thenReturn(new int[] { 1 });
            when(ps.getGeneratedKeys()).thenReturn(keys);

            final Tuple2<int[], List<Number>> result = new PreparedQuery(ps).batchUpdateAndReturnGeneratedKeys(biRowMapper);
            assertArrayEquals(new int[] { 1 }, result._1);
            assertEquals(List.of(10), result._2);
        }
    }

    @Test
    void testQueryThenApplyAcceptAndForeachValidateCallbackBeforeClassMetadata() throws SQLException {
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> pq.queryThenApply(int.class, (Throwables.Function<? super Dataset, Object, RuntimeException>) null));
            assertTrue(ex.getMessage().contains("func"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> pq.queryThenAccept(int.class, (Throwables.Consumer<? super Dataset, RuntimeException>) null));
            assertTrue(ex.getMessage().contains("consumer"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> pq.foreach(int.class, (Consumer<DisposableObjArray>) null));
            assertTrue(ex.getMessage().contains("rowConsumer"));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
    }

    @Test
    void testClearParametersAndClearBatchFluentAndLifecycle() throws SQLException {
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

    @Test
    void testSetForwardFetchDirectionSkipsNoOpAndCachesFeatureNotSupported() throws SQLException {
        // Already FETCH_FORWARD: skip redundant setFetchDirection(FETCH_FORWARD) and skip restore on close
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mockEmptyResultSet();
            when(ps.getFetchDirection()).thenReturn(ResultSet.FETCH_FORWARD);
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).getFetchDirection();
            verify(ps, never()).setFetchDirection(anyInt());
        }

        // Unsupported feature: cache isFetchDirectionSet=true so reusable query does not re-probe
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mockEmptyResultSet();
            when(ps.getFetchDirection()).thenReturn(ResultSet.FETCH_UNKNOWN);
            doThrow(new SQLFeatureNotSupportedException("fetch direction unsupported")).when(ps).setFetchDirection(ResultSet.FETCH_FORWARD);
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(ps, never()).setFetchDirection(ResultSet.FETCH_UNKNOWN);
        }
    }

    @Test
    void testListAllResultSetsReusesBiRowMapperAcrossMultipleResultSets() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs1 = mockSimpleRowResultSet(false, 1, "Alice");
        final ResultSet rs2 = mockSimpleRowResultSet(true, 2, "Bob");

        when(ps.execute()).thenReturn(true);
        when(ps.getResultSet()).thenReturn(rs1, rs2);
        when(ps.getMoreResults()).thenReturn(true, false);
        when(ps.getUpdateCount()).thenReturn(-1);

        final List<List<SimpleRow>> all = new PreparedQuery(ps).listAllResultSets(SimpleRow.class);
        assertEquals(2, all.size());
        assertEquals(1, all.get(0).size());
        assertEquals(1, all.get(0).get(0).getId());
        assertEquals("Alice", all.get(0).get(0).getName());
        assertEquals(1, all.get(1).size());
        assertEquals(2, all.get(1).get(0).getId());
        assertEquals("Bob", all.get(1).get(0).getName());
    }

    // -------------------------------------------------------------------------
    // 7. Holder-wrapped InputStream / Reader across NamedQuery, CallableQuery,
    //    AbstractQuery.setObjectForIndices, and PositionalBindings
    // -------------------------------------------------------------------------

    @Test
    void testNamedQueryHolderWrappedStreamsRepeatedAliasedAndDeduplicated() throws Exception {
        // 1) setObject(String, Optional<InputStream>) with repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<byte[]> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(inv.getArgument(1, InputStream.class).readAllBytes());
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final byte[] data = "hello-opt-stream".getBytes(StandardCharsets.UTF_8);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"))) {
                nq.setObject("p", Optional.of(new ByteArrayInputStream(data)));
            }
            assertEquals(2, captured.size());
            assertArrayEquals(data, captured.get(0));
            assertArrayEquals(data, captured.get(1));
        }

        // 2) setParameters(Map) with u.Optional<Reader> repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :r, :r"))) {
                nq.setParameters(Map.of("r", u.Optional.of(new StringReader("hello-reader"))));
            }
            assertEquals(List.of("hello-reader", "hello-reader"), captured);
        }

        // 3) setParameters(bean) with repeated placeholders AND cross-property aliasing across all 5 holder shapes
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> capturedStrings = new LinkedHashMap<>();
            doAnswer(inv -> {
                final int idx = inv.getArgument(0);
                capturedStrings.put(idx, new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));
            doAnswer(inv -> {
                final int idx = inv.getArgument(0);
                capturedStrings.put(idx, readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            final InputStream sharedStream = new ByteArrayInputStream("shared-bytes".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(sharedStream));
            bean.setSecondOptStream(Optional.of(sharedStream));
            bean.setAbacusOptReader(u.Optional.of(new StringReader("abacus-opt")));
            bean.setNullableStream(u.Nullable.of(new ByteArrayInputStream("nullable-bytes".getBytes(StandardCharsets.UTF_8))));
            bean.setHolderReader(Holder.of(new StringReader("holder-reader")));
            bean.setOptObjStream(Optional.of(new ByteArrayInputStream("opt-obj-stream".getBytes(StandardCharsets.UTF_8))));

            final String sql = "SELECT :jdkOptStream, :jdkOptStream, :secondOptStream, "
                    + ":abacusOptReader, :abacusOptReader, :nullableStream, :nullableStream, " + ":holderReader, :holderReader, :optObjStream, :optObjStream";

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql))) {
                nq.setParameters(bean);
            }

            assertEquals("shared-bytes", capturedStrings.get(1));
            assertEquals("shared-bytes", capturedStrings.get(2));
            assertEquals("shared-bytes", capturedStrings.get(3));
            assertEquals("abacus-opt", capturedStrings.get(4));
            assertEquals("abacus-opt", capturedStrings.get(5));
            assertEquals("nullable-bytes", capturedStrings.get(6));
            assertEquals("nullable-bytes", capturedStrings.get(7));
            assertEquals("holder-reader", capturedStrings.get(8));
            assertEquals("holder-reader", capturedStrings.get(9));
            assertEquals("opt-obj-stream", capturedStrings.get(10));
            assertEquals("opt-obj-stream", capturedStrings.get(11));
        }

        // 4) setParameters(bean, parameterNames) deduplicates repeated holder-wrapped stream name via boundStreamNames
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final InputStream stream = new ByteArrayInputStream("once".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(stream));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :jdkOptStream"))) {
                nq.setParameters(bean, List.of("jdkOptStream", "jdkOptStream"));
            }

            verify(ps, times(1)).setBinaryStream(eq(1), any(InputStream.class));
        }
    }

    @Test
    void testCallableQueryHolderWrappedStreamsAliasedAndDeduplicated() throws Exception {
        // 1) setParameters(bean): two properties sharing the same InputStream wrapped in Optional
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("callable-shared".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean, List.of("jdkOptStream", "secondOptStream"));
            }

            assertEquals("callable-shared", captured.get("jdkOptStream"));
            assertEquals("callable-shared", captured.get("secondOptStream"));
        }

        // 2) setParameters(bean, names) with duplicate name deduplicates holder-wrapped stream in boundStreamNames
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final InputStream stream = new ByteArrayInputStream("callable-once".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(stream));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean, List.of("jdkOptStream", "jdkOptStream"));
            }

            verify(cs, times(1)).setBinaryStream(eq("jdkOptStream"), any(InputStream.class));
        }

        // 3) setParameters(Map) with shared stream wrapped in Optional and u.Nullable
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("map-shared".getBytes(StandardCharsets.UTF_8));
            final Map<String, Object> params = new LinkedHashMap<>();
            params.put("a", Optional.of(shared));
            params.put("b", u.Nullable.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(params);
            }

            assertEquals("map-shared", captured.get("a"));
            assertEquals("map-shared", captured.get("b"));
        }

        // 4) setParameters(Object) single-arg bean binding with shared stream wrapped in Optional
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("bean-all-props".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));
            bean.setOptObjStream(Optional.of(shared));

            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.setParameters(bean);
            }

            assertEquals("bean-all-props", captured.get("jdkOptStream"));
            assertEquals("bean-all-props", captured.get("secondOptStream"));
            assertEquals("bean-all-props", captured.get("optObjStream"));
        }
    }

    @Test
    void testPreparedQuerySetObjectForIndicesAndPositionalBindingsHolderWrappedStreams() throws Exception {
        // 1) AbstractQuery.setObjectForIndices with Optional<InputStream>
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> captured = new ArrayList<>();
            doAnswer(inv -> {
                captured.add(new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Optional.of(new ByteArrayInputStream("for-indices".getBytes(StandardCharsets.UTF_8))), 1, 3);
            }

            assertEquals(List.of("for-indices", "for-indices"), captured);
        }

        // 2) PositionalBindings: direct String[] path, holder-wrapped repeated stream, and deferred String[] path
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> capturedStreams = new LinkedHashMap<>();
            doAnswer(inv -> {
                final int idx = inv.getArgument(0);
                capturedStreams.put(idx, new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("pos-shared".getBytes(StandardCharsets.UTF_8));
            final PositionalBindings bindings = new PositionalBindings(ps);
            bindings.addList(new String[] { "before1", "before2" }); // direct path (pending == null)
            bindings.add(Optional.of(shared)); // triggers pending + unwraps Optional
            bindings.addList(new String[] { "after1", null }); // deferred String[] path (pending != null)
            bindings.add(u.Nullable.of(shared)); // aliased with position 3
            bindings.finish();

            verify(ps).setString(1, "before1");
            verify(ps).setString(2, "before2");
            assertEquals("pos-shared", capturedStreams.get(3));
            verify(ps).setString(4, "after1");
            verify(ps).setString(5, null);
            assertEquals("pos-shared", capturedStreams.get(6));
        }
    }

    // -------------------------------------------------------------------------
    // 8. NamedQuery fixes: volatile plan, 0/reserved-only batch bean branch,
    //    scaleOrLength arg name, Calendar overloads
    // -------------------------------------------------------------------------

    @Test
    void testNamedQueryCachedBeanParameterPlanFieldIsVolatile() throws NoSuchFieldException {
        final Field field = NamedQuery.class.getDeclaredField("cachedBeanParameterPlan");
        assertTrue(Modifier.isVolatile(field.getModifiers()), "cachedBeanParameterPlan must be volatile for safe publication");
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT :now" })
    void testNamedQueryAddBatchParametersZeroAndReservedOnlyPlaceholderEnforcesBeanType(final String sql) throws SQLException {
        // Incompatible subsequent row must throw ClassCastException and close the query
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql));
            final List<Object> mixedRows = List.of(new SimpleRow(1, "a"), "not-a-simple-row");

            assertThrows(ClassCastException.class, () -> nq.addBatchParameters(mixedRows.iterator()));
            assertTrue(nq.isClosed);
            verify(ps).close();
        }

        // Compatible subclass row succeeds
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<Object> compatibleRows = List.of(new SimpleRow(1, "a"), new ExtendedRow(2, "b"));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql))) {
                nq.addBatchParameters(compatibleRows.iterator());
            }
            verify(ps, times(2)).addBatch();
        }
    }

    @Test
    void testNamedQuerySetObjectNegativeScaleOrLengthNamesScaleOrLength() throws SQLException {
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> nq.setObject("p", new ByteArrayInputStream(new byte[] { 1 }), Types.BINARY, -1));
            assertTrue(ex.getMessage().contains("scaleOrLength"), "Unexpected message: " + ex.getMessage());
            assertTrue(nq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> nq.setObject("p", new StringReader("abc"), JDBCType.CLOB, -5));
            assertTrue(ex.getMessage().contains("scaleOrLength"), "Unexpected message: " + ex.getMessage());
            assertTrue(nq.isClosed);
            verify(ps).close();
        }
    }

    @Test
    void testNamedQueryCalendarDateTimeTimestampOverloads() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        final Date sqlDate = Date.valueOf(LocalDate.of(2026, 5, 1));
        final Time sqlTime = Time.valueOf("12:34:56");
        final Timestamp sqlTs = Timestamp.valueOf("2026-05-01 12:34:56.123");

        try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :d, :d, :t, :t, :ts, :ts, :nd"))) {
            nq.setDate("d", sqlDate, utc).setTime("t", sqlTime, utc).setTimestamp("ts", sqlTs, utc).setDate("nd", (Date) null, utc);
        }

        verify(ps).setDate(1, sqlDate, utc);
        verify(ps).setDate(2, sqlDate, utc);
        verify(ps).setTime(3, sqlTime, utc);
        verify(ps).setTime(4, sqlTime, utc);
        verify(ps).setTimestamp(5, sqlTs, utc);
        verify(ps).setTimestamp(6, sqlTs, utc);
        verify(ps).setDate(7, null, utc);
    }

    // -------------------------------------------------------------------------
    // 9. CallableQuery fixes: double drain, EmptyResultSetHandler, blank OUT names,
    //    setObject(null, sqlType) -> setNull, Calendar overloads, listAllResultSets
    // -------------------------------------------------------------------------

    @Test
    void testCallableQueryDoubleDrainFixOnNonStreamingDrainFailure() throws SQLException {
        // 1) queryAndGetOutParameters(ResultExtractor)
        assertSingleDrainAttempt(1, cq -> cq.queryAndGetOutParameters(rs -> rs.next()));

        // 2) queryAndGetOutParameters(BiResultExtractor)
        assertSingleDrainAttempt(1, cq -> cq.queryAndGetOutParameters((rs, labels) -> rs.next()));

        // 3) listAndGetOutParameters(RowMapper)
        assertSingleDrainAttempt(1, cq -> cq.listAndGetOutParameters(rs -> rs.getInt(1)));

        // 4) query2ResultSetsAndGetOutParameters
        assertSingleDrainAttempt(2, cq -> cq.query2ResultSetsAndGetOutParameters((rs, labels) -> rs.next(), (rs, labels) -> rs.next()));

        // 5) query3ResultSetsAndGetOutParameters
        assertSingleDrainAttempt(3,
                cq -> cq.query3ResultSetsAndGetOutParameters((rs, labels) -> rs.next(), (rs, labels) -> rs.next(), (rs, labels) -> rs.next()));
    }

    @Test
    void testCallableQueryEmptyResultSetHandlerCloseClearsStatement() throws Exception {
        final CallableStatement cs = mock(CallableStatement.class);
        when(cs.execute()).thenReturn(false);
        when(cs.getUpdateCount()).thenReturn(-1);

        final CallableQuery cq = new CallableQuery(cs);
        final ResultSet rs = cq.executeQuery();

        final Object handler = Proxy.getInvocationHandler(rs);
        final Class<?> handlerClass = handler.getClass();
        assertEquals("EmptyResultSetHandler", handlerClass.getSimpleName());

        final Field stmtField = handlerClass.getDeclaredField("producingStatement");
        final Field closedField = handlerClass.getDeclaredField("closed");
        assertTrue(Modifier.isVolatile(stmtField.getModifiers()), "producingStatement must be volatile");
        assertTrue(Modifier.isVolatile(closedField.getModifiers()), "closed must be volatile");
        stmtField.setAccessible(true);
        assertSame(cs, stmtField.get(handler));

        assertFalse(rs.isClosed());
        assertSame(cs, rs.getStatement());

        rs.close();
        assertTrue(rs.isClosed());
        assertNull(stmtField.get(handler), "producingStatement must be cleared on close for GC");
        assertThrows(SQLException.class, rs::getStatement);
        // Repeated close is idempotent
        rs.close();
        assertTrue(rs.isClosed());

        cq.close();
    }

    @Test
    void testCallableQueryRegisterOutParameterRejectsBlankNamesAcrossAllSixOverloads() throws SQLException {
        for (final String blank : List.of(" ", "   ", "\t\n")) {
            for (int overload = 0; overload < 6; overload++) {
                final CallableStatement cs = mock(CallableStatement.class);
                final CallableQuery cq = new CallableQuery(cs);
                final int current = overload;

                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> {
                    switch (current) {
                        case 0 -> cq.registerOutParameter(blank, Types.INTEGER);
                        case 1 -> cq.registerOutParameter(blank, Types.DECIMAL, 2);
                        case 2 -> cq.registerOutParameter(blank, Types.STRUCT, "T");
                        case 3 -> cq.registerOutParameter(blank, JDBCType.INTEGER);
                        case 4 -> cq.registerOutParameter(blank, JDBCType.DECIMAL, 2);
                        default -> cq.registerOutParameter(blank, JDBCType.STRUCT, "T");
                    }
                });

                assertTrue(ex.getMessage().contains("blank"));
                assertTrue(cq.isClosed);
                verify(cs).close();
                verify(cs, never()).registerOutParameter(anyString(), anyInt());
                verify(cs, never()).registerOutParameter(anyString(), anyInt(), anyInt());
                verify(cs, never()).registerOutParameter(anyString(), anyInt(), anyString());
                verify(cs, never()).registerOutParameter(anyString(), any(JDBCType.class));
                verify(cs, never()).registerOutParameter(anyString(), any(JDBCType.class), anyInt());
                verify(cs, never()).registerOutParameter(anyString(), any(JDBCType.class), anyString());
            }
        }
    }

    @Test
    void testCallableQuerySetObjectNullWithSqlTypeRoutesToSetNull() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        try (CallableQuery cq = new CallableQuery(cs)) {
            cq.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, 2);
        }

        verify(cs).setNull("a", Types.VARCHAR);
        verify(cs).setNull("b", Types.DECIMAL);
        verify(cs, never()).setObject(anyString(), any(), anyInt());
        verify(cs, never()).setObject(anyString(), any(), anyInt(), anyInt());
    }

    @Test
    void testCallableQueryCalendarDateTimeTimestampOverloads() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        final Date sqlDate = Date.valueOf(LocalDate.of(2026, 5, 1));
        final Time sqlTime = Time.valueOf("12:34:56");
        final Timestamp sqlTs = Timestamp.valueOf("2026-05-01 12:34:56.123");

        try (CallableQuery cq = new CallableQuery(cs)) {
            cq.setDate("d", sqlDate, utc)
                    .setTime("t", sqlTime, utc)
                    .setTimestamp("ts", sqlTs, utc)
                    .setDate("nd", (Date) null, utc)
                    .setTime("nt", (Time) null, utc)
                    .setTimestamp("nts", (Timestamp) null, utc);
        }

        verify(cs).setDate("d", sqlDate, utc);
        verify(cs).setTime("t", sqlTime, utc);
        verify(cs).setTimestamp("ts", sqlTs, utc);
        verify(cs).setDate("nd", null, utc);
        verify(cs).setTime("nt", null, utc);
        verify(cs).setTimestamp("nts", null, utc);
    }

    @Test
    void testCallableQueryListAllResultSetsAndGetOutParametersByClass() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final ResultSet rs1 = mockSimpleRowResultSet(false, 10, "One");
        final ResultSet rs2 = mockSimpleRowResultSet(true, 20, "Two");

        when(cs.execute()).thenReturn(true);
        when(cs.getResultSet()).thenReturn(rs1, rs2);
        when(cs.getMoreResults()).thenReturn(true, false);
        when(cs.getUpdateCount()).thenReturn(-1);
        when(cs.getInt("total")).thenReturn(2);

        final Tuple2<List<List<SimpleRow>>, OutParamResult> result = new CallableQuery(cs).registerOutParameter("total", Types.INTEGER)
                .listAllResultSetsAndGetOutParameters(SimpleRow.class);

        assertEquals(2, result._1.size());
        assertEquals(10, result._1.get(0).get(0).getId());
        assertEquals("One", result._1.get(0).get(0).getName());
        assertEquals(20, result._1.get(1).get(0).getId());
        assertEquals("Two", result._1.get(1).get(0).getName());
        assertEquals(Integer.valueOf(2), result._2.getOutParamValue("total"));
    }

    @Test
    void testBigIntegerDriverFailureConsistencyAcrossAllThreeQueries() throws SQLException {
        final SQLException driverFailure = new SQLException("driver rejected long");

        final PreparedStatement ps = mock(PreparedStatement.class);
        doThrow(driverFailure).when(ps).setLong(1, 99L);
        final PreparedQuery pq = new PreparedQuery(ps);
        assertSame(driverFailure, assertThrows(SQLException.class, () -> pq.setLong(1, BigInteger.valueOf(99L))));
        assertFalse(pq.isClosed);
        verify(ps, never()).close();

        final PreparedStatement nps = mock(PreparedStatement.class);
        doThrow(driverFailure).when(nps).setLong(1, 99L);
        final NamedQuery nq = new NamedQuery(nps, ParsedSql.parse("SELECT :id"));
        assertSame(driverFailure, assertThrows(SQLException.class, () -> nq.setLong("id", BigInteger.valueOf(99L))));
        assertFalse(nq.isClosed);
        verify(nps, never()).close();

        final CallableStatement cs = mock(CallableStatement.class);
        doThrow(driverFailure).when(cs).setLong("id", 99L);
        final CallableQuery cq = new CallableQuery(cs);
        assertSame(driverFailure, assertThrows(SQLException.class, () -> cq.setLong("id", BigInteger.valueOf(99L))));
        assertFalse(cq.isClosed);
        verify(cs, never()).close();
    }

    @Test
    void testAddBatchParametersEmptyCollectionResolvesDeclaredTypeEagerly() throws SQLException {
        // 1) Valid class on empty collection stays open and adds no batch rows.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);

            assertSame(pq, pq.addBatchParameters(Collections.<String> emptyList(), String.class));
            assertFalse(pq.isClosed);
            verify(ps, never()).addBatch();
            verify(ps, never()).close();
            pq.close();
        }

        // 2) Unresolvable class on empty collection still resolves eagerly, closes query, and suppresses close failures.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final IllegalArgumentException typeFailure = new IllegalArgumentException("malformed type handler");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                types.when(() -> Type.of(UnresolvableBatchClass.class)).thenThrow(typeFailure);

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                        () -> pq.addBatchParameters(Collections.<UnresolvableBatchClass> emptyList(), UnresolvableBatchClass.class));
                assertSame(typeFailure, thrown);
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            assertTrue(pq.isClosed);
            verify(ps).close();
            verify(ps, never()).addBatch();
        }

        // 3) Null class on empty collection fails eagerly and closes query.
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);

            assertThrows(IllegalArgumentException.class, () -> pq.addBatchParameters(Collections.emptyList(), (Class<String>) null));
            assertTrue(pq.isClosed);
            verify(ps).close();
        }
    }

    // -------------------------------------------------------------------------
    // 10. Additional Query Engine verification tests
    // -------------------------------------------------------------------------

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

    @Test
    void testCallableQueryClearParametersClearsOutParamsAndClosesOnFailureAndNamedQueryClearMethods() throws SQLException {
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

        // 4) NamedQuery.clearParameters() and clearBatch()
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a"));
            assertSame(nq, nq.clearParameters().clearBatch());
            verify(ps, times(1)).clearParameters();
            verify(ps, times(1)).clearBatch();

            nq.close();
            assertThrows(IllegalStateException.class, nq::clearParameters);
            assertThrows(IllegalStateException.class, nq::clearBatch);

            final PreparedStatement failingPs1 = mock(PreparedStatement.class);
            final SQLException sqlEx1 = new SQLException("nq clearParameters failed");
            final RuntimeException closeEx1 = new RuntimeException("nq close failed 1");
            doThrow(sqlEx1).when(failingPs1).clearParameters();
            final NamedQuery failingNq1 = new NamedQuery(failingPs1, ParsedSql.parse("SELECT :a")).onClose(() -> {
                throw closeEx1;
            });
            final SQLException thrown1 = assertThrows(SQLException.class, failingNq1::clearParameters);
            assertSame(sqlEx1, thrown1);
            assertArrayEquals(new Throwable[] { closeEx1 }, thrown1.getSuppressed());
            assertTrue(failingNq1.isClosed);
            verify(failingPs1).close();

            final PreparedStatement failingPs2 = mock(PreparedStatement.class);
            final SQLException sqlEx2 = new SQLException("nq clearBatch failed");
            final RuntimeException closeEx2 = new RuntimeException("nq close failed 2");
            doThrow(sqlEx2).when(failingPs2).clearBatch();
            final NamedQuery failingNq2 = new NamedQuery(failingPs2, ParsedSql.parse("SELECT :a")).onClose(() -> {
                throw closeEx2;
            });
            final SQLException thrown2 = assertThrows(SQLException.class, failingNq2::clearBatch);
            assertSame(sqlEx2, thrown2);
            assertArrayEquals(new Throwable[] { closeEx2 }, thrown2.getSuppressed());
            assertTrue(failingNq2.isClosed);
            verify(failingPs2).close();
        }
    }

    @Test
    void testNamedQuerySetObjectNullWithSqlTypeRoutesDirectlyToSetNull() throws SQLException {
        // Single placeholders (including negative scale with null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :b"))) {
                nq.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, -1);
            }

            verify(ps).setNull(1, Types.VARCHAR);
            verify(ps).setNull(2, Types.DECIMAL);
            verify(ps, never()).setObject(anyInt(), any(), anyInt());
            verify(ps, never()).setObject(anyInt(), any(), anyInt(), anyInt());
        }

        // Repeated placeholders (including negative scale with null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b, :b"))) {
                nq.setObject("a", null, Types.INTEGER).setObject("b", null, Types.BINARY, -5);
            }

            verify(ps).setNull(1, Types.INTEGER);
            verify(ps).setNull(2, Types.INTEGER);
            verify(ps).setNull(3, Types.BINARY);
            verify(ps).setNull(4, Types.BINARY);
            verify(ps, never()).setObject(anyInt(), any(), anyInt());
            verify(ps, never()).setObject(anyInt(), any(), anyInt(), anyInt());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void testPositionalBindingsAddDoesNotPoisonLastClassCacheOnRuntimeTypeLookupFailure() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final PositionalBindings bindings = new PositionalBindings(ps);
        bindings.add("first");
        verify(ps).setString(1, "first");

        final FlakyTypeValue value = new FlakyTypeValue();
        final RuntimeException transientFailure = new RuntimeException("transient lookup failure");
        final Type<Object> stubType = mock(Type.class);
        final AtomicInteger lookupCalls = new AtomicInteger();

        try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
            types.when(() -> Type.of(FlakyTypeValue.class)).thenAnswer(inv -> {
                if (lookupCalls.incrementAndGet() == 1) {
                    throw transientFailure;
                }
                return stubType;
            });

            // First call throws; lastClass must NOT be updated to FlakyTypeValue.class.
            assertSame(transientFailure, assertThrows(RuntimeException.class, () -> bindings.add(value)));

            // Second call retries lookup and binds with the resolved type instead of reusing StringType.
            bindings.add(value);
            // Third call hits the now-valid lastClass cache without another Type.of lookup.
            bindings.add(value);
        }

        assertEquals(2, lookupCalls.get());
        verify(stubType).set(ps, 2, value);
        verify(stubType).set(ps, 3, value);
    }

    @Test
    void testAbstractQuerySetParametersFromArrayTypedVsUntypedAndTypeOrCloseAndEmpty() throws SQLException {
        // 1) byte[][] has component type byte[].class (in stmtParameterClasses) -> null uses typed setBytes(2, null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final byte[] payload = new byte[] { 1, 2, 3 };
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setParametersFrom(1, new byte[][] { payload, null });
            }
            verify(ps).setBytes(1, payload);
            verify(ps).setBytes(2, null);
            verify(ps, never()).setObject(eq(2), any());
        }

        // 2) Integer[][] has component type Integer[].class (NOT in stmtParameterClasses) -> null uses untyped setObject(2, null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setParametersFrom(1, new Integer[][] { new Integer[] { 10, 20 }, null });
            }
            verify(ps).setString(eq(1), anyString());
            verify(ps).setObject(2, null);
            verify(ps, never()).setString(eq(2), any());
        }

        // 3) typeOrClose failure closes query and suppresses close-handler failure
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final IllegalArgumentException typeFailure = new IllegalArgumentException("broken BigDecimal type");
            final RuntimeException closeFailure = new RuntimeException("close failed");
            final PreparedQuery pq = new PreparedQuery(ps).onClose(() -> {
                throw closeFailure;
            });

            try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                types.when(() -> Type.of(BigDecimal.class)).thenThrow(typeFailure);

                final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                        () -> pq.setParametersFrom(1, new BigDecimal[] { BigDecimal.ONE }));
                assertSame(typeFailure, thrown);
                assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
            }

            assertTrue(pq.isClosed);
            verify(ps).close();
        }

        // 4) Empty new Integer[0] is a no-op and does not close query or overflow start index
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final PreparedQuery pq = new PreparedQuery(ps);
            assertSame(pq, pq.setParametersFrom(1, new Integer[0]));
            assertSame(pq, pq.setParametersFrom(Integer.MAX_VALUE, new Integer[0]));
            assertFalse(pq.isClosed);
            verifyNoInteractions(ps);
            pq.close();
        }
    }

    @Test
    void testOnCloseDeferredTransactionExpiryWithCloseAfterExecutionFalseAndFailingCloseHandler() throws Exception {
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
                final TransactionalOnCloseTestQuery query = new TransactionalOnCloseTestQuery(stmt, tran).closeAfterExecution(false);
                final AtomicInteger firstCalls = new AtomicInteger();
                final AtomicInteger secondCalls = new AtomicInteger();

                query.commitAfterOuterCheck = false;
                query.onClose(firstCalls::incrementAndGet);
                query.commitAfterOuterCheck = true;

                assertThrows(IllegalStateException.class, () -> query.onClose(secondCalls::incrementAndGet));
                assertFalse(query.isClosed, "reusable query must stay open when closeAfterExecution is false");
                assertEquals(0, firstCalls.get());
                assertEquals(0, secondCalls.get());
                verify(stmt, never()).close();

                query.close();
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
                final TransactionalOnCloseTestQuery query = new TransactionalOnCloseTestQuery(stmt, tran);
                final RuntimeException handlerFailure = new RuntimeException("close handler exploded");

                query.commitAfterOuterCheck = false;
                query.onClose(() -> {
                    throw handlerFailure;
                });
                query.commitAfterOuterCheck = true;

                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> query.onClose(() -> {
                }));
                assertArrayEquals(new Throwable[] { handlerFailure }, thrown.getSuppressed());
                assertTrue(query.isClosed);
                verify(stmt, times(1)).close();
            } finally {
                tran.close();
            }
        }
    }

    @Test
    void testApplyAutomaticFetchSizeExactMinusOneSentinelAndGetFetchDirectionUnsupported() throws SQLException {
        // Exact -1 fetch size with preserveStreaming=false returns OptionalInt.of(-1) rather than treating -1 as absent
        {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.getFetchSize()).thenReturn(-1);
            assertEquals(u.OptionalInt.of(-1), AbstractQuery.applyAutomaticFetchSize(stmt, 50, true, false));
            verify(stmt).setFetchSize(50);
        }

        // Exact -1 fetch size with preserveStreaming=true leaves fetch size untouched
        {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.getFetchSize()).thenReturn(-1);
            assertEquals(u.OptionalInt.empty(), AbstractQuery.applyAutomaticFetchSize(stmt, 50, true, true));
            verify(stmt, never()).setFetchSize(anyInt());
        }

        // getFetchDirection throwing SQLFeatureNotSupportedException caches isFetchDirectionSet=true without retrying
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final ResultSet emptyRs = mockEmptyResultSet();
            when(ps.getFetchDirection()).thenThrow(new SQLFeatureNotSupportedException("getFetchDirection unsupported"));
            when(ps.executeQuery()).thenReturn(emptyRs);

            try (PreparedQuery pq = new PreparedQuery(ps).closeAfterExecution(false)) {
                pq.list(rs -> rs.getInt(1));
                assertTrue(pq.isFetchDirectionSet);
                pq.list(rs -> rs.getInt(1));
            }
            verify(ps, times(1)).getFetchDirection();
            verify(ps, never()).setFetchDirection(anyInt());
        }
    }

    @Test
    void testSetObjectForIndicesWithHolderReaderAbacusOptionalReaderAndSingleIndexOptionalStream() throws Exception {
        // 1) Holder<Reader> across multiple indices
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Holder.of(new StringReader("holder-reader-data")), 1, 3);
            }
            assertEquals(Map.of(1, "holder-reader-data", 3, "holder-reader-data"), captured);
        }

        // 2) u.Optional<Reader> across multiple indices
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), readAllChars(inv.getArgument(1, Reader.class)));
                return null;
            }).when(ps).setCharacterStream(anyInt(), any(Reader.class));

            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(u.Optional.of(new StringReader("u-opt-reader-data")), 2, 4);
            }
            assertEquals(Map.of(2, "u-opt-reader-data", 4, "u-opt-reader-data"), captured);
        }

        // 3) Single-index Optional<InputStream> unwraps and passes original stream directly without buffering
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final AtomicReference<InputStream> boundRef = new AtomicReference<>();
            doAnswer(inv -> {
                boundRef.set(inv.getArgument(1, InputStream.class));
                return null;
            }).when(ps).setBinaryStream(eq(1), any(InputStream.class));

            final InputStream singleStream = new ByteArrayInputStream("single-opt".getBytes(StandardCharsets.UTF_8));
            try (PreparedQuery pq = new PreparedQuery(ps)) {
                pq.setObjectForIndices(Optional.of(singleStream), 1);
            }
            assertSame(singleStream, boundRef.get());
        }
    }

    @Test
    void testNamedQueryThreeArgSetObjectHolderStreamsRepeatedOptionalEmptyAndClosedStreamRejection() throws Exception {
        // 1) 3-arg setObject(String, Optional<InputStream>, Type) with repeated placeholders & single Holder<Reader>
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<String> capturedBytes = new ArrayList<>();
            doAnswer(inv -> {
                capturedBytes.add(new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream stream = new ByteArrayInputStream("typed-3arg-stream".getBytes(StandardCharsets.UTF_8));
            final Type<Optional<InputStream>> optStreamType = Type.of(new TypeReference<Optional<InputStream>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"))) {
                nq.setObject("p", Optional.of(stream), optStreamType);
            }
            assertEquals(List.of("typed-3arg-stream", "typed-3arg-stream"), capturedBytes);

            final PreparedStatement ps2 = mock(PreparedStatement.class);
            final Reader reader = new StringReader("typed-3arg-reader");
            final Type<Holder<Reader>> holderReaderType = Type.of(new TypeReference<Holder<Reader>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps2, ParsedSql.parse("SELECT :r"))) {
                nq.setObject("r", Holder.of(reader), holderReaderType);
            }
            verify(ps2).setCharacterStream(1, reader);
        }

        // 2) Repeated Optional.empty() via bindObject (both 2-arg and 3-arg typed overloads)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Type<Optional<String>> optStringType = Type.of(new TypeReference<Optional<String>>() {
            });
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b, :b"))) {
                nq.setObject("a", Optional.empty());
                nq.setObject("b", Optional.<String> empty(), optStringType);
            }
            verify(ps).setObject(1, null);
            verify(ps).setObject(2, null);
            verify(ps).setString(3, null);
            verify(ps).setString(4, null);
        }

        // 3) Closed NamedQuery rejects before buffering/reading repeated stream
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            nq.close();

            final AtomicInteger readCalls = new AtomicInteger();
            final InputStream unreadStream = new InputStream() {
                @Override
                public int read() throws IOException {
                    readCalls.incrementAndGet();
                    return -1;
                }
            };

            assertThrows(IllegalStateException.class, () -> nq.setObject("p", Optional.of(unreadStream)));
            assertThrows(IllegalStateException.class, () -> nq.setObject("p", unreadStream));
            assertEquals(0, readCalls.get(), "closed NamedQuery must reject before reading repeated stream");
            verify(ps, never()).setBinaryStream(anyInt(), any());
        }
    }

    @Test
    void testNamedQueryAndCallableQueryBindArgumentsAndSubsetAliasingWithHolderStreams() throws Exception {
        // 1) NamedQuery.bindArguments with aliased holder-wrapped streams across repeated placeholder and distinct names
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("nq-bindargs-aliased".getBytes(StandardCharsets.UTF_8));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b"))) {
                nq.bindArguments(new Object[] { Optional.of(shared), u.Nullable.of(shared) }, new int[] { 0, 1 }, new String[] { "a", "b" });
            }
            assertEquals(Map.of(1, "nq-bindargs-aliased", 2, "nq-bindargs-aliased", 3, "nq-bindargs-aliased"), captured);
        }

        // 2) NamedQuery.bindArguments with non-aliased holder-wrapped stream (passes original instance without buffering)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final InputStream singleStream = new ByteArrayInputStream("nq-bindargs-single".getBytes(StandardCharsets.UTF_8));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :b"))) {
                nq.bindArguments(new Object[] { Optional.of(singleStream), "plain" }, new int[] { 0, 1 }, new String[] { "a", "b" });
            }
            verify(ps).setBinaryStream(1, singleStream);
            verify(ps).setString(2, "plain");
        }

        // 3) CallableQuery.bindArguments with aliased and non-aliased holder-wrapped streams
        {
            final CallableStatement cs = mock(CallableStatement.class);
            final Map<String, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(cs).setBinaryStream(anyString(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("cq-bindargs-shared".getBytes(StandardCharsets.UTF_8));
            try (CallableQuery cq = new CallableQuery(cs)) {
                cq.bindArguments(new Object[] { Optional.of(shared), Holder.of(shared) }, new int[] { 0, 1 }, new String[] { "p1", "p2" });
            }
            assertEquals(Map.of("p1", "cq-bindargs-shared", "p2", "cq-bindargs-shared"), captured);

            final CallableStatement cs2 = mock(CallableStatement.class);
            final Reader reader = new StringReader("cq-bindargs-single");
            try (CallableQuery cq = new CallableQuery(cs2)) {
                cq.bindArguments(new Object[] { u.Optional.of(reader), 42 }, new int[] { 0, 1 }, new String[] { "r", "n" });
            }
            verify(cs2).setCharacterStream("r", reader);
            verify(cs2).setInt("n", 42);
        }

        // 4) NamedQuery.setParameters(Object, Collection<String>) with two distinct names aliasing same stream + repeated placeholder
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final Map<Integer, String> captured = new LinkedHashMap<>();
            doAnswer(inv -> {
                captured.put(inv.getArgument(0), new String(inv.getArgument(1, InputStream.class).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }).when(ps).setBinaryStream(anyInt(), any(InputStream.class));

            final InputStream shared = new ByteArrayInputStream("nq-subset-aliased".getBytes(StandardCharsets.UTF_8));
            final HolderStreamBean bean = new HolderStreamBean();
            bean.setJdkOptStream(Optional.of(shared));
            bean.setSecondOptStream(Optional.of(shared));

            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :jdkOptStream, :jdkOptStream, :secondOptStream"))) {
                nq.setParameters(bean, List.of("jdkOptStream", "secondOptStream"));
            }
            assertEquals(Map.of(1, "nq-subset-aliased", 2, "nq-subset-aliased", 3, "nq-subset-aliased"), captured);
        }
    }

    @Test
    void testNamedQueryAddBatchParametersSingleParamScalarTypeCacheWithInterleavedNull() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final List<Object> rows = Arrays.asList("a", null, "b", 42);

        try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :x"));
             MockedStatic<JdbcUtil> jdbc = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            nq.addBatchParameters(rows.iterator());

            // Count only parameter lookups. First-use initialization in abacus-common can also call Type.of(String.class).
            jdbc.verify(() -> JdbcUtil.runtimeParameterType("a"));
            jdbc.verify(() -> JdbcUtil.runtimeParameterType("b"), never());
            jdbc.verify(() -> JdbcUtil.runtimeParameterType(42));
        }

        final InOrder order = inOrder(ps);
        order.verify(ps).setString(1, "a");
        order.verify(ps).addBatch();
        order.verify(ps).setObject(1, null);
        order.verify(ps).addBatch();
        order.verify(ps).setString(1, "b");
        order.verify(ps).addBatch();
        order.verify(ps).setInt(1, 42);
        order.verify(ps).addBatch();
    }

    @Test
    void testNamedQueryCalendarOverloadsSmallParamCountNullValuesAndUnknownName() throws SQLException {
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        final Date sqlDate = Date.valueOf(LocalDate.of(2026, 5, 1));
        final Time sqlTime = Time.valueOf("12:34:56");
        final Timestamp sqlTs = Timestamp.valueOf("2026-05-01 12:34:56.123");

        // 1) < 5 parameters (linear-scan lookup path) with non-null values
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :d, :t, :ts"))) {
                nq.setDate("d", sqlDate, utc).setTime("t", sqlTime, utc).setTimestamp("ts", sqlTs, utc);
            }
            verify(ps).setDate(1, sqlDate, utc);
            verify(ps).setTime(2, sqlTime, utc);
            verify(ps).setTimestamp(3, sqlTs, utc);
        }

        // 2) < 5 parameters with null for setTime & setTimestamp (including repeated placeholders)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :t, :t, :ts, :ts"))) {
                nq.setTime("t", (Time) null, utc).setTimestamp("ts", (Timestamp) null, utc);
            }
            verify(ps).setTime(1, null, utc);
            verify(ps).setTime(2, null, utc);
            verify(ps).setTimestamp(3, null, utc);
            verify(ps).setTimestamp(4, null, utc);
        }

        // 3) Unknown parameter name closes query for all three Calendar overloads
        for (int overload = 0; overload < 3; overload++) {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :d"));
            final int current = overload;

            assertThrows(IllegalArgumentException.class, () -> {
                switch (current) {
                    case 0 -> nq.setDate("missing", sqlDate, utc);
                    case 1 -> nq.setTime("missing", sqlTime, utc);
                    default -> nq.setTimestamp("missing", sqlTs, utc);
                }
            });

            assertTrue(nq.isClosed);
            verify(ps).close();
            verify(ps, never()).setDate(anyInt(), any(), any());
            verify(ps, never()).setTime(anyInt(), any(), any());
            verify(ps, never()).setTimestamp(anyInt(), any(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT :now", "SELECT :sysTime", "SELECT :sysDate" })
    void testNamedQueryAddBatchParametersZeroAndReservedOnlyRejectsSiblingSubclassesAndSysTimeSysDate(final String sql) throws SQLException {
        // Sibling subclasses (ExtendedRow -> SiblingRow) fail exact-class check when hasBeanProperty == false
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql));
            final List<Object> siblingRows = List.of(new ExtendedRow(1, "a"), new SiblingRow(2, "b"));

            assertThrows(ClassCastException.class, () -> nq.addBatchParameters(siblingRows.iterator()));
            assertTrue(nq.isClosed);
            verify(ps).close();
        }

        // Unrelated type rejected on :sysTime / :sysDate as well
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql));
            final List<Object> mixedRows = List.of(new SimpleRow(1, "a"), "unrelated");

            assertThrows(ClassCastException.class, () -> nq.addBatchParameters(mixedRows.iterator()));
            assertTrue(nq.isClosed);
            verify(ps).close();
        }

        // Compatible subclass row succeeds for :sysTime / :sysDate as well
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<Object> compatibleRows = List.of(new SimpleRow(1, "a"), new ExtendedRow(2, "b"));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql))) {
                nq.addBatchParameters(compatibleRows.iterator());
            }
            verify(ps, times(2)).addBatch();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface CallableAction {
        void run(CallableQuery cq) throws SQLException;
    }

    private static void assertSingleDrainAttempt(final int resultSetCount, final CallableAction action) throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final ResultSet[] resultSets = new ResultSet[resultSetCount];
        for (int i = 0; i < resultSetCount; i++) {
            resultSets[i] = mockSingleIntResultSet(i + 1);
        }

        final SQLException firstDrainFailure = new SQLException("drain failure 1");
        final SQLException secondDrainFailure = new SQLException("unexpected second drain");
        final AtomicInteger getMoreCalls = new AtomicInteger();

        when(cs.execute()).thenReturn(true);
        if (resultSetCount == 1) {
            when(cs.getResultSet()).thenReturn(resultSets[0]);
        } else if (resultSetCount == 2) {
            when(cs.getResultSet()).thenReturn(resultSets[0], resultSets[1]);
        } else {
            when(cs.getResultSet()).thenReturn(resultSets[0], resultSets[1], resultSets[2]);
        }
        when(cs.getMoreResults()).thenAnswer(inv -> {
            final int call = getMoreCalls.incrementAndGet();
            if (call < resultSetCount) {
                return true;
            }
            if (call == resultSetCount) {
                throw firstDrainFailure;
            }
            throw secondDrainFailure;
        });
        when(cs.getUpdateCount()).thenReturn(-1);

        final CallableQuery cq = new CallableQuery(cs).closeAfterExecution(false);
        final SQLException thrown = assertThrows(SQLException.class, () -> action.run(cq));

        assertSame(firstDrainFailure, thrown);
        assertEquals(0, thrown.getSuppressed().length, "drain must not run a second time in finally");
        verify(cs, times(resultSetCount)).getMoreResults();
        assertFalse(cq.isClosed);

        cq.close();
    }

    private static String readAllChars(final Reader reader) throws java.io.IOException {
        final StringBuilder sb = new StringBuilder();
        final char[] buf = new char[64];
        int n;
        while ((n = reader.read(buf)) != -1) {
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static ResultSet mockEmptyResultSet() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(false);
        return rs;
    }

    private static ResultSet mockSingleIntResultSet(final int value) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt(1)).thenReturn(value);
        return rs;
    }

    private static ResultSet mockSimpleRowResultSet(final boolean reverseColumns, final int id, final String name) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        if (reverseColumns) {
            when(md.getColumnLabel(1)).thenReturn("name");
            when(md.getColumnLabel(2)).thenReturn("id");
            when(rs.getString(1)).thenReturn(name);
            when(rs.getInt(2)).thenReturn(id);
            when(rs.getObject(1)).thenReturn(name);
            when(rs.getObject(2)).thenReturn(id);
        } else {
            when(md.getColumnLabel(1)).thenReturn("id");
            when(md.getColumnLabel(2)).thenReturn("name");
            when(rs.getInt(1)).thenReturn(id);
            when(rs.getString(2)).thenReturn(name);
            when(rs.getObject(1)).thenReturn(id);
            when(rs.getObject(2)).thenReturn(name);
        }
        when(rs.next()).thenReturn(true, false);
        return rs;
    }
}
