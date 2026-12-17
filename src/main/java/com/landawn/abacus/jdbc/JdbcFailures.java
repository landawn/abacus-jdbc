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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Throwables;

/** Preserves failures while JDBC cleanup, transaction callbacks and rollback actions finish. */
final class JdbcFailures {
    private JdbcFailures() {
    }

    /** Same as {@link #logCapturingError(Runnable, Throwable)} with no earlier failure: returns the appender failure, or {@code null}. */
    static Throwable logCapturingError(final Runnable diagnostic) {
        return logCapturingError(diagnostic, null);
    }

    /**
     * Runs a diagnostic whose failure is deferred until cleanup completes. The caller collects the result and throws it (or
     * attaches it to its own failure with {@link #mergePreservingVmError(Throwable, Throwable)}) once its cleanup is done.
     *
     * @param diagnostic the logging call alone, without application or cleanup work
     * @param earlierFailure the failures collected so far, or {@code null}
     * @return {@code earlierFailure} with an appender failure suppressed, or the appender failure if there was none; a
     *         {@link VirtualMachineError} of the appender is returned with {@code earlierFailure} suppressed, unless
     *         {@code earlierFailure} is a {@code VirtualMachineError} itself
     */
    static Throwable logCapturingError(final Runnable diagnostic, final Throwable earlierFailure) {
        try {
            JdbcUtil.logSafely(diagnostic);
            return earlierFailure;
        } catch (final Throwable logError) { //NOSONAR - appender Error must not skip state cleanup or replace earlierFailure
            // WHY: an OutOfMemoryError/StackOverflowError of the appender was suppressed under an earlier appender Error,
            // which the caller then reported, or attached to an ordinary failure, as the primary failure.
            return mergePreservingVmError(earlierFailure, logError);
        }
    }

    /**
     * Combines two failures, either of which can be absent: {@code primary} stays primary with {@code next} suppressed, unless
     * {@code next} is a {@link VirtualMachineError} and {@code primary} is not, in which case {@code next} becomes primary with
     * {@code primary} suppressed.
     *
     * @param <T> the common throwable type
     * @param primary the failure propagating or collected so far, or {@code null}
     * @param next the newly caught failure, or {@code null}
     * @return the failure to propagate
     */
    static <T extends Throwable> T mergePreservingVmError(final T primary, final T next) {
        if (primary == null) {
            return next;
        }

        if (next == null || next == primary) {
            return primary;
        }

        if (next instanceof VirtualMachineError && !(primary instanceof VirtualMachineError)) {
            addSuppressed(next, primary);
            return next;
        }

        addSuppressed(primary, next);
        return primary;
    }

    /**
     * Reports a cleanup failure when the caller is already propagating {@code primary}, if present.
     * An ordinary cleanup failure is suppressed on it. A {@link VirtualMachineError} takes precedence
     * over a non-VM failure, preserving that failure as suppressed. With no pending failure the
     * cleanup failure itself propagates.
     *
     * @param primary the failure already propagating, or {@code null} after success
     * @param cleanup the failure raised by cleanup
     */
    static void propagateCleanupFailure(final Throwable primary, final Throwable cleanup) {
        final Throwable failure = mergePreservingVmError(primary, cleanup);
        if (failure != primary) {
            throw rethrow(failure);
        }
    }

    /**
     * Runs a diagnostic about {@code failure}, which the caller throws (itself or wrapped) right afterwards. An appender
     * failure is attached to {@code failure} as suppressed, except a {@link VirtualMachineError}, which is thrown at once
     * with {@code failure} suppressed, unless {@code failure} is a {@code VirtualMachineError} itself.
     *
     * @param diagnostic the logging call alone, without application or cleanup work
     * @param failure the non-null failure the caller reports after the diagnostic
     */
    static void logBeforeThrowing(final Runnable diagnostic, final Throwable failure) {
        try {
            JdbcUtil.logSafely(diagnostic);
        } catch (final Throwable logError) { //NOSONAR - an ordinary appender Error must not replace failure
            propagateCleanupFailure(failure, logError);
        }
    }

    /** Recognizes unavailable JDBC features, including legacy method stubs and drivers reporting only an SQLState. */
    static boolean isFeatureNotSupported(final Throwable failure) {
        if (failure instanceof SQLFeatureNotSupportedException || failure instanceof UnsupportedOperationException || failure instanceof AbstractMethodError) {
            return true;
        }

        final String state = failure instanceof final SQLException sql ? sql.getSQLState() : null;
        return state != null && (state.startsWith("0A") || "HYC00".equals(state) || "S1C00".equals(state));
    }

