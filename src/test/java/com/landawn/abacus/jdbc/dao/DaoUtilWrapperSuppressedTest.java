package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.ContinuableFuture;

/**
 * BUG FIX: the completion methods (and {@code uncheckedSql}) unwrap {@code ExecutionException}, {@code InvocationTargetException}
 * and {@code UndeclaredThrowableException} wrappers, but moved only the suppressed failures of the outermost one (and, for
 * an SQLException carried as a cause, of the last unwrapped one) to the exception thrown: a failure suppressed on an
 * intermediate wrapper became unreachable. Those of every dropped wrapper are now moved, once each.
 */
class DaoUtilWrapperSuppressedTest extends TestBase {

    private static final int COMPLETE = 0;
    private static final int UNCHECKED_COMPLETE = 1;
    private static final int COMPLETE_SUM = 2;
    private static final int UNCHECKED_COMPLETE_SUM = 3;

    @Test
    void workerFailureTranslationRetainsTheOriginalSqlFailureAndWrapperDiagnostics() {
        final SQLException sql = new SQLException("worker query");
        final IOException cleanup = new IOException("cleanup");
        final InvocationTargetException carrier = wrapped(sql, cleanup);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.throwUncheckedSQLException.accept(carrier));
        assertSame(sql, thrown.getCause());
        assertSuppressed(thrown, cleanup);
    }

    @Test
    void carrierWithoutACauseRemainsTheReportedFailure() {
        final InvocationTargetException carrier = new InvocationTargetException(null);
        assertSame(carrier, DaoUtil.unwrapCarrier(carrier));
    }

    @Test
    void unwrappingStopsAtSelfReferencesAndCycles() {
        final InvocationTargetException first = mock(InvocationTargetException.class);
        final InvocationTargetException second = mock(InvocationTargetException.class);
        when(first.getCause()).thenReturn(first);
        assertSame(first, DaoUtil.unwrapCarrier(first));

        when(first.getCause()).thenReturn(second);
        when(second.getCause()).thenReturn(first);
        final Throwable result = DaoUtil.unwrapCarrier(first);
        assertTrue(result == first || result == second);
    }

    @Test
    void submittedTaskErrorCannotDisplaceAWrappedVmError() {
        final var vm = new OutOfMemoryError("simulated");
        final var carrier = new java.util.concurrent.CompletionException(vm);
        final var later = new AssertionError("later");
        assertSame(carrier, DaoUtil.collectSubmittedTaskFailure(carrier, later));
        assertSuppressed(carrier, later);
    }

    @Test
    void promotionIndexesFailuresAlreadySuppressedByTheNewCarrier() {
        final var error = new AssertionError("task error");
        final var extra = new SQLException("cleanup");
        final var promoted = new java.util.concurrent.CompletionException(error);
        promoted.addSuppressed(extra);
        final List<ContinuableFuture<Void>> tasks = new java.util.ArrayList<>();
        for (final Exception failure : List.of(new SQLException("one"), new SQLException("two"), promoted,
                new java.util.concurrent.CompletionException(extra))) {
            tasks.add(ContinuableFuture.run(() -> {
                throw failure;
            }, Runnable::run));
        }
        assertSame(error, assertThrows(AssertionError.class, () -> DaoUtil.complete(tasks)));
        assertSuppressed(error, extra);
        assertTrue(Arrays.stream(error.getSuppressed()).noneMatch(e -> e.getCause() == extra));
    }

    @Test
    void twoPromotionsDoNotReportTheFirstTaskTwice() {
        final var first = new SQLException("first");
        final var second = new AssertionError("second");
        final var third = new StackOverflowError("third");
        final List<ContinuableFuture<Void>> tasks = new java.util.ArrayList<>();
        for (final Throwable error : List.of(first, second, third, first)) {
            tasks.add(ContinuableFuture.run(() -> {
                throw new java.util.concurrent.CompletionException(error);
            }, Runnable::run));
        }
        assertSame(third, assertThrows(StackOverflowError.class, () -> DaoUtil.complete(tasks)));
        assertSuppressed(third, second);
        assertEquals(1, second.getSuppressed().length);
        assertSame(first, second.getSuppressed()[0].getCause());
        assertTrue(Arrays.stream(third.getSuppressed()).noneMatch(e -> e == first || e.getCause() == first));
    }

    /** ITE(UTE(failure)), with {@code intermediate} suppressed on the UndeclaredThrowableException. */
    private static InvocationTargetException wrapped(final Throwable failure, final Throwable intermediate) {
        final UndeclaredThrowableException ute = new UndeclaredThrowableException(failure);
        ute.addSuppressed(intermediate);
        return new InvocationTargetException(ute);
    }

    private static Executable completion(final int variant, final Exception taskFailure, final Exception laterFailure) {
        final List<ContinuableFuture<Void>> runs = List.of(ContinuableFuture.run(() -> {
            throw taskFailure;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw laterFailure;
        }, Runnable::run));
        final List<ContinuableFuture<Integer>> calls = List.of(ContinuableFuture.call(() -> {
            throw taskFailure;
        }, Runnable::run), ContinuableFuture.call(() -> {
            throw laterFailure;
        }, Runnable::run));

        return () -> {
            switch (variant) {
                case COMPLETE -> DaoUtil.complete(runs);
                case UNCHECKED_COMPLETE -> DaoUtil.uncheckedComplete(runs);
                case COMPLETE_SUM -> DaoUtil.completeSum(calls);
                default -> DaoUtil.uncheckedCompleteSum(calls);
            }
        };
    }

    private static void assertSuppressed(final Throwable thrown, final Throwable... expected) {
        final List<Throwable> suppressed = Arrays.asList(thrown.getSuppressed());

        for (final Throwable e : expected) {
            assertTrue(suppressed.stream().filter(s -> s == e).count() == 1, () -> "expected once: " + e + " in " + suppressed);
        }

        assertTrue(!suppressed.contains(thrown), "no self-suppression");
    }

    @Test
    void sqlFailureInsideNestedWrappers_checkedCompletion_keepsTheIntermediateSuppressedFailure() {
        for (final int variant : new int[] { COMPLETE, COMPLETE_SUM }) {
            final SQLException sqlEx = new SQLException("task");
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final SQLException thrown = assertThrows(SQLException.class, completion(variant, wrapped(sqlEx, intermediate), later));

            assertSame(sqlEx, thrown, "variant " + variant);
            assertSuppressed(thrown, intermediate, later);
        }
    }

    @Test
    void sqlFailureInsideNestedWrappers_uncheckedCompletion_keepsTheIntermediateSuppressedFailure() {
        for (final int variant : new int[] { UNCHECKED_COMPLETE, UNCHECKED_COMPLETE_SUM }) {
            final SQLException sqlEx = new SQLException("task");
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, completion(variant, wrapped(sqlEx, intermediate), later));

            assertSame(sqlEx, thrown.getCause(), "variant " + variant);
            assertSuppressed(sqlEx, intermediate, later);
        }
    }

    // An SQLException carried as the cause of the innermost unwrapped exception: the suppressed failures of every wrapper,
    // and of that exception, are kept.
    @Test
    void sqlCauseOfInnermostException_keepsSuppressedFailuresOfEveryDroppedException() {
        for (int variant = 0; variant < 4; variant++) {
            final SQLException sqlEx = new SQLException("task");
            final IllegalStateException carrier = new IllegalStateException("carrier", sqlEx);
            final IOException onCarrier = new IOException("on carrier");
            carrier.addSuppressed(onCarrier);
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final Throwable thrown = assertThrows(Exception.class, completion(variant, wrapped(carrier, intermediate), later));
            final Throwable sql = thrown instanceof UncheckedSQLException ? thrown.getCause() : thrown;

            assertSame(sqlEx, sql, "variant " + variant);
            assertSuppressed(sqlEx, intermediate, onCarrier, later);
        }
    }

    @Test
    void errorInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
        for (int variant = 0; variant < 4; variant++) {
            final LinkageError error = new LinkageError("task");
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final LinkageError thrown = assertThrows(LinkageError.class, completion(variant, wrapped(error, intermediate), later));

            assertSame(error, thrown, "variant " + variant);
            assertSuppressed(thrown, intermediate, later);
        }
    }

    @Test
    void runtimeFailureInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
        for (int variant = 0; variant < 4; variant++) {
            final IllegalStateException failure = new IllegalStateException("task");
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, completion(variant, wrapped(failure, intermediate), later));

            assertSame(failure, thrown, "variant " + variant);
            assertSuppressed(thrown, intermediate, later);
        }
    }

    // A checked non-SQL failure is wrapped by the conversion: the suppressed failures go to the wrapper thrown.
    @Test
    void checkedNonSqlFailureInsideNestedWrappers_keepsTheIntermediateSuppressedFailure() {
        for (int variant = 0; variant < 4; variant++) {
            final IOException failure = new IOException("task");
            final IOException intermediate = new IOException("cleanup of the task");
            final SQLException later = new SQLException("later task");

            final UncheckedIOException thrown = assertThrows(UncheckedIOException.class, completion(variant, wrapped(failure, intermediate), later));

            assertSame(failure, thrown.getCause(), "variant " + variant);
            assertSuppressed(thrown, intermediate, later);
        }
    }

    // Directly through the consumers: a failure suppressed on several wrappers (or already on the target) is added once,
    // and a wrapper suppressing the thrown exception itself does not make it suppress itself.
    @Test
    void consumers_addEachFailureOnceAndNeverTheTargetItself() {
        final SQLException sqlEx = new SQLException("task");
        final IOException shared = new IOException("shared");
        final IOException onTarget = new IOException("already on the target");
        sqlEx.addSuppressed(onTarget);
        final UndeclaredThrowableException ute = new UndeclaredThrowableException(sqlEx);
        ute.addSuppressed(shared);
        ute.addSuppressed(onTarget);
        ute.addSuppressed(sqlEx);
        final InvocationTargetException ite = new InvocationTargetException(ute);
        ite.addSuppressed(shared);

        final SQLException thrown = assertThrows(SQLException.class, () -> DaoUtil.throwSQLExceptionAction.accept(ite));

        assertSame(sqlEx, thrown);
        assertEquals(List.of(onTarget, shared), Arrays.asList(thrown.getSuppressed()));

        final SQLException sqlEx2 = new SQLException("task 2");
        final IOException intermediate = new IOException("intermediate");
        final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                () -> DaoUtil.throwUncheckedSQLException.accept(wrapped(sqlEx2, intermediate)));

        assertSame(sqlEx2, uncheckedThrown.getCause());
        assertEquals(List.of(intermediate), Arrays.asList(sqlEx2.getSuppressed()));
    }

    // A calling-thread failure of an unchecked DAO statement builder (a DAO proxy's UndeclaredThrowableException around
    // an InvocationTargetException) keeps an intermediate wrapper's suppressed failure.
    @Test
    void uncheckedSql_keepsTheIntermediateSuppressedFailure() {
        final SQLException sqlEx = new SQLException("prepare");
        final IOException intermediate = new IOException("intermediate");
        final InvocationTargetException ite = new InvocationTargetException(sqlEx);
        ite.addSuppressed(intermediate);
        final UndeclaredThrowableException failure = new UndeclaredThrowableException(ite);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> DaoUtil.uncheckedSql(() -> {
            throw failure;
        }));

        assertSame(sqlEx, thrown.getCause());
        assertEquals(List.of(intermediate), Arrays.asList(sqlEx.getSuppressed()));
    }

    // The Error guard of throwUnchecked on the calling-thread path: an Error carrying an SQLException (thrown through a
    // DAO proxy's UndeclaredThrowableException) is rethrown as itself, not replaced by an UncheckedSQLException of its
    // cause, and keeps the suppressed failures of the dropped wrappers.
    @Test
    void uncheckedSql_rethrowsAnErrorCarryingAnSqlExceptionAsItself() {
        final SQLException sqlEx = new SQLException("prepare");
        final AssertionError error = new AssertionError("x", sqlEx);
        final IOException onUte = new IOException("on the UndeclaredThrowableException");
        final IOException onIte = new IOException("on the InvocationTargetException");
        final UndeclaredThrowableException ute = new UndeclaredThrowableException(error);
        ute.addSuppressed(onUte);
        final InvocationTargetException ite = new InvocationTargetException(ute);
        ite.addSuppressed(onIte);

        final AssertionError thrown = assertThrows(AssertionError.class, () -> DaoUtil.uncheckedSql(() -> {
            throw new UndeclaredThrowableException(error);
        }));

        assertSame(error, thrown);
        assertSame(sqlEx, thrown.getCause());

        final AssertionError thrownThroughWrappers = assertThrows(AssertionError.class, () -> DaoUtil.uncheckedSql(() -> {
            throw new UndeclaredThrowableException(ite);
        }));

        assertSame(error, thrownThroughWrappers);
        assertSuppressed(thrownThroughWrappers, onUte, onIte);
    }
}
