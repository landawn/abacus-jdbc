package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.stream.Stream;

/**
 * Unit tests for {@link JoinTasks}: parallel/inline load and delete execution, cancellation draining,
 * rejection handling, error/VM-error priority, interrupt restoration, pinning, and delete observers.
 */
class JoinTasksTest extends TestBase {

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private interface StandaloneHelper extends ReadOnlyJoinEntityHelper<Parent, CheckedParentDao> {
    }

    private static final class Parent {
    }

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // ---- JoinTasks.load ----

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void transactionalLoadStopsAtTheFirstSqlFailureAndReleasesItsPinnedDataSource(final boolean unchecked, final boolean wrapped) {
        final JoinEntityBase<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class) : mock(CheckedParentDao.class);
        final DaoBase<?, ?> base = (DaoBase<?, ?>) dao;
        final DataSource source = mock(DataSource.class);
        when(base.dataSource()).thenReturn(source);
        final SQLException failure = new SQLException("loading orders");
        try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class)) {
            jdbc.when(() -> JdbcUtil.isInTransaction(source)).thenReturn(true);
            final Executable load = () -> JoinTasks.load(dao, List.of("orders", "addresses"), task -> {
                throw new AssertionError("a transactional join must stay on the caller");
            }, name -> {
                assertEquals("orders", name);
                assertSame(source, DaoUtil.pinnedDataSource(base));
                if (wrapped) {
                    throw new CompletionException(failure);
                }
                throw failure;
            });

            if (unchecked) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, load).getCause());
            } else {
                assertSame(failure, assertThrows(SQLException.class, load));
            }
            assertNull(DaoUtil.pinnedDataSource(base));
        }
    }

    @ParameterizedTest
    @CsvSource({ "wrapped, true", "proxy, true", "worker, false", "unknown, false" })
    void inconclusiveTransactionCheckPreservesOnlyTheCallersInterrupt(final String mode, final boolean interrupted) throws SQLException {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource ds = mock(DataSource.class);
        when(dao.dataSource()).thenReturn(ds);
        final InterruptedException cause = new InterruptedException("checking transaction ownership");
        final RuntimeException failure = switch (mode) {
            case "wrapped" -> new UncheckedInterruptedException(cause);
            case "proxy" -> new UndeclaredThrowableException(cause);
            case "worker" -> new CompletionException(cause);
            default -> new IllegalStateException("unknown owner");
        };
        final AtomicReference<Thread> runner = new AtomicReference<>();
        try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class)) {
            jdbc.when(() -> JdbcUtil.isInTransaction(ds)).thenThrow(failure);
            JoinTasks.load(dao, List.of("orders"), action -> {
                throw new AssertionError("An unknown transaction requires the calling thread");
            }, name -> runner.set(Thread.currentThread()));
            assertSame(Thread.currentThread(), runner.get());
            assertEquals(interrupted, Thread.interrupted());
        }
    }

    @ParameterizedTest(name = "unchecked = {0}")
    @ValueSource(booleans = { false, true })
    void inlineLoadWithoutRoutePreservesTheSqlContractAndStopsOnTheFirstFailure(final boolean unchecked) {
        final JoinEntityHelper<Parent, ?> helper = unchecked ? mock(UncheckedParentDao.class) : mock(CheckedParentDao.class);
        final Executor executor = mock(Executor.class);
        final SQLException failure = new SQLException("load failed");
        final List<String> attempted = new ArrayList<>();

        // With no route to probe, submitting to a worker might escape a caller's transaction.
        final Exception thrown = assertThrows(Exception.class, () -> JoinTasks.load(helper, List.of("orders", "addresses"), executor, name -> {
            attempted.add(name);
            throw failure;
        }));

        assertEquals(unchecked ? UncheckedSQLException.class : SQLException.class, thrown.getClass());
        assertSame(failure, unchecked ? thrown.getCause() : thrown);
        assertEquals(List.of("orders"), attempted);
        verifyNoInteractions(executor);
    }

    @Test
    void cancelledLoadKeepsTheSqlFailureOfItsAction() {
        final var dao = mock(CheckedParentDao.class);
        when(dao.dataSource()).thenReturn(mock(DataSource.class));
        final var current = new AtomicReference<Future<?>>();
        final var sql = new SQLException("join query failed");
        final Executor executor = command -> {
            current.set((Future<?>) command);
            command.run();
        };

        final CancellationException thrown = assertThrows(CancellationException.class, () -> JoinTasks.load(dao, List.of("orders"), executor, name -> {
            assertTrue(current.get().cancel(false));
            throw sql;
        }));
        assertEquals(List.of(sql), Arrays.asList(thrown.getSuppressed()));
    }

    @ParameterizedTest(name = "unchecked={0}, delete={1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    @SuppressWarnings("unchecked")
    void parallelJoinTaskErrorCarryingSQLExceptionIsRethrownAsItself(final boolean unchecked, final boolean delete) throws SQLException {
        final JoinEntityBase<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        // Not in a transaction on this data source: the tasks run on the executor.
        when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(mock(DataSource.class));
        final Parent parent = new Parent();
        final SQLException sqlCause = new SQLException("sql cause of the error");
        final AssertionError error = new AssertionError("orders task", sqlCause);

        if (unchecked) {
            final UncheckedParentDao uncheckedDao = (UncheckedParentDao) dao;

            if (delete) {
                doThrow(error).when(uncheckedDao).deleteJoinEntities(parent, "orders");
            } else {
                doThrow(error).when(uncheckedDao).loadJoinEntities(parent, "orders");
            }
        } else {
            final CheckedParentDao checkedDao = (CheckedParentDao) dao;

            if (delete) {
                doThrow(error).when(checkedDao).deleteJoinEntities(parent, "orders");
            } else {
                doThrow(error).when(checkedDao).loadJoinEntities(parent, "orders");
            }
        }

        final ExecutorService executor = Executors.newSingleThreadExecutor();

        // The names are checked against the join metadata (JoinInfo) before any task runs; this mocked DAO has none.
        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final AssertionError thrown = assertThrows(AssertionError.class, () -> {
                if (unchecked) {
                    final UncheckedParentDao uncheckedDao = (UncheckedParentDao) dao;

                    if (delete) {
                        uncheckedDao.deleteJoinEntities(parent, List.of("orders"), executor);
                    } else {
                        uncheckedDao.loadJoinEntities(parent, List.of("orders"), executor);
                    }
                } else {
                    final CheckedParentDao checkedDao = (CheckedParentDao) dao;

                    if (delete) {
                        checkedDao.deleteJoinEntities(parent, List.of("orders"), executor);
                    } else {
                        checkedDao.loadJoinEntities(parent, List.of("orders"), executor);
                    }
                }
            });

            assertSame(error, thrown);
            assertSame(sqlCause, thrown.getCause());
            assertTrue(Arrays.asList(thrown.getSuppressed()).isEmpty());
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    @SuppressWarnings("deprecation")
    void uncheckedJoinWrapsAnUndeclaredSqlSubmissionFailure(final boolean delete, final boolean collection) {
        final UncheckedParentDao dao = mock(UncheckedParentDao.class, CALLS_REAL_METHODS);
        when(dao.dataSource()).thenReturn(mock(DataSource.class));
        final Parent parent = new Parent();
        final SQLException cause = new SQLException("submission");
        final Executor executor = command -> {
            throw JoinTasksTest.<RuntimeException> sneakyThrow(cause);
        };
        final List<String> names = List.of("orders");
        try (MockedStatic<JoinInfo> metadata = mockStatic(JoinInfo.class)) {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> {
                if (delete && collection) {
                    dao.deleteJoinEntities(List.of(parent), names, executor);
                } else if (delete) {
                    dao.deleteJoinEntities(parent, names, executor);
                } else if (collection) {
                    dao.loadJoinEntities(List.of(parent), names, executor);
                } else {
                    dao.loadJoinEntities(parent, names, executor);
                }
            });
            assertSame(cause, failure.getCause());
        }
    }

    @ParameterizedTest(name = "unchecked={0}, delete={1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    @SuppressWarnings({ "unchecked", "deprecation" })
    void parallelJoinTaskErrorIsThrownWhenTheExecutorRejectsALaterTask(final boolean unchecked, final boolean delete) throws SQLException {
        final JoinEntityBase<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        // Not in a transaction on this data source: the tasks are submitted to the executor.
        when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(mock(DataSource.class));
        final Parent parent = new Parent();
        final LinkageError error = new LinkageError("orders task");

        if (unchecked) {
            if (delete) {
                doThrow(error).when((UncheckedParentDao) dao).deleteJoinEntities(parent, "orders");
            } else {
                doThrow(error).when((UncheckedParentDao) dao).loadJoinEntities(parent, "orders");
            }
        } else if (delete) {
            doThrow(error).when((CheckedParentDao) dao).deleteJoinEntities(parent, "orders");
        } else {
            doThrow(error).when((CheckedParentDao) dao).loadJoinEntities(parent, "orders");
        }

        final AtomicInteger submissions = new AtomicInteger();
        final Executor firstOnly = command -> {
            if (submissions.getAndIncrement() > 0) {
                throw new RejectedExecutionException("saturated");
            }

            command.run();
        };

        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final List<String> names = List.of("orders", "address");
            final LinkageError thrown = assertThrows(LinkageError.class, () -> {
                if (unchecked) {
                    if (delete) {
                        ((UncheckedParentDao) dao).deleteJoinEntities(parent, names, firstOnly);
                    } else {
                        ((UncheckedParentDao) dao).loadJoinEntities(parent, names, firstOnly);
                    }
                } else if (delete) {
                    ((CheckedParentDao) dao).deleteJoinEntities(parent, names, firstOnly);
                } else {
                    ((CheckedParentDao) dao).loadJoinEntities(parent, names, firstOnly);
                }
            });

            assertSame(error, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertTrue(thrown.getSuppressed()[0] instanceof RejectedExecutionException, String.valueOf(thrown.getSuppressed()[0]));
        }
    }

    @ParameterizedTest(name = "unchecked={0}, inTransaction={1}, collection={2}")
    @CsvSource({ "false, true, false", "false, true, true", "true, true, false", "true, true, true", "false, false, false", "false, false, true",
            "true, false, false", "true, false, true" })
    @SuppressWarnings("unchecked")
    void parallelJoinLoadTaskInterruptedOnTheCallingThreadRestoresTheInterruptStatus(final boolean unchecked, final boolean inTransaction,
            final boolean collection) throws SQLException {
        final JoinEntityBase<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        // No data source: taken to be in a transaction (JoinTasks.transactionState), so the tasks run on this thread.
        when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(inTransaction ? null : mock(DataSource.class));
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final Thread caller = Thread.currentThread();
        final Thread[] taskThread = new Thread[1];
        final InterruptedException interrupted = new InterruptedException("orders task interrupted");
        final org.mockito.stubbing.Answer<Void> throwInterrupted = invocation -> {
            taskThread[0] = Thread.currentThread();
            throw interrupted;
        };

        if (unchecked) {
            if (collection) {
                doAnswer(throwInterrupted).when((UncheckedParentDao) dao).loadJoinEntities(parents, "orders");
            } else {
                doAnswer(throwInterrupted).when((UncheckedParentDao) dao).loadJoinEntities(parent, "orders");
            }
        } else if (collection) {
            doAnswer(throwInterrupted).when((CheckedParentDao) dao).loadJoinEntities(parents, "orders");
        } else {
            doAnswer(throwInterrupted).when((CheckedParentDao) dao).loadJoinEntities(parent, "orders");
        }

        final ExecutorService executor = Executors.newSingleThreadExecutor();

        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class, () -> {
                final JoinEntityReadOps<Parent, ?> readOps = unchecked ? (UncheckedParentDao) dao : (CheckedParentDao) dao;

                if (collection) {
                    readOps.loadJoinEntities(parents, List.of("orders"), executor);
                } else {
                    readOps.loadJoinEntities(parent, List.of("orders"), executor);
                }
            });

            assertSame(interrupted, thrown.getCause());
            assertEquals(inTransaction, taskThread[0] == caller);
            assertEquals(inTransaction, Thread.interrupted(), "the interrupt status is set only for a task run on the calling thread");
        } finally {
            executor.shutdownNow();
        }

        assertFalse(Thread.currentThread().isInterrupted());
    }

    @ParameterizedTest(name = "unchecked={0}, delete={1}, rejectSecond={2}")
    @CsvSource({ "false, false, false", "false, true, false", "true, false, false", "true, true, false", "false, false, true", "false, true, true",
            "true, false, true", "true, true, true" })
    @SuppressWarnings({ "deprecation", "unchecked" })
    void callerRunsExecutorRestoresInterruptEvenIfNextTaskIsRejected(final boolean unchecked, final boolean delete, final boolean rejectSecond)
            throws SQLException {
        final JoinEntityDeleteOps<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS)
                : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        when(DaoUtil.getReadOps(dao).dataSource()).thenReturn(mock(DataSource.class));
        final Parent parent = new Parent();
        final InterruptedException interrupted = new InterruptedException("direct task interrupted");
        final org.mockito.stubbing.Answer<Void> task = invocation -> {
            throw interrupted;
        };
        if (delete) {
            doAnswer(task).when(dao).deleteJoinEntities(parent, "orders");
        } else {
            doAnswer(task).when((JoinEntityReadOps<Parent, ?>) dao).loadJoinEntities(parent, "orders");
        }

        final AtomicInteger submissions = new AtomicInteger();
        final Executor executor = command -> {
            if (submissions.getAndIncrement() == 1) {
                throw new RejectedExecutionException("second task rejected");
            }

            command.run();
        };
        final List<String> names = rejectSecond ? List.of("orders", "address") : List.of("orders");
        try (MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
            final Executable call = () -> {
                if (delete) {
                    dao.deleteJoinEntities(parent, names, executor);
                } else {
                    ((JoinEntityReadOps<Parent, ?>) dao).loadJoinEntities(parent, names, executor);
                }
            };
            if (rejectSecond) {
                assertSame(interrupted, assertThrows(RejectedExecutionException.class, call).getSuppressed()[0]);
            } else {
                assertSame(interrupted, assertThrows(UncheckedInterruptedException.class, call).getCause());
            }
            assertTrue(Thread.interrupted(), "a direct executor can run in the caller even outside a transaction");
        }
    }

    // ---- JoinTasks.delete (cancellation, rejection draining, observers) ----

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    void cancellationCannotLeaveAJoinActionRunningAfterReturn(final boolean rejectSecond, final boolean interruptWait) throws Exception {
        final var dao = mock(CheckedParentDao.class);
        final var entered = new CountDownLatch(1);
        final var cancelled = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var submissions = new AtomicInteger();
        final var updates = new AtomicInteger();
        final var callerThread = new AtomicReference<Thread>();
        final var interrupted = new AtomicBoolean();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            final Executor executor = command -> {
                if (submissions.getAndIncrement() != 0) {
                    throw new RejectedExecutionException("second task rejected");
                }

                pool.execute(command);
                awaitLatch(entered);
                // FutureTask accepts cancel(false) after the action has started. get() then
                // fails immediately even though the action is still updating an entity.
                assertTrue(((Future<?>) command).cancel(false));
                cancelled.countDown();
            };
            final List<String> names = rejectSecond ? List.of("orders", "address") : List.of("orders");
            final Future<Integer> caller = pool.submit(() -> {
                callerThread.set(Thread.currentThread());
                try {
                    return JoinTasks.delete(dao, JoinTasks.transactionState(dao), names, executor, name -> {
                        entered.countDown();
                        awaitLatch(release);
                        return updates.incrementAndGet();
                    });
                } finally {
                    interrupted.set(Thread.interrupted());
                }
            });

            try {
                assertTrue(cancelled.await(10, TimeUnit.SECONDS));
                if (interruptWait) {
                    // The cancelled future has already completed. Only the final wait for the
                    // running action can park the caller now.
                    awaitWaiting(callerThread.get());
                    interruptAndAwaitWaiting(callerThread.get());
                }
                assertThrows(TimeoutException.class, () -> caller.get(150, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }

            final Throwable failure = assertThrows(ExecutionException.class, () -> caller.get(10, TimeUnit.SECONDS)).getCause();
            if (rejectSecond) {
                assertTrue(failure instanceof RejectedExecutionException);
                assertTrue(failure.getSuppressed()[0] instanceof CancellationException);
            } else {
                assertTrue(failure instanceof CancellationException);
            }
            assertEquals(interruptWait, interrupted.get());
            assertEquals(interruptWait ? 1 : 0, Arrays.stream(failure.getSuppressed()).filter(InterruptedException.class::isInstance).count());
            assertEquals(1, updates.get());
        }
    }

    @ParameterizedTest
    @CsvSource({ "false", "true" })
    void cancellationCannotHideAnErrorThrownByTheRunningAction(final boolean rejectSecond) {
        final var dao = mock(CheckedParentDao.class);
        final var current = new AtomicReference<Future<?>>();
        final var rejected = new RejectedExecutionException("second submission rejected");
        final var error = new LinkageError("orders failed after cancellation");
        final Executor executor = command -> {
            if (!current.compareAndSet(null, (Future<?>) command)) {
                throw rejected;
            }
            command.run();
        };

        final List<String> names = rejectSecond ? List.of("orders", "address") : List.of("orders");
        final LinkageError thrown = assertThrows(LinkageError.class, () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), names, executor, name -> {
            assertTrue(current.get().cancel(false));
            throw error;
        }));

        assertSame(error, thrown);
        final Throwable first = thrown.getSuppressed()[0];
        if (rejectSecond) {
            assertSame(rejected, first);
        }
        assertTrue((rejectSecond ? first.getSuppressed()[0] : first) instanceof CancellationException);
    }

    @ParameterizedTest
    @CsvSource({ "false", "true" })
    void cancelledTaskErrorRetainsSubmissionOrderAndVmErrorPriority(final boolean laterVmError) {
        final var dao = mock(CheckedParentDao.class);
        final var current = new AtomicReference<Future<?>>();
        final var first = new LinkageError("first");
        final Error second = laterVmError ? new StackOverflowError("second") : new AssertionError("second");
        final Executor executor = command -> {
            current.set((Future<?>) command);
            command.run();
        };

        final Error thrown = assertThrows(Error.class,
                () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("orders", "address"), executor, name -> {
                    if ("orders".equals(name)) {
                        assertTrue(current.get().cancel(false));
                        throw first;
                    }
                    throw second;
                }));

        assertSame(laterVmError ? second : first, thrown);
        assertTrue(Arrays.asList(thrown.getSuppressed()).contains(laterVmError ? first : second));
    }

    @ParameterizedTest
    @CsvSource({ "false", "true" })
    void repeatedErrorOfCancelledAndReportedTasksHasNoSuppressionCycle(final boolean rejectLast) {
        final var dao = mock(CheckedParentDao.class);
        final var current = new AtomicReference<Future<?>>();
        final var first = new LinkageError("first and third");
        final var second = new AssertionError("second");
        final var submitted = new AtomicInteger();
        final Executor executor = task -> {
            if (submitted.incrementAndGet() == 4) {
                throw new RejectedExecutionException();
            }
            current.set((Future<?>) task);
            task.run();
        };
        final List<String> names = rejectLast ? List.of("a", "b", "c", "d") : List.of("a", "b", "c");
        final LinkageError thrown = assertThrows(LinkageError.class, () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), names, executor, name -> {
            if ("a".equals(name)) {
                assertTrue(current.get().cancel(false));
            }
            if ("b".equals(name)) {
                throw second;
            }
            throw first;
        }));
        assertSame(first, thrown);
        // Late promotion of the first failure must not introduce a cycle (first -> second -> first).
        assertTrue(Arrays.stream(first.getSuppressed()).anyMatch(e -> e == second || e.getCause() == second));
        assertFalse(Arrays.stream(second.getSuppressed()).anyMatch(e -> e == first || e.getCause() == first));
    }

    @Test
    void cancelledTaskReusingACheckedFailureKeepsOnlyItsAdditionalCleanup() {
        final var dao = mock(CheckedParentDao.class);
        final var current = new AtomicReference<Future<?>>();
        final var sql = new SQLException("same driver failure");
        final var wrapped = new UncheckedSQLException(sql);
        final var cleanup = new IllegalStateException("additional cleanup");
        wrapped.addSuppressed(cleanup);
        final Executor executor = task -> {
            current.set((Future<?>) task);
            task.run();
        };
        assertSame(sql, assertThrows(SQLException.class, () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("a", "b"), executor, name -> {
            if ("a".equals(name)) {
                throw sql;
            }
            assertTrue(current.get().cancel(false));
            throw wrapped;
        })));
        assertEquals(2, sql.getSuppressed().length);
        assertTrue(sql.getSuppressed()[0] instanceof CancellationException);
        assertSame(cleanup, sql.getSuppressed()[1]);
    }

    @Test
    void rejectionAfterStartingTheActionRetainsAnInterruptionWhileDrainingIt() throws Exception {
        final var dao = mock(CheckedParentDao.class);
        final var rejected = new RejectedExecutionException("rejected after dispatch");
        final var entered = new CountDownLatch(1);
        final var rejecting = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var callerThread = new AtomicReference<Thread>();
        final var interrupted = new AtomicBoolean();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            final Executor executor = command -> {
                pool.execute(command);
                awaitLatch(entered);
                rejecting.countDown();
                throw rejected;
            };
            final Future<Integer> caller = pool.submit(() -> {
                callerThread.set(Thread.currentThread());
                try {
                    return JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("orders"), executor, name -> {
                        entered.countDown();
                        awaitLatch(release);
                        return 1;
                    });
                } finally {
                    interrupted.set(Thread.interrupted());
                }
            });

            try {
                assertTrue(rejecting.await(10, TimeUnit.SECONDS));
                awaitWaiting(callerThread.get());
                interruptAndAwaitWaiting(callerThread.get());
                assertFalse(caller.isDone());
            } finally {
                release.countDown();
            }

            assertSame(rejected, assertThrows(ExecutionException.class, () -> caller.get(10, TimeUnit.SECONDS)).getCause());
            assertTrue(interrupted.get());
            assertEquals(1, rejected.getSuppressed().length);
            assertTrue(rejected.getSuppressed()[0] instanceof InterruptedException);
        }
    }

    @Test
    void rejectionAfterRunningTheTaskCannotHideItsError() {
        final var dao = mock(CheckedParentDao.class);
        final var rejected = new RejectedExecutionException("failed after execution");
        final var error = new LinkageError("orders");
        final Executor executor = command -> {
            command.run();
            throw rejected;
        };

        assertSame(error, assertThrows(LinkageError.class, () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("orders"), executor, name -> {
            throw error;
        })));
        assertEquals(List.of(rejected), Arrays.asList(error.getSuppressed()));
    }

    @Test
    void rejectedTaskThatWasQueuedCannotRunAfterTheJoinReturns() {
        final var dao = mock(CheckedParentDao.class);
        final var queued = new ArrayList<Runnable>();
        final var updates = new AtomicInteger();
        final Executor executor = command -> {
            queued.add(command);
            throw new RejectedExecutionException("submission failed after enqueue");
        };

        assertThrows(RejectedExecutionException.class,
                () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("orders"), executor, name -> updates.incrementAndGet()));
        queued.getFirst().run();
        assertEquals(0, updates.get());
    }

    @Test
    void successfulDeletesReportTheTotalBeforePropagatingAnObserverFailure() {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource source = mock(DataSource.class);
        final JoinTasks.TransactionState outsideTransaction = new JoinTasks.TransactionState(dao, source, false);
        final SQLException refresh = new SQLException("cache refresh failed");
        final List<String> properties = List.of("orders", "addresses");
        final SQLException thrown = assertThrows(SQLException.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            assertEquals(properties, names);
            assertEquals(5, count);
            assertSame(source, route);
            assertNull(DaoUtil.pinnedDataSource(dao));
            throw refresh;
        }, () -> JoinTasks.delete(dao, outsideTransaction, properties, Runnable::run, name -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            return name.equals("orders") ? 3 : 2;
        })));

        assertSame(refresh, thrown);
        assertEquals(0, refresh.getSuppressed().length);
    }

    @Test
    void rejectionAfterInlineDeleteReportsOnlyTheSubmittedNamesAndKeepsTheRejectionPrimary() {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource source = mock(DataSource.class);
        final JoinTasks.TransactionState outsideTransaction = new JoinTasks.TransactionState(dao, source, false);
        final RejectedExecutionException rejection = new RejectedExecutionException("executor shut down");
        final SQLException refresh = new SQLException("cache refresh failed");
        final List<String> deleted = new ArrayList<>();
        // execute() can fail after the JDBC work committed and before it returned a future.
        final Executor executor = command -> {
            command.run();
            throw rejection;
        };

        final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
                    assertEquals(List.of("orders"), names);
                    assertNull(count);
                    assertSame(source, route);
                    throw refresh;
                }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders", "addresses"), executor, name -> {
                    deleted.add(name);
                    return 1;
                })));

        assertEquals(List.of("orders"), deleted);
        assertSame(rejection, thrown);
        assertArrayEquals(new Throwable[] { refresh }, thrown.getSuppressed());
    }

    @Test
    void fatalObserverFailureKeepsTheSqlFailureAsSuppressed() {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource source = mock(DataSource.class);
        final JoinTasks.TransactionState outsideTransaction = new JoinTasks.TransactionState(dao, source, false);
        final SQLException delete = new SQLException("delete failed");
        final InternalError fatal = new InternalError("fatal cache failure");

        final InternalError thrown = assertThrows(InternalError.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            assertNull(count);
            throw fatal;
        }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders"), Runnable::run, name -> {
            throw delete;
        })));

        assertSame(fatal, thrown);
        assertArrayEquals(new Throwable[] { delete }, thrown.getSuppressed());
    }

    @Test
    void fatalDeleteFailureRemainsPrimaryIfTheObserverAlsoFailsFatally() {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource source = mock(DataSource.class);
        final JoinTasks.TransactionState outsideTransaction = new JoinTasks.TransactionState(dao, source, false);
        final InternalError delete = new InternalError("fatal delete failure");
        final InternalError refresh = new InternalError("fatal cache failure");

        final InternalError thrown = assertThrows(InternalError.class, () -> DaoUtil.withJoinDeleteObserver(dao, (names, count, route) -> {
            throw refresh;
        }, () -> JoinTasks.delete(dao, outsideTransaction, List.of("orders"), Runnable::run, name -> {
            throw delete;
        })));

        assertSame(delete, thrown);
        assertArrayEquals(new Throwable[] { refresh }, thrown.getSuppressed());
    }

    // ---- JoinTasks.transactionState / runPinned / callPinned ----

    @Test
    void helperWithoutACompanionDaoCanCallItsOwnParentReader() throws SQLException {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final StandaloneHelper helper = mock(StandaloneHelper.class);
        assertNull(JoinTasks.transactionState(helper).dataSource());
        assertEquals("row", JoinTasks.callPinned(helper, () -> "row"));
        JoinTasks.runPinned(helper, () -> assertNull(DaoUtil.pinnedDataSource(dao)));
        JoinTasks.load(helper, List.of("orders"), command -> fail("no route available for a worker"), name -> assertEquals("orders", name));
    }

    // ---- JoinTasks.submit ----

    @Test
    void rejectedSubmissionDoesNotHideAnErrorOfASubmittedTask() {
        final LinkageError taskError = new LinkageError("task a");
        final RejectedExecutionException rejected = new RejectedExecutionException("b rejected");

        final LinkageError thrown = assertThrows(LinkageError.class, () -> submitFailingThenRejected(rejected, taskError));

        assertSame(taskError, thrown);
        assertEquals(List.of(rejected), Arrays.asList(thrown.getSuppressed()));

        final SQLException sqlFailure = new SQLException("task a");
        final RejectedExecutionException rejectedAfterSqlFailure = new RejectedExecutionException("b rejected");

        assertSame(rejectedAfterSqlFailure,
                assertThrows(RejectedExecutionException.class, () -> submitFailingThenRejected(rejectedAfterSqlFailure, sqlFailure)));
        assertEquals(List.of(sqlFailure), Arrays.asList(rejectedAfterSqlFailure.getSuppressed()));

        // A later VirtualMachineError (here thrown wrapped in an InvocationTargetException) takes the place of an earlier
        // ordinary Error, as in DaoUtil.complete.
        final AssertionError ordinaryError = new AssertionError("task a");
        final StackOverflowError vmError = new StackOverflowError("task b");
        final RejectedExecutionException rejectedAfterErrors = new RejectedExecutionException("c rejected");

        final StackOverflowError thrownVmError = assertThrows(StackOverflowError.class,
                () -> submitFailingThenRejected(rejectedAfterErrors, ordinaryError, new InvocationTargetException(vmError)));

        assertSame(vmError, thrownVmError);
        assertEquals(List.of(ordinaryError), Arrays.asList(thrownVmError.getSuppressed()));
        assertEquals(List.of(rejectedAfterErrors), Arrays.asList(ordinaryError.getSuppressed()));
    }

    @Test
    void undeclaredSubmissionFailureStillCollectsEarlierTaskFailures() {
        final SQLException earlier = new SQLException("first task failed");
        final InterruptedException interrupted = new InterruptedException("second submission interrupted");

        final InterruptedException thrown = assertThrows(InterruptedException.class, () -> JoinTasks.<Void> submit(List.of("a", "b"), name -> {
            if ("b".equals(name)) {
                throw JoinTasksTest.<RuntimeException> sneakyThrow(interrupted);
            }

            return ContinuableFuture.run(() -> {
                throw earlier;
            }, Runnable::run);
        }));

        assertSame(interrupted, thrown);
        assertEquals(List.of(earlier), Arrays.asList(thrown.getSuppressed()));
        assertTrue(Thread.interrupted());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectionRetainsCleanupFailuresReportedByTheFuture() throws Exception {
        final ContinuableFuture<Void> accepted = mock(ContinuableFuture.class);
        final SQLException sql = new SQLException("query");
        final SQLException cleanup = new SQLException("close");
        final ExecutionException carrier = new ExecutionException(sql);
        carrier.addSuppressed(cleanup);
        when(accepted.get()).thenThrow(carrier);
        final RejectedExecutionException rejection = new RejectedExecutionException();

        assertSame(rejection, assertThrows(RejectedExecutionException.class, () -> JoinTasks.<Void> submit(List.of("a", "b"), name -> {
            if ("a".equals(name)) {
                return accepted;
            }
            throw rejection;
        })));
        assertEquals(List.of(sql), Arrays.asList(rejection.getSuppressed()));
        assertEquals(List.of(cleanup), Arrays.asList(sql.getSuppressed()));
    }

    @ParameterizedTest
    @CsvSource({ "false", "true" })
    @SuppressWarnings("unchecked")
    void interruptedWaitAfterRejectionIsSuppressedOnTheFinalFailure(final boolean taskFails) throws Exception {
        final ContinuableFuture<Void> accepted = mock(ContinuableFuture.class);
        final InterruptedException interrupted = new InterruptedException("interrupted wait");
        when(accepted.get()).thenThrow(interrupted, new InterruptedException("repeated interruption")).thenReturn(null);
        final RejectedExecutionException rejected = new RejectedExecutionException("third task rejected");
        final LinkageError taskError = new LinkageError("second task");
        final Throwable expected = taskFails ? taskError : rejected;

        final Throwable thrown = assertThrows(expected.getClass(), () -> JoinTasks.<Void> submit(List.of("a", "b", "c"), name -> {
            if ("a".equals(name)) {
                return accepted;
            }
            if ("b".equals(name)) {
                return ContinuableFuture.run(() -> {
                    if (taskFails) {
                        throw taskError;
                    }
                }, Runnable::run);
            }
            throw rejected;
        }));

        assertTrue(Thread.interrupted());
        assertSame(expected, thrown);
        assertEquals(taskFails ? List.of(rejected, interrupted) : List.of(interrupted), Arrays.asList(thrown.getSuppressed()));
        verify(accepted, times(3)).get();
    }

    // ---- Inline interruption, transactional fail-fast, wait-interruption dedup & pinning ----

    @Table("jt_child_one")
    public static class JtChildOne {
        private Long parentId;
        private String label;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("jt_child_two")
    public static class JtChildTwo {
        private Long parentId;
        private String detail;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getDetail() {
            return detail;
        }

        public void setDetail(final String detail) {
            this.detail = detail;
        }
    }

    @Table("jt_parent")
    public static class JtParent {
        @Id
        private Long id;
        @JoinedBy("id = parentId")
        private List<JtChildOne> ones;
        @JoinedBy("id = parentId")
        private List<JtChildTwo> twos;

        public JtParent() {
        }

        public JtParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<JtChildOne> getOnes() {
            return ones;
        }

        public void setOnes(final List<JtChildOne> ones) {
            this.ones = ones;
        }

        public List<JtChildTwo> getTwos() {
            return twos;
        }

        public void setTwos(final List<JtChildTwo> twos) {
            this.twos = twos;
        }
    }

    interface JtParentDao extends Dao<JtParent, JtParentDao>, JoinEntityHelper<JtParent, JtParentDao> {
    }

    interface JtParentUncheckedDao extends UncheckedDao<JtParent, JtParentUncheckedDao>, UncheckedJoinEntityHelper<JtParent, JtParentUncheckedDao> {
    }

    private static boolean awaitCondition(final java.util.function.BooleanSupplier condition, final long timeoutMillis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return true;
    }

    private static boolean isWaitingInCloseAndAwait(final Thread thread) {
        if (thread.getState() != Thread.State.WAITING) {
            return false;
        }
        boolean sawWait = false;
        boolean sawCloseAndAwait = false;
        for (final StackTraceElement frame : thread.getStackTrace()) {
            final String method = frame.getMethodName();
            if ("wait".equals(method) || "wait0".equals(method)) {
                sawWait = true;
            } else if ("closeAndAwait".equals(method)) {
                sawCloseAndAwait = true;
            }
        }
        return sawWait && sawCloseAndAwait && thread.getState() == Thread.State.WAITING;
    }

    @Test
    public void testInlineInterruptionDoesNotHijackEarlierBackgroundFailure() throws Exception {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_inline_int_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        doReturn(ds).when(dao).dataSource();
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            final CountDownLatch task0Started = new CountDownLatch(1);
            final CountDownLatch releaseTask0 = new CountDownLatch(1);
            final SQLException sqlFailure = new SQLException("bg-sql-fail");
            final UncheckedInterruptedException inlineInterrupt = new UncheckedInterruptedException(new InterruptedException("inline"));
            final AtomicInteger idx = new AtomicInteger();

            final Executor hybrid = cmd -> {
                if (idx.getAndIncrement() == 0) {
                    worker.execute(() -> {
                        task0Started.countDown();
                        try {
                            releaseTask0.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        cmd.run();
                    });
                } else {
                    try {
                        task0Started.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    cmd.run();
                    releaseTask0.countDown();
                }
            };

            try {
                final SQLException thrown = assertThrows(SQLException.class, () -> JoinTasks.load(dao, List.of("orders", "addresses"), hybrid, name -> {
                    if ("orders".equals(name)) {
                        throw sqlFailure;
                    }
                    Thread.currentThread().interrupt();
                    throw inlineInterrupt;
                }));
                assertSame(sqlFailure, thrown);
                assertEquals(1, thrown.getSuppressed().length);
                assertSame(inlineInterrupt, thrown.getSuppressed()[0]);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }

            // When task 0 succeeds, inline task's exact UncheckedInterruptedException is thrown with no suppressed wait interrupt.
            idx.set(0);
            final CountDownLatch t0Started2 = new CountDownLatch(1);
            final CountDownLatch releaseT0_2 = new CountDownLatch(1);
            final Executor hybrid2 = cmd -> {
                if (idx.getAndIncrement() == 0) {
                    worker.execute(() -> {
                        t0Started2.countDown();
                        try {
                            releaseT0_2.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        cmd.run();
                    });
                } else {
                    try {
                        t0Started2.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    cmd.run();
                    releaseT0_2.countDown();
                }
            };
            try {
                final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                        () -> JoinTasks.load(dao, List.of("orders", "addresses"), hybrid2, name -> {
                            if ("addresses".equals(name)) {
                                Thread.currentThread().interrupt();
                                throw inlineInterrupt;
                            }
                        }));
                assertSame(inlineInterrupt, thrown);
                assertEquals(0, thrown.getSuppressed().length);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void testLoadInTransactionRunsSequentiallyFailFastAndRestoresInterrupt() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_tx_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final JtParentDao checkedDao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(checkedDao).dataSource();

        final JtParentUncheckedDao uncheckedDao = mock(JtParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(uncheckedDao).dataSource();

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used when already in a transaction");
        };

        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            assertTrue(JdbcUtil.isInTransaction(ds));

            // Fail-fast on checked DAO: 2nd property is never called; SQLException propagates directly.
            final List<String> visitedChecked = new ArrayList<>();
            final SQLException sqlFailure = new SQLException("boom-checked");
            final SQLException thrownChecked = assertThrows(SQLException.class,
                    () -> JoinTasks.load(checkedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                        visitedChecked.add(prop);
                        throw sqlFailure;
                    }));
            assertSame(sqlFailure, thrownChecked);
            assertEquals(List.of("ones"), visitedChecked);

            // Fail-fast on unchecked DAO: Spring CannotGetJdbcConnectionException with SQLException cause translates to UncheckedSQLException.
            final List<String> visitedUnchecked = new ArrayList<>();
            final SQLException springCause = new SQLException("spring-cause");
            final UncheckedSQLException thrownUnchecked = assertThrows(UncheckedSQLException.class,
                    () -> JoinTasks.load(uncheckedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                        visitedUnchecked.add(prop);
                        throw new CannotGetJdbcConnectionException("spring", springCause);
                    }));
            assertSame(springCause, thrownUnchecked.getCause());
            assertEquals(List.of("ones"), visitedUnchecked);

            // Local interruption flag is restored when an action throws UncheckedInterruptedException.
            Thread.interrupted(); // clear before check
            try {
                assertThrows(UncheckedInterruptedException.class, () -> JoinTasks.load(checkedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                    throw new UncheckedInterruptedException(new InterruptedException("local-stop"));
                }));
                assertTrue(Thread.interrupted(), "Caller interrupt flag must be restored after local interruption");
            } finally {
                Thread.interrupted();
            }

            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testLoadInTransactionEndToEndAndErrorPropagation() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_in_tx_e2e_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final JtParentDao checkedTxDao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        doReturn(JtParentDao.class).when(checkedTxDao).targetDaoInterface();
        doReturn(JtParent.class).when(checkedTxDao).targetEntityClass();
        doReturn("jt_parent").when(checkedTxDao).targetTableName();
        doReturn(ds).when(checkedTxDao).dataSource();

        final JtParentUncheckedDao uncheckedTxDao = mock(JtParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(JtParentUncheckedDao.class).when(uncheckedTxDao).targetDaoInterface();
        doReturn(JtParent.class).when(uncheckedTxDao).targetEntityClass();
        doReturn("jt_parent").when(uncheckedTxDao).targetTableName();
        doReturn(ds).when(uncheckedTxDao).dataSource();

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used inside an active transaction");
        };

        try (SqlTransaction tx = JdbcUtil.beginTransaction(ds)) {
            final JtParent pChecked = new JtParent(1L);
            final SQLException sqlFail = new SQLException("in-tx-checked-sql");
            doThrow(sqlFail).when(checkedTxDao).loadJoinEntities(pChecked, "ones");
            assertSame(sqlFail, assertThrows(SQLException.class, () -> checkedTxDao.loadJoinEntities(pChecked, List.of("ones", "twos"), forbiddenExecutor)));
            verify(checkedTxDao, never()).loadJoinEntities(pChecked, "twos");

            // Checked Error carrying SQLException cause propagates as the exact Error instance (fail-fast).
            final JtParent pCheckedErr = new JtParent(2L);
            final AssertionError checkedErr = new AssertionError("in-tx-checked-error", sqlFail);
            doThrow(checkedErr).when(checkedTxDao).loadJoinEntities(pCheckedErr, "ones");
            assertSame(checkedErr,
                    assertThrows(AssertionError.class, () -> checkedTxDao.loadJoinEntities(pCheckedErr, List.of("ones", "twos"), forbiddenExecutor)));
            verify(checkedTxDao, never()).loadJoinEntities(pCheckedErr, "twos");

            // Unchecked Spring CannotGetJdbcConnectionException with SQLException cause translates to UncheckedSQLException (fail-fast).
            final JtParent pUnchecked = new JtParent(3L);
            final SQLException springCause = new SQLException("in-tx-spring-sql");
            doThrow(new CannotGetJdbcConnectionException("spring", springCause)).when(uncheckedTxDao).loadJoinEntities(pUnchecked, "ones");
            final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                    () -> uncheckedTxDao.loadJoinEntities(pUnchecked, List.of("ones", "twos"), forbiddenExecutor));
            assertSame(springCause, uncheckedThrown.getCause());
            verify(uncheckedTxDao, never()).loadJoinEntities(pUnchecked, "twos");

            // Unchecked Error carrying SQLException cause propagates as the exact Error instance (collection overload too).
            final List<JtParent> pUncheckedErrCol = List.of(new JtParent(4L));
            final LinkageError uncheckedErr = new LinkageError("in-tx-unchecked-error");
            doThrow(uncheckedErr).when(uncheckedTxDao).loadJoinEntities(pUncheckedErrCol, "ones");
            assertSame(uncheckedErr,
                    assertThrows(LinkageError.class, () -> uncheckedTxDao.loadJoinEntities(pUncheckedErrCol, List.of("ones", "twos"), forbiddenExecutor)));
            verify(uncheckedTxDao, never()).loadJoinEntities(pUncheckedErrCol, "twos");

            tx.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testUnifiedWaitInterruptionRecordsAtMostOne() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_wait_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final JtParentDao dao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(dao).dataSource();

        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread caller = Thread.currentThread();
        final AtomicReference<Future<?>> future0Ref = new AtomicReference<>();
        final AtomicReference<Throwable> driverFailure = new AtomicReference<>();
        final AtomicReference<Thread> driverRef = new AtomicReference<>();

        final AtomicInteger submitCount = new AtomicInteger();
        final Executor rejectingSecond = cmd -> {
            if (submitCount.getAndIncrement() == 0) {
                future0Ref.set((Future<?>) cmd);
                pool.execute(cmd);
            } else {
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                caller.interrupt(); // Wait interruption #1 (caught in submit()'s future.get()).
                final Thread driver = new Thread(() -> {
                    try {
                        assertTrue(awaitCondition(() -> !caller.isInterrupted() && caller.getState() == Thread.State.WAITING, 5_000),
                                "caller must consume first interrupt in future.get() and re-enter WAITING");
                        assertTrue(future0Ref.get().cancel(false));
                        assertTrue(awaitCondition(() -> isWaitingInCloseAndAwait(caller), 5_000),
                                "caller must enter Object.wait() inside JoinAction.closeAndAwait()");
                        caller.interrupt(); // Wait interruption #2 (caught inside JoinAction.closeAndAwait()).
                        assertTrue(awaitCondition(() -> !caller.isInterrupted() && isWaitingInCloseAndAwait(caller), 5_000),
                                "closeAndAwait() must catch second interrupt and resume waiting");
                    } catch (final Throwable t) {
                        driverFailure.set(t);
                    } finally {
                        release.countDown();
                    }
                }, "join-submit-double-interrupt-driver");
                driverRef.set(driver);
                driver.start();
                throw new RejectedExecutionException("second-rejected");
            }
        };

        try {
            Thread.interrupted();
            final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                    () -> JoinTasks.load(dao, List.of("ones", "twos"), rejectingSecond, prop -> {
                        started.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));

            final boolean interrupted = Thread.interrupted();
            if (driverRef.get() != null) {
                driverRef.get().join(5_000);
            }
            assertNull(driverFailure.get(), () -> "driver failed: " + driverFailure.get());
            assertTrue(interrupted, "Caller interrupt status must be restored");
            final long waitInterruptCount = Arrays.stream(thrown.getSuppressed()).filter(InterruptedException.class::isInstance).count();
            assertEquals(1, waitInterruptCount, "At most one wait InterruptedException should be attached across future.get() and closeAndAwait()");
            assertTrue(Arrays.stream(thrown.getSuppressed()).anyMatch(CancellationException.class::isInstance),
                    "CancellationException must also be recorded on the rejection");
        } finally {
            Thread.interrupted();
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void testAwaitAllPostSubmitWaitInterruptionDedupAcrossGetAndCloseAndAwait() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_awaitall_wait_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final JtParentDao dao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(dao).dataSource();

        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread caller = Thread.currentThread();
        final AtomicReference<Future<?>> future0Ref = new AtomicReference<>();
        final AtomicReference<Throwable> driverFailure = new AtomicReference<>();
        final AtomicReference<Thread> driverRef = new AtomicReference<>();

        final Executor acceptingExecutor = cmd -> {
            future0Ref.set((Future<?>) cmd);
            pool.execute(cmd);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            caller.interrupt(); // Wait interruption #1 (caught in awaitAll's future.get()).
            final Thread driver = new Thread(() -> {
                try {
                    assertTrue(awaitCondition(() -> !caller.isInterrupted() && caller.getState() == Thread.State.WAITING, 5_000),
                            "caller must consume first interrupt in awaitAll's future.get() and re-enter WAITING");
                    assertTrue(future0Ref.get().cancel(false));
                    assertTrue(awaitCondition(() -> isWaitingInCloseAndAwait(caller), 5_000),
                            "caller must enter Object.wait() inside JoinAction.closeAndAwait()");
                    caller.interrupt(); // Wait interruption #2 (caught inside closeAndAwait()).
                    assertTrue(awaitCondition(() -> !caller.isInterrupted() && isWaitingInCloseAndAwait(caller), 5_000),
                            "closeAndAwait() must catch second interrupt and resume waiting");
                } catch (final Throwable t) {
                    driverFailure.set(t);
                } finally {
                    release.countDown();
                }
            }, "join-awaitall-double-interrupt-driver");
            driverRef.set(driver);
            driver.start();
        };

        try {
            Thread.interrupted();
            final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                    () -> JoinTasks.load(dao, List.of("ones"), acceptingExecutor, prop -> {
                        started.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));

            final boolean interrupted = Thread.interrupted();
            if (driverRef.get() != null) {
                driverRef.get().join(5_000);
            }
            assertNull(driverFailure.get(), () -> "driver failed: " + driverFailure.get());
            assertTrue(interrupted, "Caller interrupt status must be restored");
            assertTrue(thrown.getCause() instanceof InterruptedException);
            final Throwable primary = thrown.getCause();
            assertEquals(0, Arrays.stream(primary.getSuppressed()).filter(InterruptedException.class::isInstance).count(),
                    "Second wait InterruptedException in closeAndAwait() must be deduplicated");
            assertEquals(0, Arrays.stream(thrown.getSuppressed()).filter(InterruptedException.class::isInstance).count());
            assertTrue(Arrays.stream(primary.getSuppressed()).anyMatch(CancellationException.class::isInstance),
                    "CancellationException must remain suppressed on the first wait interruption");
        } finally {
            Thread.interrupted();
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void testRunPinnedAndCallPinnedPreserveOuterPinAndClearOnNestedFailure() throws SQLException {
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final JtParentDao customDao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        final JtParentDao nested = mock(JtParentDao.class);
        doReturn(ds2).when(nested).dataSource();
        final AtomicInteger customDsCalls = new AtomicInteger();
        doAnswer(inv -> {
            customDsCalls.incrementAndGet();
            return ds2;
        }).when(customDao).dataSource();

        DaoUtil.withPinnedDataSource(customDao, ds1, () -> {
            JoinTasks.runPinned(customDao, () -> assertSame(ds1, DaoUtil.pinnedDataSource(customDao)));
            final String v = JoinTasks.callPinned(customDao, () -> {
                // A failed nested lookup must not let the outer helper populate a cached parent.
                final SQLException failure = new SQLException("nested lookup failed");
                assertSame(failure, assertThrows(SQLException.class, () -> JoinTasks.callPinned(nested, () -> {
                    assertTrue(DaoUtil.isReadingJoinParent(nested));
                    assertSame(ds2, DaoUtil.pinnedDataSource(nested));
                    throw failure;
                })));
                assertTrue(DaoUtil.isReadingJoinParent(customDao));
                assertFalse(DaoUtil.isReadingJoinParent(nested));
                assertSame(ds1, DaoUtil.pinnedDataSource(customDao));
                return "pinned";
            });
            assertEquals("pinned", v);
            assertFalse(DaoUtil.isReadingJoinParent(customDao));
            return null;
        });
        assertEquals(0, customDsCalls.get(), "nested runPinned/callPinned must not re-query dataSource() when an outer pin is active");
        assertNull(DaoUtil.pinnedDataSource(customDao));

        // Outside an outer pin, runPinned/callPinned resolves dataSource() once and clears the pin afterward.
        JoinTasks.runPinned(customDao, () -> assertSame(ds2, DaoUtil.pinnedDataSource(customDao)));
        assertEquals(1, customDsCalls.get());
        assertNull(DaoUtil.pinnedDataSource(customDao));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testOuterPinnedDataSourceHonoredByJoinTasksAndDeleteInTransaction() throws Exception {
        final JdbcDataSource ds1 = new JdbcDataSource();
        ds1.setURL("jdbc:h2:mem:outer_pin_1_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource ds2 = new JdbcDataSource();
        ds2.setURL("jdbc:h2:mem:outer_pin_2_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        final JtParentDao customDao = mock(JtParentDao.class, CALLS_REAL_METHODS);
        doReturn(JtParentDao.class).when(customDao).targetDaoInterface();
        doReturn(JtParent.class).when(customDao).targetEntityClass();
        doReturn("jt_parent").when(customDao).targetTableName();

        final AtomicInteger dsCalls = new AtomicInteger();
        doAnswer(inv -> {
            dsCalls.incrementAndGet();
            return ds2;
        }).when(customDao).dataSource();

        final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
        pinTlField.setAccessible(true);
        final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

        final JtParent parent = new JtParent(1L);
        final List<JtParent> parents = List.of(parent);
        final List<DataSource> observedDs = new ArrayList<>();
        final List<Object> observedFrames = new ArrayList<>();

        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 1;
        }).when(customDao).deleteJoinEntities(parent, "ones");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 2;
        }).when(customDao).deleteJoinEntities(parent, "twos");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 3;
        }).when(customDao).deleteJoinEntities(parents, "ones");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 4;
        }).when(customDao).deleteJoinEntities(parents, "twos");

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used when in a transaction");
        };

        DaoUtil.withPinnedDataSource(customDao, ds1, () -> {
            final Object outerFrame = pinTl.get();
            assertNotNull(outerFrame);

            // 1) transactionState outside a transaction honors outer pin without calling dataSource().
            final JoinTasks.TransactionState outsideTx = JoinTasks.transactionState(customDao);
            assertSame(customDao, outsideTx.dao());
            assertSame(ds1, outsideTx.dataSource());
            assertFalse(outsideTx.inTransaction());
            assertEquals(0, dsCalls.get());

            // 2) deleteInTransaction outside an active tx opens tx on ds1 without calling dataSource() or pushing a redundant frame.
            observedDs.clear();
            observedFrames.clear();
            assertEquals(3, customDao.deleteJoinEntities(parent, List.of("ones", "twos")));
            assertEquals(List.of(ds1, ds1), observedDs);
            assertEquals(2, observedFrames.size());
            assertSame(outerFrame, observedFrames.get(0));
            assertSame(outerFrame, observedFrames.get(1));
            assertEquals(0, dsCalls.get());

            // 3) Inside a transaction on ds1: transactionState, JoinTasks.load, and Executor delete overloads all honor ds1 without extra frames.
            try (SqlTransaction tx1 = JdbcUtil.beginTransaction(ds1)) {
                final JoinTasks.TransactionState insideTx = JoinTasks.transactionState(customDao);
                assertSame(ds1, insideTx.dataSource());
                assertTrue(insideTx.inTransaction());
                assertEquals(0, dsCalls.get());

                final List<String> loadedProps = new ArrayList<>();
                JoinTasks.load(customDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                    assertSame(ds1, DaoUtil.pinnedDataSource(customDao));
                    assertSame(outerFrame, pinTl.get());
                    loadedProps.add(prop);
                });
                assertEquals(List.of("ones", "twos"), loadedProps);
                assertEquals(0, dsCalls.get());

                observedDs.clear();
                observedFrames.clear();
                assertEquals(1, customDao.deleteJoinEntities(parent, List.of("ones"), forbiddenExecutor));
                assertEquals(3, customDao.deleteJoinEntities(parent, List.of("ones", "twos"), forbiddenExecutor));
                assertEquals(3, customDao.deleteJoinEntities(parents, List.of("ones"), forbiddenExecutor));
                assertEquals(7, customDao.deleteJoinEntities(parents, List.of("ones", "twos"), forbiddenExecutor));
                assertEquals(6, observedDs.size());
                for (int i = 0; i < observedDs.size(); i++) {
                    assertSame(ds1, observedDs.get(i));
                    assertSame(outerFrame, observedFrames.get(i));
                }
                assertEquals(0, dsCalls.get());

                tx1.rollbackIfNotCommitted();
            }

            return null;
        });

        assertEquals(0, dsCalls.get(), "outer pin must prevent any call to customDao.dataSource()");
        assertNull(DaoUtil.pinnedDataSource(customDao));
        assertNull(pinTl.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pinnedStreamsCloseParentsAndRestoreTheRouteOnShortReadsAndFailures() throws SQLException {
        final JtParentDao dao = mock(JtParentDao.class);
        final Condition cond = Filters.alwaysTrue();
        final JtParent row = new JtParent(1L);
        for (final DataSource ds : Arrays.asList(new JdbcDataSource(), null)) {
            doReturn(ds).when(dao).dataSource();
            final AtomicInteger closes = new AtomicInteger();
            for (final boolean fail : List.of(false, true)) {
                final Stream<JtParent> parent = Stream.of(row, row).onClose(closes::incrementAndGet);
                doReturn(parent).when(dao).stream((Collection<String>) null, cond);
                final SQLException failure = new SQLException("load failed");
                try (Stream<JtParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
                    assertSame(ds, DaoUtil.pinnedDataSource(dao));
                    if (fail) {
                        throw failure;
                    }
                })) {
                    if (fail) {
                        assertSame(failure, assertThrows(UncheckedSQLException.class, joined::toList).getCause());
                    } else {
                        assertSame(row, joined.first().get());
                    }
                }
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(fail ? 2 : 1, closes.get());
            }

            final Stream<JtParent> broken = mock(Stream.class);
            final IllegalStateException split = new IllegalStateException("split failed");
            doThrow(split).when(broken).split(JdbcUtil.DEFAULT_BATCH_SIZE);
            doReturn(broken).when(dao).stream((Collection<String>) null, cond);
            try (Stream<JtParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
            })) {
                assertSame(split, assertThrows(IllegalStateException.class, joined::toList));
            }
            verify(broken).close();
            assertNull(DaoUtil.pinnedDataSource(dao));

            // Null parent stream skips parent.close() in try-with-resources while still releasing the pin
            doReturn(null).when(dao).stream((Collection<String>) null, cond);
            try (Stream<JtParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
            })) {
                assertThrows(NullPointerException.class, joined::toList);
            }
            assertNull(DaoUtil.pinnedDataSource(dao));

            // Close failure during pipeline setup failure is attached as suppressed
            final Stream<JtParent> brokenClose = mock(Stream.class);
            final IllegalStateException splitErr = new IllegalStateException("split failed");
            final RuntimeException closeErr = new RuntimeException("close failed");
            doThrow(splitErr).when(brokenClose).split(JdbcUtil.DEFAULT_BATCH_SIZE);
            doThrow(closeErr).when(brokenClose).close();
            doReturn(brokenClose).when(dao).stream((Collection<String>) null, cond);
            try (Stream<JtParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
            })) {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, joined::toList);
                assertSame(splitErr, thrown);
                assertEquals(List.of(closeErr), Arrays.asList(thrown.getSuppressed()));
            }
            assertNull(DaoUtil.pinnedDataSource(dao));
        }
    }

    @Test
    void deleteWithNoNamesReturnsZeroWithoutInvokingExecutorOrObservers() throws SQLException {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource ds = mock(DataSource.class);
        final Executor executor = mock(Executor.class);
        final AtomicInteger observerCalls = new AtomicInteger();
        final JoinTasks.TransactionState txState = new JoinTasks.TransactionState(dao, ds, false);

        final int deleted = DaoUtil.withJoinDeleteObserver(dao, (names, count, source) -> observerCalls.incrementAndGet(),
                () -> JoinTasks.delete(dao, txState, List.of(), executor, name -> 1));

        assertEquals(0, deleted);
        assertEquals(0, observerCalls.get());
        verifyNoInteractions(executor);
    }

    @Test
    void repeatedWaitInterruptionsDuringJoinLoadRecordOnlyTheFirst() throws Exception {
        final CheckedParentDao dao = mock(CheckedParentDao.class);
        final DataSource ds = mock(DataSource.class);
        when(dao.dataSource()).thenReturn(ds);
        final Thread caller = Thread.currentThread();
        final CountDownLatch taskStarted = new CountDownLatch(1);
        final CountDownLatch releaseTask = new CountDownLatch(1);
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            final Future<?> interrupter = pool.submit(() -> {
                try {
                    awaitLatch(taskStarted);
                    awaitWaiting(caller);
                    interruptAndAwaitWaiting(caller);
                    caller.interrupt();
                } finally {
                    releaseTask.countDown();
                }
            });

            final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                    () -> JoinTasks.load(dao, List.of("orders"), pool, name -> {
                        taskStarted.countDown();
                        awaitLatch(releaseTask);
                    }));
            assertTrue(Thread.interrupted());
            assertEquals(0, thrown.getSuppressed().length);
            interrupter.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void isReadingParentReturnsFalseForNullDao() {
        assertFalse(JoinTasks.isReadingParent(null));
    }

    @Test
    void submitWithPlainSubmitterCollectsCancelledPriorFutureOnRejection() {
        final RejectedExecutionException rejected = new RejectedExecutionException("pool full");
        final ContinuableFuture<Void> cancelled = ContinuableFuture.run(() -> {
        }, task -> {
        });
        assertTrue(cancelled.cancel(true));

        final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class, () -> JoinTasks.submit(List.of("first", "second"), name -> {
            if ("first".equals(name)) {
                return cancelled;
            }
            throw rejected;
        }));

        assertSame(rejected, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(thrown.getSuppressed()[0] instanceof CancellationException);
    }

    private static void awaitWaiting(final Thread thread) {
        assertTrue(awaitCondition(() -> !thread.isInterrupted() && thread.getState() == Thread.State.WAITING, 5_000),
                () -> "The thread should wait but is " + thread.getState());
    }

    // WHY its state isn't enough: a thread that leaves a wait because of the interruption still reports WAITING for a moment,
    // also when its interrupt flag is already cleared. Only a higher number of waits shows that it waits again.
    private static void interruptAndAwaitWaiting(final Thread thread) {
        final long waits = waitCount(thread);
        thread.interrupt();
        assertTrue(awaitCondition(() -> waitCount(thread) > waits, 5_000), () -> "The thread should wait again but is " + thread.getState());
        awaitWaiting(thread);
    }

    private static long waitCount(final Thread thread) {
        return ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId()).getWaitedCount();
    }

    private static void awaitLatch(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrow(final Throwable failure) throws E {
        throw (E) failure;
    }

    // Submits one task per failure, each run at once and failing with it, then a task whose submission fails with rejected.
    private static void submitFailingThenRejected(final RejectedExecutionException rejected, final Throwable... taskFailures) {
        final List<String> names = new ArrayList<>();

        for (int i = 0; i <= taskFailures.length; i++) {
            names.add("p" + i);
        }

        JoinTasks.<Void> submit(names, name -> {
            final int i = Integer.parseInt(name.substring(1));

            if (i == taskFailures.length) {
                throw rejected;
            }

            return ContinuableFuture.run(() -> {
                if (taskFailures[i] instanceof final Error error) {
                    throw error;
                }

                throw (Exception) taskFailures[i];
            }, Runnable::run);
        });
    }
}
