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
 * Binds one row in JDBC order. The same reader or stream can occur at different positions,
 * even across SET and WHERE or an expanded list. A driver can consume it in the first setter,
 * so defer the row from the first stream onwards and replay only inputs used more than once.
 */
final class PositionalBindings {
    private final AbstractQuery<?, ?> query;
    private final PreparedStatement statement;
    private int next;
    private Class<?> lastClass;
    private Type<Object> lastType;
    private AbstractQuery.PendingBindings<Integer> pending;

    PositionalBindings(final AbstractQuery<?, ?> query, final int firstIndex) {
        this.query = query;
        statement = query.stmt;
        next = firstIndex;
    }

    PositionalBindings(final PreparedStatement statement) {
        query = null;
        this.statement = statement;
        next = 1;
    }

    int nextIndex() {
        return next;
    }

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

    @SuppressWarnings("unchecked")
    void add(final Object value, final Type<?> type) throws SQLException {
        // The handler belongs to this position. Replacing it with the value's runtime type
        // would discard property conversions and change the way a typed null is sent.
        // WHY unwrap built-in holders here: holder-wrapped InputStream/Reader values (e.g., Optional<InputStream>,
        // Holder<Reader>, or Optional<Object> holding a stream) must be unwrapped before usesBuiltInStreamBinding
        // and PendingBindings.add so repeated positional streams are buffered and replayed consistently.
        final Object boundValue;
        final Type<Object> handler;
        if (Jdbc.needsHolderUnwrap(value, type)) {
            final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
            boundValue = unwrapped.value();
            handler = unwrapped.type();
        } else {
            boundValue = value;
            handler = (Type<Object>) type;
        }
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
        if (handler == null) {
            statement.setObject(index, value);
        } else {
            Jdbc.setUnwrappedTypedParameter(statement, index, handler, value);
        }
    }

    /** Adds one {@code @BindList} expansion. Keep the common primitive arrays unboxed on the direct path. */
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

    void finish() throws SQLException {
        if (pending != null) {
            pending.bind();
        }
    }

    /** Finish a batch row and release its deferred stream bindings before starting again at position one. */
    void finishRow() throws SQLException {
        finish();
        pending = null;
        next = 1;
    }

    private Supplier<?> bufferInput(final Object source) throws SQLException {
        if (query != null) {
            return query.bufferInput(source);
        }

        // With a bare statement the caller owns all cleanup, even if the read fails.
        try {
            if (statement.isClosed()) {
                throw new SQLException("Cannot buffer repeated parameters for a closed statement");
            }
        } catch (final SQLException e) {
            // Older drivers can bind streams without reporting statement state.
            if (!JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
        } catch (final UnsupportedOperationException | AbstractMethodError ignored) {
            // The driver predates Statement.isClosed().
        }

        return JdbcUtil.bufferForRepeatedBinding(source, Long.MAX_VALUE);
    }
}
