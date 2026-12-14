package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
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

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.util.ContinuableFuture;

/**
 * The parallel ({@code Executor}) join loads and deletes rethrow an {@link Error} a task threw as itself, also when the
 * {@code Error} carries an {@link SQLException} as its cause.
 */
class JoinEntityParallelTaskErrorTest extends TestBase {

    // Regression guard (never released): during 4.10.1 development a task failing with new AssertionError("...", sqlEx) was
    // reported as that SQLException (checked DAOs) or as an UncheckedSQLException around it (unchecked DAOs) instead of the
    // AssertionError, which the sequential overloads report.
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

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // BUG FIX: when the submission of a join task was rejected, an Error a task submitted before it threw stayed suppressed
    // under the RejectedExecutionException, while the completion of the tasks rethrows the first Error a task threw (see
    // DaoUtil.complete): a caller handling the rejection went on after a LinkageError. The Error is now thrown, with the
    // rejection suppressed on it; an ordinary task failure stays suppressed under the rejection.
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
                throw JoinEntityParallelTaskErrorTest.<RuntimeException> sneakyThrow(interrupted);
            }

            return ContinuableFuture.run(() -> {
                throw earlier;
            }, Runnable::run);
        }));

        assertSame(interrupted, thrown);
        assertEquals(List.of(earlier), Arrays.asList(thrown.getSuppressed()));
        assertTrue(Thread.interrupted());
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void transactionalJoinStopsAtTheFirstSqlFailureAndReleasesItsPinnedDataSource(final boolean unchecked, final boolean wrapped) {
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
    void anInconclusiveTransactionCheckPreservesOnlyTheCallersInterrupt(final String mode, final boolean interrupted) throws SQLException {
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

    // An executor can report a checked failure before returning a future. The unchecked
    // facade must translate it just once, including for the overloads that take a batch.
    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    @SuppressWarnings("deprecation")
    void uncheckedJoinWrapsAnUndeclaredSqlSubmissionFailure(final boolean delete, final boolean collection) {
        final UncheckedParentDao dao = mock(UncheckedParentDao.class, CALLS_REAL_METHODS);
        when(dao.dataSource()).thenReturn(mock(DataSource.class));
        final Parent parent = new Parent();
        final SQLException cause = new SQLException("submission");
        final Executor executor = command -> {
            throw JoinEntityParallelTaskErrorTest.<RuntimeException> sneakyThrow(cause);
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
                    callerThread.get().interrupt();
                    awaitWaiting(callerThread.get());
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

    private static void awaitWaiting(final Thread thread) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((thread.getState() != Thread.State.WAITING || thread.isInterrupted()) && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(Thread.State.WAITING, thread.getState());
        assertFalse(thread.isInterrupted());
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
        // A late promotion of the first failure used to leave first -> second -> first.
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
                callerThread.get().interrupt();
                awaitWaiting(callerThread.get());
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

    private static void awaitLatch(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void aRejectedTaskThatWasQueuedCannotRunAfterTheJoinReturns() {
        final var dao = mock(CheckedParentDao.class);
        final var queued = new java.util.ArrayList<Runnable>();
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

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrow(final Throwable failure) throws E {
        throw (E) failure;
    }

    // Submits one task per failure, each run at once and failing with it, then a task whose submission fails with rejected.
    private static void submitFailingThenRejected(final RejectedExecutionException rejected, final Throwable... taskFailures) {
        final List<String> names = new java.util.ArrayList<>();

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

    // The same through the Executor overloads: the first task runs and throws a LinkageError, the executor rejects the second.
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

    // BUG FIX: inside a transaction the parallel join loads run their tasks on the calling thread; an InterruptedException a task
    // threw there was reported as one from another thread, so the calling thread lost its interrupt request. A worker
    // thread's interruption must leave the caller's status alone.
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
            final org.junit.jupiter.api.function.Executable call = () -> {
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

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }
}
