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
import com.landawn.abacus.util.Throwables;

/** Preserves the first failure while JDBC cleanup, transaction callbacks and rollback actions finish. */
final class JdbcFailures {
    private JdbcFailures() {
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
     * the original failure.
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
            if (resource != null) {
                try {
                    resource.close();
                } catch (final Throwable cleanup) { // NOSONAR
                    if (primary == null) {
                        throw rethrow(cleanup);
                    }
                    addSuppressed(primary, cleanup);
                }
            }
        }
    }

    /** Either failure can be absent. An interruption propagated as the primary failure is left to its caller. */
    static <T extends Throwable> T withSuppressed(final T first, final T next) {
        if (first == null) {
            return next;
        }

        if (next != null) {
            addSuppressed(first, next);
        }

        return first;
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
