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

import java.lang.reflect.Array;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collection;
import java.util.function.Supplier;

import com.landawn.abacus.type.Type;

/**
 * Binds one row of positional parameters in JDBC order, starting at a given index. The same reader or
 * stream can occur at different positions, even across SET and WHERE or an expanded list. A driver can
 * consume it in the first setter, so the row is deferred from the first stream onwards and only inputs
 * used more than once are buffered and replayed. Call {@link #finish()} (or {@link #finishRow()} for a
 * batch) after the last value so deferred bindings reach the statement. Not thread-safe.
 */
final class PositionalBindings {
    private final AbstractQuery<?, ?> query;
    private final PreparedStatement statement;
    private final JdbcUtil.HandleProtection inputs;
    private int next;
    private Class<?> lastClass;
    private Type<Object> lastType;
    private AbstractQuery.PendingBindings<Integer> pending;

    /** Binds through {@code query}: values are reported to its binding observer and repeated inputs are buffered by it. */
    PositionalBindings(final AbstractQuery<?, ?> query, final int firstIndex) {
        this.query = query;
        statement = query.stmt;
        inputs = null;
        next = firstIndex;
    }

    /** Binds directly to a caller-owned statement from index 1; the caller owns all cleanup. */
    PositionalBindings(final PreparedStatement statement) {
        this(statement, null);
    }

    /** Binds as {@link #PositionalBindings(PreparedStatement)} does, reporting each value to {@code inputs} unless it is {@code null}. */
    PositionalBindings(final PreparedStatement statement, final JdbcUtil.HandleProtection inputs) {
        query = null;
        this.inputs = inputs;
        this.statement = statement;
        next = 1;
    }

    /** Returns the one-based JDBC index the next value will be bound to. */
    int nextIndex() {
        return next;
    }

    /** Binds {@code value} with the handler of its runtime class; {@code null} is bound with {@code setObject(index, null)}. */
    void add(final Object value) throws SQLException {
        if (value == null) {
            add(null, null);
        } else {
            // Homogeneous IN lists only need one runtime type lookup.
            final Class<?> cls = value.getClass();
            if (cls != lastClass) {
                // WHY: Update lastClass only after runtimeParameterType succeeds so a throwing lookup
                // never poisons the cache with cls paired against a stale lastType on subsequent add() calls.
                lastType = JdbcUtil.runtimeParameterType(value);
                lastClass = cls;
            }
            add(value, lastType);
        }
    }

    /** Binds {@code value} with {@code type}, unwrapping a built-in holder first; a {@code null} type falls back to {@code setObject}. */
    void add(final Object value, final Type<?> type) throws SQLException {
        // Unwrap before checking for shared streams, keeping custom handlers and typed nulls intact.
        if (Jdbc.needsHolderUnwrap(value, type)) {
            final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
            addUnwrapped(unwrapped.value(), unwrapped.type());
        } else {
            addUnwrapped(value, type);
        }
    }

    /** A named value may already have been unwrapped when the source was read. */
    @SuppressWarnings("unchecked")
    void addUnwrapped(final Object boundValue, final Type<?> type) throws SQLException {
        final Type<Object> handler = (Type<Object>) type;
        final boolean stream = JdbcUtil.usesBuiltInStreamBinding(boundValue, handler);
        if (pending == null && !stream) {
            bind(next++, boundValue, handler);
        } else {
            if (pending == null) {
                pending = new AbstractQuery.PendingBindings<>(this::bind, this::bufferInput);
            }
            pending.add(next++, boundValue, handler, stream);
        }
    }

    private void bind(final int index, final Object value, final Type<Object> handler) throws SQLException {
        if (query != null) {
            query.observeBinding(value);
        } else if (inputs != null) {
            inputs.observe(value);
        }
        Jdbc.setUnwrappedTypedParameter(statement, index, handler, value);
    }

    /**
     * Adds one {@code @BindList} expansion: every element of a collection or array, in iteration order. A {@code null}
     * list binds nothing, matching its empty rendering. Keep the common primitive arrays unboxed on the direct path.
     */
    void addList(final Object values) throws SQLException {
        if (values instanceof final Collection<?> collection) {
            for (final Object value : collection) {
                add(value);
            }
        } else if (pending == null && values instanceof final int[] ints) {
            for (final int value : ints) {
                statement.setInt(next++, value);
            }
        } else if (pending == null && values instanceof final long[] longs) {
            for (final long value : longs) {
                statement.setLong(next++, value);
            }
        } else if (pending == null && values instanceof final double[] doubles) {
            for (final double value : doubles) {
                statement.setDouble(next++, value);
            }
        } else if (values instanceof final String[] strings) {
            if (pending == null) {
                for (final String value : strings) {
                    statement.setString(next++, value);
                }
            } else {
                // A pending stream defers the list. Keep the declared String handler even for a null item.
                final Type<String> stringType = Type.of(String.class);
                for (final String value : strings) {
                    add(value, stringType);
                }
            }
        } else if (values instanceof final Object[] objects) {
            for (final Object value : objects) {
                add(value);
            }
        } else if (values != null) {
            for (int i = 0, len = Array.getLength(values); i < len; i++) {
                add(Array.get(values, i));
            }
        }
    }

    /** Binds the deferred part of the row, buffering only inputs that occur more than once. */
    void finish() throws SQLException {
        final AbstractQuery.PendingBindings<Integer> deferred = pending;
        if (deferred != null) {
            // Clear before binding so repeat finish() calls are idempotent and deferred inputs are not retained.
            pending = null;
            deferred.bind();
        }
    }

    /** Finish a batch row and release its deferred stream bindings before starting again at position one. */
    void finishRow() throws SQLException {
        try {
            finish();
        } finally {
            pending = null;
            next = 1;
        }
    }

    private Supplier<?> bufferInput(final Object source) throws SQLException {
        if (query != null) {
            return query.bufferInput(source);
        }

        // With a bare statement the caller owns all cleanup, even if the read fails.
        boolean closed = false;
        try {
            closed = statement.isClosed();
        } catch (final SQLException e) {
            // Older drivers can bind streams without reporting statement state.
            if (!JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final UnsupportedOperationException | AbstractMethodError ignored) {
            // The driver predates Statement.isClosed().
        }
        // Throw outside the try/catch so this exception is not routed through isFeatureNotSupported().
        if (closed) {
            throw new SQLException("Cannot buffer repeated parameters for a closed statement");
        }

        return JdbcUtil.bufferForRepeatedBinding(source, Long.MAX_VALUE);
    }
}