    /** Restore the request only when the interruption is swallowed, wrapped or suppressed on this thread. */
    static void restoreInterruptIfInterrupted(final Throwable failure) {
        // Stream close handlers, logging callbacks, and JDK dynamic proxies can surface either form
        // directly or wrapped in InvocationTargetException / UndeclaredThrowableException. A diagnostic
        // discarded after success must preserve the interrupt just as a suppressed one does.
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof InterruptedException || current instanceof UncheckedInterruptedException) {
                Thread.currentThread().interrupt();
                return;
            }
            if (current instanceof final InvocationTargetException ite) {
                current = ite.getTargetException();
            } else if (current instanceof final UndeclaredThrowableException ute) {
                current = ute.getUndeclaredThrowable();
            } else {
                return;
            }
        }
    }

    /** JDBC iterators can attach a close failure to the unchecked wrapper after it was created. */
    static SQLException sqlCause(final UncheckedSQLException wrapper) {
        final SQLException cause = wrapper.getCause();
        copyAdditionalSuppressed(wrapper, cause, cause);
        return cause;
    }

    /** Abacus wrappers copy the cause's suppressed exceptions at construction. Preserve only new ones when replacing the wrapper. */
    static void copyAdditionalSuppressed(final Throwable wrapper, final Throwable cause, final Throwable target) {
        final Throwable[] original = cause.getSuppressed();
        outer: for (final Throwable failure : wrapper.getSuppressed()) {
            if (failure == cause) {
                continue;
            }
            for (final Throwable prior : original) {
                if (failure == prior) {
                    continue outer;
                }
            }
            // A try-with-resources close can have attached an interruption directly to the
            // wrapper. Preserve the thread's interrupt request when dropping that wrapper.
            addSuppressed(target, failure);
        }
    }

    /** A driver may reuse one failure for several calls. Self-suppression would mask it with an IllegalArgumentException. */
    static void addSuppressed(final Throwable primary, final Throwable secondary) {
        if (primary != secondary) {
            restoreInterruptIfInterrupted(secondary);
            primary.addSuppressed(secondary);
        }
    }

    /**
     * Uses an owned JDBC resource or LOB input and closes it once. A close failure is part of the operation
     * and propagates on success. Some drivers rethrow a stored failure while closing a statement
     * or draining its cursor. Ordinary try-with-resources would suppress it on itself and lose
     * the original failure. If both operations fail, the action failure is primary unless only
     * the close throws a {@link VirtualMachineError}. The other distinct failure is suppressed.
     *
     * <p><b>Checked-exception contract on {@code resource.close()}:</b> Because {@link AutoCloseable#close()}
     * declares {@link Exception}, callers must supply a resource whose {@code close()} throws only
     * {@link SQLException}, {@code E}, or unchecked throwables. If {@code action} completes normally and
     * {@code resource.close()} throws any other checked exception, it is propagated undeclared via
     * {@link #rethrow(Throwable)}.</p>
     *
     * @param <T> the JDBC resource type
     * @param <R> the operation's result type
     * @param <E> the operation's checked exception type, including IOException for LOB streams
     * @param resource the owned resource, possibly {@code null} for absent generated keys
     * @param action the operation, which must handle a missing resource when applicable
     * @return the operation's result
     * @throws SQLException if the operation or the close fails with a JDBC error
     * @throws E if the operation or the close fails with the declared checked exception
     */
    static <T extends AutoCloseable, R, E extends Exception> R useAndClose(final T resource, final Throwables.Function<? super T, ? extends R, E> action)
            throws SQLException, E {
        Throwable primary = null;
        try {
            return action.apply(resource);
        } catch (final Throwable failure) { // NOSONAR - also undeclared checked failures from callbacks
            primary = failure;
            throw failure;
        } finally {
            final Throwable failure = closeAndMerge(resource, primary);
            if (failure != primary) {
                throw rethrow(failure);
            }
        }
    }

    /** Keep the first failure across successive closes, allowing a VM error to take precedence. */
    static Throwable closeAndMerge(final AutoCloseable resource, final Throwable primary) {
        if (resource != null) {
            try {
                resource.close();
            } catch (final Throwable cleanup) { // NOSONAR - a driver can throw an undeclared checked exception
                return mergePreservingVmError(primary, cleanup);
            }
        }
        return primary;
    }

    /**
     * Propagates the original failure after cleanup, including a checked exception a driver, callback or
     * accessor threw without declaring it. The type parameter erases to {@link Throwable}, so a checked
     * failure keeps its identity and suppressed exceptions even across a callback boundary.
     *
     * @param <E> inferred as an unchecked type by the caller
     * @param failure the non-null failure to propagate
     * @return never returns, allowing {@code throw JdbcFailures.rethrow(failure)}
     * @throws E the original failure
     */
    @SuppressWarnings("unchecked")
    static <E extends Throwable> RuntimeException rethrow(final Throwable failure) throws E {
        throw (E) failure;
    }
}
