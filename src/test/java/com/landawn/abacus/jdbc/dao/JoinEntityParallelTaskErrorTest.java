package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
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

    // Submits one task per failure, each run at once and failing with it, then a task whose submission fails with rejected.
    private static void submitFailingThenRejected(final RejectedExecutionException rejected, final Throwable... taskFailures) {
        final List<String> names = new java.util.ArrayList<>();

        for (int i = 0; i <= taskFailures.length; i++) {
            names.add("p" + i);
        }

        JoinEntityReadOps.<Void> submitJoinTasks(names, name -> {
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
    // threw there was reported as one from another thread, so the calling thread lost its interrupt request. Outside a
    // transaction, a task's InterruptedException says nothing about the calling thread, whose interrupt status is left alone.
    @ParameterizedTest(name = "unchecked={0}, inTransaction={1}, collection={2}")
    @CsvSource({ "false, true, false", "false, true, true", "true, true, false", "true, true, true", "false, false, false", "false, false, true",
            "true, false, false", "true, false, true" })
    @SuppressWarnings("unchecked")
    void parallelJoinLoadTaskInterruptedOnTheCallingThreadRestoresTheInterruptStatus(final boolean unchecked, final boolean inTransaction,
            final boolean collection) throws SQLException {
        final JoinEntityBase<Parent, ?> dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
        // No data source: taken to be in a transaction (JoinEntityReadOps.isInTransaction), so the tasks run on this thread.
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

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }
}
