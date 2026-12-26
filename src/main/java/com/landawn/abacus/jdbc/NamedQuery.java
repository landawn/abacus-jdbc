/*
 * Copyright (c) 2020, Haiyang Li.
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

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.N;

/**
 * A JDBC wrapper class that provides named parameter support for SQL queries, similar to Spring's
 * {@code NamedParameterJdbcTemplate}. This class wraps a {@link PreparedStatement} and lets you bind
 * values using named parameters (e.g. {@code :name}, {@code :age}, or the MyBatis-style {@code #{name}})
 * instead of positional placeholders ({@code ?}). The same named parameter may appear multiple times in the SQL;
 * every occurrence is bound to the same value.
 *
 * <p>For stream and {@code Reader} values (the {@code setXxxStream},
 * {@code setBlob(String, InputStream...)}, {@code setClob(String, Reader...)} and
 * {@code setNClob(String, Reader...)} setters), repeated occurrences are buffered in memory once and
 * bound using independent streams or readers. A single occurrence is passed directly to the driver.
 * An explicit length limits the buffered bytes or characters, and the caller retains ownership of
 * the original stream or reader. Use distinct parameter names with separate streams for large values
 * that must remain streamed without buffering.
 *
 * <p>The same replay behavior applies to JDBC-typed object setters and built-in stream types used by
 * {@code setObject(String, Object)}, {@code setObject(String, Object, Type)} and map/bean parameter
 * binding on this {@code NamedQuery}, including its batch methods. When multiple names in one map,
 * bean, record or EntityId refer to the same stream or reader instance, that source is buffered once
 * for the row even when each name appears only once. Buffering starts after all parameter lookups
 * for that row succeed. This also applies to direct named-SQL execution through {@link JdbcUtil}.
 * Separate setter calls and separate batch rows need separate sources.
 * Custom {@code Type} implementations retain their own binding behavior and receive the original value.
 * Before buffering a repeated, non-null stream or reader, an already closed query, or one prepared in a
 * {@code JdbcUtil} transaction and used on another thread or after that transaction has completed, is rejected with
 * {@link IllegalStateException} without consuming caller data ({@link AbstractQuery} describes whether such a rejected
 * query is then closed). If buffering a repeated stream or reader fails, this query is closed before
 * {@link SQLException} is thrown.
 *
 * <p>When binding all named parameters from a map, bean, record or EntityId, a built-in holder
 * handler unwraps the holder once per name and row. All occurrences use that value, even if
 * a later lookup changes the holder. Other handlers use their own binding rules.
 *
 * <p>If a name passed to a by-name {@code setXxx(String, ...)} setter (or to
 * {@link #setObject(String, Object)} and its overloads) does not match any named parameter declared
 * in the SQL, the backing {@code PreparedStatement} is closed and an {@link IllegalArgumentException}
 * is thrown. This differs from {@link #setParameters(Map)}, which silently ignores map entries whose
 * keys are not named parameters.
 *
 * <p>When a bean or record supplies the values ({@link #setParameters(Object)},
 * {@link #setParameters(Object, Collection)} and bean rows of {@link #addBatchParameters(Iterator)}), a
 * parameter name may be a nested property path such as {@code :address.street}, read as
 * {@code bean.getAddress().getStreet()}. A name that is itself a property of the bean takes precedence. If an
 * intermediate value on the path is {@code null}, the parameter is bound to SQL {@code NULL} through the type of
 * the last property on the path. A segment that is not a property of its bean, or that follows a collection-valued
 * property, makes the name unresolvable. {@link #setParameters(Object)} and the bean rows of
 * {@link #addBatchParameters(Iterator)} read each distinct name's value once per bean, so a getter that is not
 * idempotent still binds the same value to every occurrence of the name. Explicit selections in
 * {@link #setParameters(Object, Collection)} can read a property more than once.
 *
 * <p>With exactly one placeholder, a bean with a registered single-value {@code Type} still supplies a matching
 * property or resolvable nested path. A direct or mapped property takes precedence over a nested path; when neither
 * resolves, the whole object is bound through its registered type. To bind the whole object regardless of the
 * placeholder's name, use {@link #setObject(int, Object)} or {@link #setObject(String, Object)} explicitly.</p>
 *
 * <p>The backing {@code PreparedStatement} is closed by default
 * after materializing execution methods (such as {@code query}, {@code queryForInt}, {@code queryForLong},
 * {@code findFirst}, {@code findOnlyOne}, {@code list}, {@code execute}, and similar),
 * unless the {@code closeAfterExecution} flag is set to {@code false} by calling {@link #closeAfterExecution(boolean)}.
 * Lazy streams retain the statement until the stream is closed. Executions within an asynchronous
 * action follow the same automatic closing rules. When automatic closing is enabled, the task
 * also closes a still-open query when it finishes.</p>
 *
 * <p>In general, do not cache or reuse the instance of this class,
 * unless the {@code closeAfterExecution} flag is set to {@code false} by calling {@link #closeAfterExecution(boolean)}.
 *
 * <p>Result sets consumed by materializing query methods are always closed after extraction, even if
 * the {@code closeAfterExecution} flag is set to {@code false}.
 *
 * <p>Remember: when using positional methods inherited from {@link AbstractQuery}, parameter/column
 * indexes in {@link PreparedStatement}/{@link java.sql.ResultSet} start from 1, not 0.
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * String sql = "SELECT * FROM users WHERE name = :name AND age > :age";
 * try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, sql)) {
 *     List<User> users = query.setString("name", "John")
 *                             .setInt("age", 25)
 *                             .query(Jdbc.ResultExtractor.toList(User.class));
 * }
 * }</pre>
 *
 * @see com.landawn.abacus.annotation.ReadOnly
 * @see com.landawn.abacus.annotation.ReadOnlyId
 * @see com.landawn.abacus.annotation.NonUpdatable
 * @see com.landawn.abacus.annotation.Transient
 * @see com.landawn.abacus.annotation.Table
 * @see com.landawn.abacus.annotation.Column
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html">Connection</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html">Statement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/PreparedStatement.html">PreparedStatement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/ResultSet.html">ResultSet</a>
 */
@SuppressWarnings("resource")
public final class NamedQuery extends AbstractQuery<PreparedStatement, NamedQuery> {

    /**
     * Minimum number of parameter placeholders at or above which named-parameter lookup switches from a linear
     * scan of {@link #parameterNames} to a lazily built {@link #paramNameIndexMap}.
     */
    static final int MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP = 5;

    /**
     * The built-in type that binds an {@link InputStream} of any class with {@code setBinaryStream}; see
     * {@link #resolveBeanPropDbType(PropInfo, Object)}.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static final Type<Object> INPUT_STREAM_TYPE = (Type) Type.of(InputStream.class);

    /**
     * The built-in type that binds a {@link Reader} of any class with {@code setCharacterStream}; see
     * {@link #resolveBeanPropDbType(PropInfo, Object)}.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static final Type<Object> READER_TYPE = (Type) Type.of(Reader.class);

    /**
     * The parsed form of the named SQL: the positional SQL actually prepared on the statement,
     * the original named SQL, and the parameter metadata derived from it.
     */
    private final ParsedSql namedSql;

    /**
     * The parameter names in placeholder order, one entry per placeholder; a name used several times
     * in the SQL appears once per occurrence. Never {@code null}.
     */
    private final List<String> parameterNames;

    /**
     * The total number of parameter placeholders in the SQL, equal to {@code parameterNames.size()}.
     */
    private final int parameterCount;

    /** First 1-based JDBC position of each name in a large statement, built on demand. */
    private Map<String, Integer> paramNameIndexMap;

    /** Next 1-based position of the same name, or zero at the last occurrence. Only needed for repeated names. */
    private int[] nextParameterIndexes;

    /**
     * Lazily computed by {@link #firstIndexesOfRepeatedNames()}: for each placeholder, the index of the first placeholder
     * with the same name, or {@code null} if no name repeats.
     */
    private int[] firstIndexesOfRepeatedNames;

    /**
     * Whether {@link #firstIndexesOfRepeatedNames} has been computed.
     */
    private boolean firstIndexesOfRepeatedNamesResolved;

    /**
     * Scratch arrays of {@link #setParameters(Map)} and {@code setParameters(EntityId)} when a parameter name repeats (each
     * distinct name's value, presence flag, and resolved {@link Type}), lazily allocated and reused by later calls (such as
     * every row of {@code addBatchParameters} with {@code Map} rows), or {@code null} while not allocated or borrowed by a
     * running call. {@link #setParameters(Object)} with a bean borrows only the value array.
     */
    private Object[] repeatedNameValues;

    /**
     * See {@link #repeatedNameValues}.
     */
    private boolean[] repeatedNamePresent;

    /**
     * See {@link #repeatedNameValues}.
     */
    private Type<Object>[] repeatedNameTypes;

    /**
     * The bean parameter plan resolved for the last bean class bound by this query (see
     * {@link #resolveOrGetCachedBeanParameters(Class, List)}), reused for the same class and property names (a batch of beans, or a
     * reusable query), or {@code null}. It references that class, and so its class loader, only while this query is open:
     * {@link #closeStatement()} drops it, and a bean bound after the close is not cached, so a closed query a caller keeps
     * does not pin a bean class loaded by a child class loader. An open query pins it no longer than the statement and connection it holds.
     */
    // WHY volatile: resolveOrGetCachedBeanParameters reads this field without synchronization on the fast path
    // while closeStatement() clears it without synchronization, and a cache miss writes it under synchronized (this).
    private volatile BeanParameterPlan cachedBeanParameterPlan;

    /**
     * Creates a named query from an already-prepared positional statement and its parsed SQL.
     *
     * @param stmt the prepared statement to own; must not be {@code null}
     * @param namedSql the parsed named SQL; must not be {@code null} and must expose one name per placeholder
     * @throws IllegalArgumentException if {@code stmt} is {@code null} (rejected by the superclass constructor,
     *         before this query takes ownership of it), if {@code namedSql} is {@code null}, or if
     *         {@code namedSql} does not report one non-null parameter name per placeholder; in the latter two
     *         cases {@code stmt} is closed before the exception is thrown
     */
    NamedQuery(final PreparedStatement stmt, final ParsedSql namedSql) throws IllegalArgumentException {
        super(stmt);
        checkArgNotNull(namedSql, cs.namedSql);
        this.namedSql = namedSql;
        parameterNames = namedSql.namedParameters();
        parameterCount = namedSql.parameterCount();

        if (parameterNames == null || parameterNames.size() != parameterCount || hasNullElement(parameterNames)) {
            // Defense-in-depth: all production callers pre-validate the parsed SQL before preparing the
            // statement, but if this ever fires, close this query so stmt does not leak.
            final IllegalArgumentException iae = new IllegalArgumentException("Invalid named SQL: " + namedSql.originalSql());
            closeSuppressingFailure(iae);
            throw iae;
        }
    }

    /**
     * Returns the name of each placeholder of this query's SQL, in placeholder order (a repeated name occurs once per
     * placeholder).
     *
     * @return the placeholder names; not {@code null}, without {@code null} elements, and of {@code parameterCount} elements
     */
    List<String> parameterNames() {
        return parameterNames;
    }

    private static boolean hasNullElement(final List<String> list) {
        for (int i = 0, size = list.size(); i < size; i++) {
            if (list.get(i) == null) {
                return true;
            }
        }

        return false;
    }

    private void initParamNameIndexMap() {
        final Map<String, Integer> firstIndexes = N.newHashMap(parameterCount);
        int[] nextIndexes = null;

        // Visit placeholders backwards so each replaced position is the next occurrence in SQL order.
        // All names share one primitive array, avoiding a list and backing array per distinct name.
        for (int i = parameterCount - 1; i >= 0; i--) {
            final Integer nextIndex = firstIndexes.put(parameterNames.get(i), i + 1);

            if (nextIndex != null) {
                if (nextIndexes == null) {
                    nextIndexes = new int[parameterCount];
                }

                nextIndexes[i] = nextIndex;
            }
        }

        nextParameterIndexes = nextIndexes;
        paramNameIndexMap = firstIndexes;
    }

    /**
     * Creates the exception reporting that a named parameter does not exist in this query's SQL;
     * the message lists the available parameter names and the original SQL.
     *
     * @param parameterName the unknown parameter name
     * @return a new {@link IllegalArgumentException} to be thrown by the caller
     */
    private IllegalArgumentException namedParameterNotFound(final String parameterName) {
        // List each name once (in first-occurrence order) even when the SQL repeats it.
        return new IllegalArgumentException("Named parameter not found: " + parameterName + ". Available named parameters: "
                + new LinkedHashSet<>(parameterNames) + ". SQL: " + namedSql.originalSql());
    }

    /**
     * Creates the "named parameter not found" exception and closes this query and its statement
     * using the failure precedence of {@link #closeSuppressingFailure(Throwable)}.
     *
     * @param parameterName the unknown parameter name
     * @return the {@link IllegalArgumentException} to throw after this query has been closed
     */
    private IllegalArgumentException closeAfterNamedParameterNotFound(final String parameterName) {
        final IllegalArgumentException failure = namedParameterNotFound(parameterName);
        closeSuppressingFailure(failure);
        return failure;
    }

    /**
     * Returns the first JDBC position of a name, validating it before any value conversion or stream reads.
     *
     * @param parameterName the exact name to locate
     * @return the first 1-based position
     * @throws IllegalArgumentException if the name is absent, after closing the query
     */
    private int firstParameterIndex(final String parameterName) {
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            final int index = nextParameterIndex(parameterName, 0);

            if (index != 0) {
                return index;
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final Integer index = paramNameIndexMap.get(parameterName);

            if (index != null) {
                return index;
            }
        }

        throw closeAfterNamedParameterNotFound(parameterName);
    }

    private int nextParameterIndex(final String parameterName, final int previousIndex) {
        if (parameterCount >= MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            return nextParameterIndexes == null ? 0 : nextParameterIndexes[previousIndex - 1];
        }

        // The previous 1-based position is the zero-based offset at which to resume the scan.
        for (int i = previousIndex; i < parameterCount; i++) {
            if (parameterNames.get(i).equals(parameterName)) {
                return i + 1;
            }
        }

        return 0;
    }

    private <T> Supplier<T> repeatableStream(final String parameterName, final int firstIndex, final T value, final long length, final String lengthArgName)
            throws SQLException {
        if (length < 0) {
            checkArgument(false, "'" + lengthArgName + "' can't be negative: " + length);
        }
        // Fast path: null or single-occurrence placeholder needs no buffering and allocates no Supplier lambda.
        if (value == null || nextParameterIndex(parameterName, firstIndex) == 0) {
            return null;
        }
        return bufferInput(value, length);
    }

    private Supplier<?> repeatableParameter(final String parameterName, final int firstIndex, final Object value, final long length, final String lengthArgName)
            throws SQLException {
        if (value instanceof InputStream || value instanceof Reader) {
            return repeatableStream(parameterName, firstIndex, value, length, lengthArgName);
        }

        return null;
    }

    /**
     * The resolved bean properties that supply this query's placeholders for one bean class.
     *
     * @param beanClass the bean class the plan was resolved for
     * @param names the stable list of property names in placeholder order
     * @param firstIndexes the first occurrence of each property name, or {@code null} for distinct names
     * @param propInfos per placeholder, the property whose value and type are bound
     * @param propPaths per placeholder, the nested property path to read, or {@code null} if no name resolves to one; the
     *        element of a repeated occurrence is always {@code null}
     */
    private record BeanParameterPlan(Class<?> beanClass, List<String> names, int[] firstIndexes, PropInfo[] propInfos, List<PropInfo>[] propPaths) {

        /**
         * Returns whether a later batch row that is not a {@link #beanClass()} can still supply every property of this plan:
         * it is an instance of the class declaring each property (the first one of a nested path), and at least one property
         * is read.
         */
        boolean canRead(final Object row) {
            // The property of a record reads an Object[] as the record's own value array instead of failing.
            if (row instanceof Object[]) {
                return false;
            }

            boolean readsAny = false;

            for (int i = 0; i < propInfos.length; i++) {
                if (propInfos[i] == null || (firstIndexes != null && firstIndexes[i] != i)) {
                    continue;
                }

                final PropInfo root = propPaths == null || propPaths[i] == null ? propInfos[i] : propPaths[i].get(0);

                if (!root.declaringClass.isInstance(row)) {
                    return false;
                }

                readsAny = true;
            }

            return readsAny;
        }
    }

    // Resolve all @Bind arguments as one operation. Different names and repeated occurrences of a
    // single name can refer to the same stream. Buffer that input only once, across all its positions.
    void bindArguments(final Object[] args, final int[] indexes, final String[] names) throws SQLException {
        PendingBindings<Integer> pending = null;
        for (int i = 0; i < names.length; i++) {
            final String name = names[i];
            final int firstPosition = firstParameterIndex(name);
            final Object rawValue = args[indexes[i]];
            final Type<Object> rawType = JdbcUtil.runtimeParameterType(rawValue);
            final Object value;
            final Type<Object> type;
            // WHY: Hoist holder unwrapping outside the occurrence loop so repeated placeholders for the same
            // argument unwrap once and common scalars allocate zero UnwrappedParameter instances.
            if (Jdbc.needsHolderUnwrap(rawValue, rawType)) {
                final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(rawValue, rawType);
                value = unwrapped.value();
                type = unwrapped.type();
            } else {
                value = rawValue;
                type = rawType;
            }
            final boolean hasMoreNames = i + 1 < names.length;
            for (int position = firstPosition; position != 0;) {
                final int nextPosition = nextParameterIndex(name, position);
                pending = setUnwrappedParameter(position, value, type, hasMoreNames || nextPosition != 0, pending);
                position = nextPosition;
            }
        }
        if (pending != null) {
            pending.bind();
        }
    }

    private PendingBindings<Integer> bindNamedValue(final int index, final Object value, final PropInfo propInfo, final boolean repeated, final Object[] values,
            final Type<Object>[] types, final int firstIdx, final PendingBindings<Integer> pending) throws SQLException {
        if (repeated) {
            if (types != null) {
                return setUnwrappedParameter(index, value, types[firstIdx], index < parameterCount, pending);
            }
            if (value instanceof final Jdbc.UnwrappedParameter cached) {
                return setUnwrappedParameter(index, cached.value(), cached.type(), index < parameterCount, pending);
            }
        }

        final Type<Object> type = propInfo == null ? JdbcUtil.runtimeParameterType(value) : resolveBeanPropDbType(propInfo, value);
        // A later getter or driver callback can replace a Holder's contents. Keep the first
        // unwrapped value and type together so even a repeated reader gets replayed consistently.
        // Wrap a raw UnwrappedParameter too (when types == null), so it cannot be confused with a cached binding.
        if (Jdbc.needsHolderUnwrap(value, type) || (values != null && types == null && value instanceof Jdbc.UnwrappedParameter)) {
            final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
            if (types != null) {
                values[index - 1] = unwrapped.value();
                types[index - 1] = unwrapped.type();
            } else if (values != null) {
                values[index - 1] = unwrapped;
            }
            return setUnwrappedParameter(index, unwrapped.value(), unwrapped.type(), index < parameterCount, pending);
        }

        if (values != null && !repeated) {
            values[index - 1] = value;
            if (types != null) {
                types[index - 1] = type;
            }
        }
        return setUnwrappedParameter(index, value, type, index < parameterCount, pending);
    }

    private PendingBindings<Integer> setUnwrappedParameter(final int index, final Object value, final Type<Object> type, final boolean mayAliasLater,
            PendingBindings<Integer> pending) throws SQLException {
        final boolean stream = JdbcUtil.usesBuiltInStreamBinding(value, type);
        if (pending != null || (stream && mayAliasLater)) {
            if (pending == null) {
                pending = new PendingBindings<>(this::bindParameter, this::bufferInput);
            }
            pending.add(index, value, type, stream);
        } else {
            bindParameter(index, value, type);
        }

        return pending;
    }

    private void bindParameter(final int index, final Object value, final Type<Object> type) throws SQLException {
        observeBinding(value);
        Jdbc.setUnwrappedTypedParameter(stmt, index, type, value);
    }

    /**
     * Returns, for each placeholder, the index of the first placeholder with the same name, or {@code null} if no name
     * repeats; computed once per query.
     */
    private int[] firstIndexesOfRepeatedNames() {
        if (!firstIndexesOfRepeatedNamesResolved) {
            if (paramNameIndexMap == null) {
                firstIndexesOfRepeatedNames = JdbcUtil.firstIndexesOfRepeatedNames(parameterNames);
            } else if (nextParameterIndexes != null) {
                // A preceding by-name setter already indexed the SQL. Reuse those 1-based positions
                // instead of scanning pairs of names or building a second map for a wide statement.
                final int[] firstIndexes = new int[parameterCount];
                for (int i = 0; i < parameterCount; i++) {
                    firstIndexes[i] = paramNameIndexMap.get(parameterNames.get(i)) - 1;
                }
                firstIndexesOfRepeatedNames = firstIndexes;
            }
            firstIndexesOfRepeatedNamesResolved = true;
        }

        return firstIndexesOfRepeatedNames;
    }

    /**
     * Takes {@link #repeatedNameValues} (allocating it if needed) for one {@code setParameters(Map|EntityId)} call; returned
     * by {@link #returnRepeatedNameScratch(Object[], boolean[], Type[])} (or, by a bean {@code setParameters(Object)} call, put back
     * after {@code setBeanParameters} cleared it).
     */
    private Object[] borrowRepeatedNameValues() {
        final Object[] values = repeatedNameValues;
        // WHY take it out of the field: a reentrant call (a custom Map, EntityId or Type binding through this same query)
        // allocates its own arrays instead of overwriting the slots the outer call still reads.
        repeatedNameValues = null;
        return values == null ? new Object[parameterCount] : values;
    }

    /**
     * Takes {@link #repeatedNamePresent} (allocating it if needed), as {@link #borrowRepeatedNameValues()} does.
     */
    private boolean[] borrowRepeatedNamePresent() {
        final boolean[] present = repeatedNamePresent;
        repeatedNamePresent = null;
        return present == null ? new boolean[parameterCount] : present;
    }

    /**
     * Takes {@link #repeatedNameTypes} (allocating it if needed), as {@link #borrowRepeatedNameValues()} does.
     */
    @SuppressWarnings("unchecked")
    private Type<Object>[] borrowRepeatedNameTypes() {
        final Type<Object>[] types = repeatedNameTypes;
        repeatedNameTypes = null;
        return types == null ? new Type[parameterCount] : types;
    }

    /**
     * Clears {@code values} and {@code types} (so this query retains no bound value, custom {@link Type}, or class loader)
     * and keeps all three arrays for the next call. Stale {@code present} flags need no clearing: a call writes a name's flag
     * at its first occurrence before any later occurrence reads it.
     */
    private void returnRepeatedNameScratch(final Object[] values, final boolean[] present, final Type<Object>[] types) {
        Arrays.fill(values, null);
        Arrays.fill(types, null);
        repeatedNameValues = values;
        repeatedNamePresent = present;
        repeatedNameTypes = types;
    }

    /**
     * Reuses the plan for the same class and property list. A failed resolution leaves the cached plan unchanged.
     *
     * @param cls the bean class
     * @param names the query's names or the DAO's corresponding property names, stable across rows
     * @return the plan of {@code cls}
     * @throws IllegalArgumentException if a non-reserved name resolves to no property of {@code cls}
     */
    private BeanParameterPlan resolveOrGetCachedBeanParameters(final Class<?> cls, final List<String> names) throws IllegalArgumentException {
        final BeanParameterPlan cached = cachedBeanParameterPlan;

        // WHY one cached record: rebuilding a record from separate fields on every hit allocated it once per bound bean.
        if (cached != null && cached.beanClass() == cls && cached.names() == names) {
            return cached;
        }

        final BeanParameterPlan plan = resolveBeanParameters(cls, names);

        // WHY: binding does not check for a closed query (only execution methods do), and closeStatement() already dropped
        // the cache of a closed one; caching here would pin the bean class (and its class loader) again.
        // WHY synchronized (only on a cache miss): close() sets isClosed under this lock before closeStatement() drops the
        // cache, so a store racing a concurrent close() (e.g. Future.cancel of an async query) either sees isClosed or is
        // dropped by that closeStatement(); with the check outside the lock, the plan could be stored after the drop.
        synchronized (this) {
            if (!isClosed) {
                cachedBeanParameterPlan = plan;
            }
        }

        return plan;
    }

    /**
     * {@inheritDoc}
     *
     * <p>It also drops the bean parameter plan cached for the last bean class bound, so a closed query does not keep that
     * class (and its class loader) reachable.</p>
     */
    @Override
    protected void closeStatement() {
        cachedBeanParameterPlan = null;
        super.closeStatement();
    }

    /**
     * Returns the {@link Type} that binds {@code value} of a bean property: the property's own type, except that an
     * {@link InputStream} or {@link Reader} held by a property whose type is the built-in {@link ObjectType} is bound by the
     * built-in stream type ({@code setBinaryStream}) or reader type ({@code setCharacterStream}). Such a property is declared
     * as {@code Object}, as another supertype of the stream without a type handler of its own ({@code Closeable},
     * {@code AutoCloseable}, {@code Readable}, {@code Serializable}), or as a type variable (a generic record/bean). A
     * property with a custom {@code @Type} handler keeps that handler.
     *
     * @param propInfo the bean property supplying the value
     * @param value the property value
     * @return the type to bind {@code value} with
     */
    static Type<Object> resolveBeanPropDbType(final PropInfo propInfo, final Object value) {
        // The built-in ObjectType passes every value to setObject, which bypasses stream binding and the replay of a stream
        // bound to a repeated name (and which some drivers reject for a stream). Only streams leave it: other values (a Map,
        // List, ...) keep ObjectType and setObject, so a driver mapping (pgjdbc: Map -> hstore) is not replaced by the
        // runtime type's string form.
        // WHY the ObjectType class, not the instance registered for Object.class: a property declared as Closeable,
        // AutoCloseable, Readable, Serializable or a type variable has an ObjectType of its own (created for that class or
        // name), so its stream still went to setObject. ObjectType is final: a custom @Type handler is never one.
        // WHY the two constants, not Type.of(value.getClass()): every stream class binds alike, while the lookup registered
        // one Type per runtime stream class in the static type registry, which kept an application's stream class (and its
        // class loader) reachable and cost a registry lookup per bound value.
        if ((value instanceof InputStream || value instanceof Reader) && propInfo.dbType.getClass() == ObjectType.class) {
            return value instanceof InputStream ? INPUT_STREAM_TYPE : READER_TYPE;
        }

        return propInfo.dbType;
    }

    /**
     * Resolves the bean property that supplies each placeholder of this query.
     *
     * @param cls the bean class
     * @param names the property names in placeholder order
     * @return the property, nested path and repeated-name information for each placeholder
     * @throws IllegalArgumentException if a name other than a reserved system date/time name resolves to neither a property
     *         nor a nested property path of the bean
     */
    private BeanParameterPlan resolveBeanParameters(final Class<?> cls, final List<String> names) throws IllegalArgumentException {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final int[] firstIndexes = names == parameterNames ? firstIndexesOfRepeatedNames() : JdbcUtil.firstIndexesOfRepeatedNames(names);
        final PropInfo[] propInfos = new PropInfo[parameterCount];
        List<PropInfo>[] propPaths = null;

        for (int i = 0; i < parameterCount; i++) {
            if (firstIndexes != null && firstIndexes[i] != i) {
                // Only propInfos[i] is needed at repeated occurrences: setBeanParameters reuses values[firstIndexes[i]]
                // and never reads propPaths[i] for non-first occurrences.
                propInfos[i] = propInfos[firstIndexes[i]];
                continue;
            }

            final String parameterName = names.get(i);
            PropInfo propInfo = entityInfo.getPropInfo(parameterName);

            if (propInfo == null) {
                final List<PropInfo> propPath = JdbcUtil.getNestedParameterPropPath(entityInfo, parameterName);

                if (propPath != null) {
                    if (propPaths == null) {
                        propPaths = JdbcUtil.newNestedParameterPaths(parameterCount);
                    }

                    propPaths[i] = propPath;
                    propInfo = propPath.get(propPath.size() - 1);
                } else if (!JdbcUtil.SYS_DATE_TIME_NAME_SET.contains(parameterName)) {
                    throw new IllegalArgumentException("No property found with name: " + parameterName + " in class: " + ClassUtil.getCanonicalClassName(cls));
                }
            }

            propInfos[i] = propInfo;
        }

        return new BeanParameterPlan(cls, names, firstIndexes, propInfos, propPaths);
    }

    // The DAO may map generated placeholder names back to their original properties. Its setter
    // supplies one stable list for the whole batch and handles query cleanup on binding failure.
    void setBeanParameters(final Object bean, final List<String> names) throws SQLException {
        final BeanParameterPlan plan = resolveOrGetCachedBeanParameters(bean.getClass(), names);
        final Object[] values = plan.firstIndexes() == null ? null : borrowRepeatedNameValues();

        try {
            setBeanParameters(bean, plan, values);
        } finally {
            if (values != null) {
                // Cleared by setBeanParameters. Every property is present, so no presence flags are borrowed.
                repeatedNameValues = values;
            }
        }
    }

    /**
     * Binds one bean's values to the placeholders resolved by {@link #resolveBeanParameters(Class, List)}.
     *
     * @param bean the bean supplying the values
     * @param plan the resolved properties
     * @param values scratch space of {@code parameterCount} elements (cleared before returning), or {@code null} if no name of
     *        the plan repeats
     * @throws SQLException if buffering a repeated stream or reader, or binding a value, fails
     */
    private void setBeanParameters(final Object bean, final BeanParameterPlan plan, final Object[] values) throws SQLException {
        final PropInfo[] propInfos = plan.propInfos();
        final List<PropInfo>[] propPaths = plan.propPaths();
        final int[] firstIndexes = plan.firstIndexes();
        // A buffered replay of a repeated stream belongs to this bean only; a later batch row may supply a new stream.
        PendingBindings<Integer> pending = null;

        try {
            for (int i = 0; i < parameterCount; i++) {
                final PropInfo propInfo = propInfos[i];

                if (propInfo == null) {
                    continue;
                }

                // A getter can return a fresh stream on each call. Read each distinct name once.
                final boolean repeated = firstIndexes != null && firstIndexes[i] != i;
                final int firstIdx = repeated ? firstIndexes[i] : i;
                final Object value = repeated ? values[firstIdx] : JdbcUtil.getBeanParameterValue(bean, propInfo, propPaths == null ? null : propPaths[i]);
                pending = bindNamedValue(i + 1, value, propInfo, repeated, values, null, firstIdx, pending);
            }
            if (pending != null) {
                pending.bind();
            }
        } finally {
            if (values != null) {
                Arrays.fill(values, null);
            }
        }
    }

    /**
     * Sets the specified named parameter to SQL {@code NULL}.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to NULL.
     * If the parameter appears multiple times in the query, all occurrences will be set to NULL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNull("userId", Types.INTEGER);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set to NULL (without the ':' prefix)
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding SQL {@code NULL} at a position mapped to {@code parameterName} fails, for example because the statement is
     *         closed or the driver does not support {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setNull(final String parameterName, final int sqlType) throws IllegalArgumentException, SQLException {
        return bindNull(parameterName, firstParameterIndex(parameterName), sqlType);
    }

    private NamedQuery bindNull(final String parameterName, final int firstIndex, final int sqlType) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNull(index, sqlType);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to SQL {@code NULL} with a specified SQL type and type name.
     *
     * <p>This method is particularly useful for database-specific SQL types. It sets all occurrences
     * of the named parameter in the SQL query to NULL with the specified type information.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNull("location", Types.STRUCT, "POINT");
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set to NULL (without the ':' prefix)
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @param typeName the SQL type name (for SQL user-defined or REF types)
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding SQL {@code NULL} at a position mapped to {@code parameterName} fails, for example because the statement is
     *         closed or the driver does not support {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setNull(final String parameterName, final int sqlType, final String typeName) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setNull(index, sqlType, typeName);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a boolean value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified boolean value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBoolean("isActive", true);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the boolean value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBoolean(final String parameterName, final boolean value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setBoolean(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Boolean value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Boolean isVerified = getUserVerificationStatus();   // might return null
     * query.setBoolean("isVerified", isVerified);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Boolean value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBoolean(final String parameterName, final Boolean value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.BOOLEAN);
        } else {
            setBoolean(parameterName, value.booleanValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a byte value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified byte value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setByte("status", (byte) 1);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the byte value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setByte(final String parameterName, final byte value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setByte(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Byte value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Byte priorityLevel = getPriorityLevel();   // might return null
     * query.setByte("priority", priorityLevel);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Byte value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setByte(final String parameterName, final Byte value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.TINYINT);
        } else {
            setByte(parameterName, value.byteValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a short value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified short value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setShort("quantity", (short) 100);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the short value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setShort(final String parameterName, final short value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setShort(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Short value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Short categoryId = getCategoryId();   // might return null
     * query.setShort("categoryId", categoryId);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Short value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setShort(final String parameterName, final Short value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.SMALLINT);
        } else {
            setShort(parameterName, value.shortValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to an int value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified int value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt("userId", 12345);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the int value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setInt(final String parameterName, final int value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setInt(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to an Integer value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Integer age = getAge();   // might return null
     * query.setInt("age", age);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Integer value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setInt(final String parameterName, final Integer value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.INTEGER);
        } else {
            setInt(parameterName, value.intValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a char value by converting it to an int.
     *
     * <p>This method converts the {@code char} to its numeric UTF-16 code-unit value and stores it as an integer.
     * A supplementary Unicode code point consists of two surrogate {@code char} values and therefore cannot be
     * represented by one call to this method.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt("grade", 'A');   // stores 65 (the UTF-16 code-unit value of 'A')
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the char value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     * @see #setString(String, char)
     * @deprecated Generally {@code char} should be saved as {@code String} in DB. Use {@link #setString(String, char)} instead.
     */
    @Deprecated
    @Beta
    public NamedQuery setInt(final String parameterName, final char value) throws IllegalArgumentException, SQLException {
        return setInt(parameterName, (int) value);
    }

    /**
     * Sets the specified named parameter to a Character value by converting it to an int.
     *
     * <p>This method handles {@code null} values by setting the parameter to SQL {@code NULL} if the provided value is {@code null}.
     * Otherwise, it converts the char to its numeric value and stores it as an integer.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Character grade = getGrade();   // might return null
     * query.setInt("grade", grade);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Character value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     * @see #setString(String, Character)
     * @deprecated Generally {@code char} should be saved as {@code String} in DB. Use {@link #setString(String, Character)} instead.
     */
    @Deprecated
    @Beta
    public NamedQuery setInt(final String parameterName, final Character value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.INTEGER);
        } else {
            setInt(parameterName, (int) value.charValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a long value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified long value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setLong("timestamp", System.currentTimeMillis());
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the long value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setLong(final String parameterName, final long value) throws IllegalArgumentException, SQLException {
        return bindLong(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindLong(final String parameterName, final int firstIndex, final long value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setLong(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Long value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Long accountId = getAccountId();   // might return null
     * query.setLong("accountId", accountId);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Long value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setLong(final String parameterName, final Long value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.BIGINT);
        } else {
            setLong(parameterName, value.longValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a {@code long} converted from the given {@link BigInteger}.
     *
     * <p>This method converts the {@code BigInteger} to a {@code long} using
     * {@link BigInteger#longValueExact()}. If the value lies outside the range of {@code long}
     * (less than {@link Long#MIN_VALUE} or greater than {@link Long#MAX_VALUE}), an
     * {@link ArithmeticException} is thrown. Consider using
     * {@link #setBigDecimal(String, BigInteger)} or {@link #setBigIntegerAsString(String, BigInteger)}
     * for values that may exceed the {@code long} range.
     *
     * <p>If {@code value} is {@code null}, the parameter is set to SQL {@code NULL} with type
     * {@link Types#BIGINT}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger accountBalance = new BigInteger("1000000");
     * query.setLong("balance", accountBalance);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws ArithmeticException if the BigInteger {@code value} will not fit in a {@code long}; when this is thrown the underlying statement
     *         is also closed
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setLong(final String parameterName, final BigInteger value) throws IllegalArgumentException, ArithmeticException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        if (value == null) {
            return bindNull(parameterName, firstIndex, Types.BIGINT);
        }

        return bindLong(parameterName, firstIndex, checkedLong(value));
    }

    /**
     * Sets the specified named parameter to a float value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified float value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setFloat("price", 19.99f);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the float value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setFloat(final String parameterName, final float value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setFloat(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Float value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Float discount = getDiscount();   // might return null
     * query.setFloat("discount", discount);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Float value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setFloat(final String parameterName, final Float value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            // Per JDBC spec Appendix B.4, Java float maps to SQL REAL; SQL FLOAT has a
            // different JDBC type mapping and should not be used here.
            setNull(parameterName, Types.REAL);
        } else {
            setFloat(parameterName, value.floatValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a double value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified double value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDouble("latitude", 37.7749);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the double value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDouble(final String parameterName, final double value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setDouble(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a Double value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Double balance = getAccountBalance();   // might return null
     * query.setDouble("balance", balance);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Double value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDouble(final String parameterName, final Double value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            setNull(parameterName, Types.DOUBLE);
        } else {
            setDouble(parameterName, value.doubleValue());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a BigDecimal value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified BigDecimal value.
     * BigDecimal is the preferred type for precise decimal values in databases.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBigDecimal("amount", new BigDecimal("123.45"));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the BigDecimal value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBigDecimal(final String parameterName, final BigDecimal value) throws IllegalArgumentException, SQLException {
        return bindBigDecimal(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindBigDecimal(final String parameterName, final int firstIndex, final BigDecimal value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setBigDecimal(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to the value of the given {@link BigInteger}, stored as a {@link BigDecimal}.
     *
     * <p>This method wraps the BigInteger into a BigDecimal (with scale 0) and binds it with
     * {@link PreparedStatement#setBigDecimal(int, BigDecimal)}.
     * If {@code value} is {@code null}, the parameter is set to SQL {@code NULL} with type {@link Types#DECIMAL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigInt = new BigInteger("123456789012345678901234567890");
     * query.setBigDecimal("largeValue", bigInt);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBigDecimal(final String parameterName, final BigInteger value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        if (value == null) {
            return bindNull(parameterName, firstIndex, Types.DECIMAL);
        } else {
            return bindBigDecimal(parameterName, firstIndex, new BigDecimal(value));
        }
    }

    /**
     * Sets the specified named parameter to a BigInteger value, stored as its base-10 String representation.
     *
     * <p>This method delegates to {@link #setString(String, BigInteger)}, storing very large integer
     * values as strings in the database. This is useful when the numeric value exceeds the range of
     * standard numeric types. If {@code value} is {@code null}, the parameter is set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger veryLargeNumber = new BigInteger("99999999999999999999999999999999");
     * query.setBigIntegerAsString("bigNumber", veryLargeNumber);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     * @see #setString(String, BigInteger)
     * @see #setBigDecimal(String, BigInteger)
     * @see #setLong(String, BigInteger)
     */
    @Beta
    public NamedQuery setBigIntegerAsString(final String parameterName, final BigInteger value) throws IllegalArgumentException, SQLException {
        return setString(parameterName, value);
    }

    /**
     * Sets the specified named parameter to a String value.
     *
     * <p>This method sets all occurrences of the named parameter in the SQL query to the specified String value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString("username", "john_doe");
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setString(final String parameterName, final String value) throws IllegalArgumentException, SQLException {
        return bindString(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindString(final String parameterName, final int firstIndex, final String value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setString(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a CharSequence value.
     *
     * <p>This method converts the CharSequence (StringBuilder, StringBuffer, etc.) to a String
     * and sets the parameter. If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder sb = new StringBuilder("Hello World");
     * query.setString("message", sb);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setString(final String parameterName, final CharSequence value) throws IllegalArgumentException, SQLException {
        return bindString(parameterName, firstParameterIndex(parameterName), value == null ? null : value.toString());
    }

    /**
     * Sets the specified named parameter to a single character value.
     *
     * <p>This method converts the char to a String and sets the parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString("grade", 'A');
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the char value to set
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setString(final String parameterName, final char value) throws IllegalArgumentException, SQLException {
        // No name check of its own: the conversion can't fail, and setString(String, String) rejects an unknown name (closing
        // this query) before it binds anything. N.stringOf serves the cached string of the char, as setString(int, char) does.
        return setString(parameterName, N.stringOf(value));
    }

    /**
     * Sets the specified named parameter to a Character value.
     *
     * <p>This method converts the Character to a String and sets the parameter.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Character initial = getMiddleInitial();   // might return null
     * query.setString("middleInitial", initial);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Character value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setString(final String parameterName, final Character value) throws IllegalArgumentException, SQLException {
        // As in setString(String, char): the delegate checks the name, and N.stringOf serves the cached string of the char.
        return setString(parameterName, value == null ? (String) null : N.stringOf(value.charValue())); //NOSONAR
    }

    /**
     * Sets the specified named parameter to a BigInteger value as a String.
     *
     * <p>This method converts the BigInteger to its decimal string representation.
     * This is useful for storing very large integers that exceed database numeric limits.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigInt = new BigInteger("123456789012345678901234567890");
     * query.setString("largeNumber", bigInt);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setString(final String parameterName, final BigInteger value) throws IllegalArgumentException, SQLException {
        if (value == null) {
            return setNull(parameterName, Types.VARCHAR);
        }

        // Check the name before conversion. A subclass can override toString(int) and fail before cleanup.
        return bindString(parameterName, firstParameterIndex(parameterName), value.toString(10));
    }

    /**
     * Sets the specified named parameter to a national character string value.
     *
     * <p>This method is used for databases that distinguish between regular strings and national character strings
     * (NCHAR, NVARCHAR). It sets all occurrences of the named parameter to the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNString("description", "Description with unicode: 你好");
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setNString(final String parameterName, final String value) throws IllegalArgumentException, SQLException {
        return bindNString(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindNString(final String parameterName, final int firstIndex, final String value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNString(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a national character string value from a CharSequence.
     *
     * <p>This method converts the CharSequence to a String and sets it as a national character string.
     * Useful for databases that support NCHAR/NVARCHAR types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder unicodeText = new StringBuilder("Unicode text: 世界");
     * query.setNString("unicodeField", unicodeText);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setNString(final String parameterName, final CharSequence value) throws IllegalArgumentException, SQLException {
        return bindNString(parameterName, firstParameterIndex(parameterName), value == null ? null : value.toString());
    }

    /**
     * Sets the specified named parameter to a java.sql.Date value.
     *
     * <p>This method sets a date value without time information. For date with time,
     * use {@link #setTimestamp(String, java.sql.Timestamp)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDate("birthDate", java.sql.Date.valueOf("1990-01-15"));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.sql.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDate(final String parameterName, final java.sql.Date value) throws IllegalArgumentException, SQLException {
        return bindDate(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindDate(final String parameterName, final int firstIndex, final java.sql.Date value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setDate(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Date} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setDate("birthDate", java.sql.Date.valueOf("1990-01-15"), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the {@code java.sql.Date} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query; this query is closed before the exception is thrown
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDate(final String parameterName, final java.sql.Date value, final Calendar cal) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setDate(index, value, cal);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a java.util.Date value.
     *
     * <p>This method converts {@code java.util.Date} to {@code java.sql.Date} (when the input is not already a {@code java.sql.Date}).
     * For preserving time information, use {@link #setTimestamp(String, java.util.Date)} instead, since SQL {@code DATE}
     * columns typically store only the date portion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date utilDate = new java.util.Date();
     * query.setDate("createdDate", utilDate);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.util.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDate(final String parameterName, final java.util.Date value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindDate(parameterName, firstIndex, value == null ? null : (value instanceof final java.sql.Date d ? d : new java.sql.Date(value.getTime())));
    }

    /**
     * Sets the specified named parameter to a LocalDate value.
     *
     * <p>This method converts the Java 8 LocalDate to java.sql.Date for database storage.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDate today = LocalDate.now();
     * query.setDate("eventDate", today);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the LocalDate value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code value} is outside the range of
     *         {@link java.sql.Date}; this query is closed before the exception is thrown
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDate(final String parameterName, final LocalDate value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindDate(parameterName, firstIndex, value == null ? null : checkedDate(value));
    }

    /**
     * Sets the specified named parameter to a java.sql.Time value.
     *
     * <p>This method sets a time value without date information.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setTime("startTime", java.sql.Time.valueOf("09:30:00"));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.sql.Time value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTime(final String parameterName, final java.sql.Time value) throws IllegalArgumentException, SQLException {
        return bindTime(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindTime(final String parameterName, final int firstIndex, final java.sql.Time value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setTime(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Time} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTime("startTime", java.sql.Time.valueOf("09:30:00"), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the {@code java.sql.Time} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query; this query is closed before the exception is thrown
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTime(final String parameterName, final java.sql.Time value, final Calendar cal) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setTime(index, value, cal);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a time value using a java.util.Date.
     *
     * <p>If {@code value} is already a {@code java.sql.Time}, it is passed to the driver as-is; otherwise
     * a new {@code java.sql.Time} is constructed from {@code value.getTime()}. Whether the date portion
     * is discarded depends on the JDBC driver and target column type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date date = new java.util.Date();   // Current date and time
     * query.setTime("startTime", date);             // Typically only the time portion is stored
     *
     * // Using Calendar
     * Calendar cal = Calendar.getInstance();
     * cal.set(Calendar.HOUR_OF_DAY, 14);
     * cal.set(Calendar.MINUTE, 30);
     * query.setTime("startTime", cal.getTime());
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.util.Date value containing the time to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTime(final String parameterName, final java.util.Date value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTime(parameterName, firstIndex, value == null ? null : (value instanceof final java.sql.Time t ? t : new java.sql.Time(value.getTime())));
    }

    /**
     * Sets the specified named parameter to a time value using a LocalTime.
     *
     * <p>This method converts a java.time.LocalTime to java.sql.Time for database operations.
     * LocalTime represents a time without a time-zone in the ISO-8601 calendar system,
     * such as 10:15:30. Fractional seconds are discarded by {@link java.sql.Time#valueOf(LocalTime)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalTime lunchTime = LocalTime.of(12, 30, 0);
     * query.setTime("lunchTime", lunchTime);
     *
     * // Using current time
     * query.setTime("currentTime", LocalTime.now());
     *
     * // Parsing from string
     * query.setTime("endTime", LocalTime.parse("17:30:00"));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the LocalTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTime(final String parameterName, final LocalTime value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTime(parameterName, firstIndex, value == null ? null : java.sql.Time.valueOf(value));
    }

    /**
     * Sets the specified named parameter to a java.sql.Timestamp value.
     *
     * <p>This method sets a timestamp value that includes both date and time information
     * with nanosecond precision. Timestamps are typically used for recording when events
     * occur in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Using current timestamp
     * query.setTimestamp("createdAt", new Timestamp(System.currentTimeMillis()));
     *
     * // Creating specific timestamp
     * query.setTimestamp("eventTime", Timestamp.valueOf("2023-12-25 10:30:00"));
     *
     * // Setting null
     * query.setTimestamp("updatedAt", (Timestamp) null);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.sql.Timestamp value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final java.sql.Timestamp value) throws IllegalArgumentException, SQLException {
        return bindTimestamp(parameterName, firstParameterIndex(parameterName), value);
    }

    private NamedQuery bindTimestamp(final String parameterName, final int firstIndex, final java.sql.Timestamp value) throws SQLException {
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setTimestamp(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Timestamp} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTimestamp("createdAt", new Timestamp(System.currentTimeMillis()), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the {@code java.sql.Timestamp} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query; this query is closed before the exception is thrown
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final java.sql.Timestamp value, final Calendar cal)
            throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setTimestamp(index, value, cal);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a timestamp value using a java.util.Date.
     *
     * <p>This method converts a java.util.Date to java.sql.Timestamp, preserving both
     * date and time information. If the provided Date is already a java.sql.Timestamp
     * instance, it is used directly without conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date now = new java.util.Date();
     * query.setTimestamp("lastLogin", now);
     *
     * // Using Calendar
     * Calendar cal = Calendar.getInstance();
     * cal.add(Calendar.DAY_OF_MONTH, -7);   // 7 days ago
     * query.setTimestamp("weekAgo", cal.getTime());
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.util.Date value to convert and set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or the value is outside the range of {@link Timestamp}.
     *         This closes the query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final java.util.Date value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTimestamp(parameterName, firstIndex, checkedTimestamp(value));
    }

    /**
     * Sets the specified named parameter to a timestamp value using a LocalDateTime.
     *
     * <p>This method converts a java.time.LocalDateTime to java.sql.Timestamp. LocalDateTime
     * represents a date-time without a time-zone in the ISO-8601 calendar system,
     * such as 2023-12-25T10:15:30.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDateTime dateTime = LocalDateTime.of(2023, 12, 25, 10, 30, 0);
     * query.setTimestamp("eventDate", dateTime);
     *
     * // Using current date-time
     * query.setTimestamp("createdAt", LocalDateTime.now());
     *
     * // Parsing from string
     * query.setTimestamp("deadline", LocalDateTime.parse("2023-12-31T23:59:59"));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the LocalDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or the value is outside the range of {@link Timestamp}.
     *         This closes the query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final LocalDateTime value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTimestamp(parameterName, firstIndex, value == null ? null : checkedTimestamp(value));
    }

    /**
     * Sets the specified named parameter to a timestamp value using a ZonedDateTime.
     *
     * <p>This method converts a java.time.ZonedDateTime to java.sql.Timestamp by extracting
     * the instant. The time zone information is used for the conversion but is not stored
     * in the resulting Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ZonedDateTime zonedDateTime = ZonedDateTime.now(ZoneId.of("America/New_York"));
     * query.setTimestamp("meetingTime", zonedDateTime);
     *
     * // Creating specific zoned date-time
     * ZonedDateTime utcTime = ZonedDateTime.parse("2023-12-25T10:30:00Z[UTC]");
     * query.setTimestamp("utcEvent", utcTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the ZonedDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or the instant is outside the range of {@link Timestamp}.
     *         Either error closes the query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final ZonedDateTime value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTimestamp(parameterName, firstIndex, value == null ? null : checkedTimestamp(value.toInstant()));
    }

    /**
     * Sets the specified named parameter to a timestamp value using an OffsetDateTime.
     *
     * <p>This method converts a java.time.OffsetDateTime to java.sql.Timestamp by extracting
     * the instant. The offset information is used for the conversion but is not stored
     * in the resulting Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OffsetDateTime offsetDateTime = OffsetDateTime.now();
     * query.setTimestamp("recordedAt", offsetDateTime);
     *
     * // With specific offset
     * OffsetDateTime utcPlus8 = OffsetDateTime.parse("2023-12-25T10:30:00+08:00");
     * query.setTimestamp("asiaTime", utcPlus8);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the OffsetDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or the instant is outside the range of {@link Timestamp}.
     *         Either error closes the query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final OffsetDateTime value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTimestamp(parameterName, firstIndex, value == null ? null : checkedTimestamp(value.toInstant()));
    }

    /**
     * Sets the specified named parameter to a timestamp value using an Instant.
     *
     * <p>This method converts a java.time.Instant to java.sql.Timestamp. An Instant
     * represents a point on the time-line in UTC.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Current instant
     * query.setTimestamp("timestamp", Instant.now());
     *
     * // Specific instant
     * Instant epochPlus1Hour = Instant.ofEpochSecond(3600);
     * query.setTimestamp("startTime", epochPlus1Hour);
     *
     * // From milliseconds
     * query.setTimestamp("eventTime", Instant.ofEpochMilli(System.currentTimeMillis()));
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Instant value to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or the instant is outside the range of {@link Timestamp}.
     *         Either error closes the query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final Instant value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        return bindTimestamp(parameterName, firstIndex, value == null ? null : checkedTimestamp(value));
    }

    /**
     * Sets the specified named parameter to a byte array value.
     *
     * <p>This method is typically used for storing binary data such as images, files,
     * or serialized objects in {@code BINARY}/{@code VARBINARY} columns (use {@link #setBlob(String, java.sql.Blob)}
     * for {@code BLOB} columns). The entire byte array is sent to the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Storing file content
     * byte[] fileContent = Files.readAllBytes(Paths.get("document.pdf"));
     * query.setBytes("fileData", fileContent);
     *
     * // Storing serialized object
     * ByteArrayOutputStream baos = new ByteArrayOutputStream();
     * try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
     *     oos.writeObject(myObject);
     * }
     * query.setBytes("serializedData", baos.toByteArray());
     *
     * // Setting null
     * query.setBytes("binaryData", null);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the byte array to set, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBytes(final String parameterName, final byte[] value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setBytes(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to an ASCII stream value.
     *
     * <p>This method is used to set very large ASCII values. The JDBC driver will read
     * the data from the stream as needed. The stream should contain only ASCII characters.
     * The driver may read the stream during binding or execution; keep it open until execution completes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // From file
     * try (InputStream fis = new FileInputStream("large_text.txt")) {
     *     query.setAsciiStream("textData", fis).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     * @see #setAsciiStream(String, InputStream, long)
     */
    public NamedQuery setAsciiStream(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setAsciiStream(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to an ASCII stream value with a specified length.
     *
     * <p>This method is used to set very large ASCII values when the length is known.
     * The JDBC driver will read exactly 'length' bytes from the stream. This can be
     * more efficient than the length-unspecified version.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("data.txt");
     * try (InputStream fis = new FileInputStream(file)) {
     *     query.setAsciiStream("fileContent", fis, file.length()).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     * @see #setAsciiStream(String, InputStream)
     */
    public NamedQuery setAsciiStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setAsciiStream(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a binary stream value.
     *
     * <p>This method is used to set very large binary values such as images, documents,
     * or other binary data. The JDBC driver will read the data from the stream as needed.
     * The driver may read the stream during binding or execution; keep it open until execution completes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Uploading image
     * try (InputStream imageStream = new FileInputStream("photo.jpg")) {
     *     query.setBinaryStream("photo", imageStream).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing binary data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     * @see #setBinaryStream(String, InputStream, long)
     */
    public NamedQuery setBinaryStream(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setBinaryStream(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a binary stream value with a specified length.
     *
     * <p>This method is used to set very large binary values when the length is known.
     * The JDBC driver will read exactly 'length' bytes from the stream. This can be
     * more efficient than the length-unspecified version and is required by some drivers.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Uploading file with known size
     * File file = new File("document.pdf");
     * try (InputStream fis = new FileInputStream(file)) {
     *     query.setBinaryStream("pdfData", fis, file.length()).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing binary data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     * @see #setBinaryStream(String, InputStream)
     */
    public NamedQuery setBinaryStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setBinaryStream(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a character stream value.
     *
     * <p>This method is used to set very large character values such as CLOB data.
     * The JDBC driver will read the data from the Reader as needed. The Reader should
     * contain Unicode character data.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // From file
     * try (Reader value = new FileReader("large_text.txt", StandardCharsets.UTF_8)) {
     *     query.setCharacterStream("content", value).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing character data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     * @see #setCharacterStream(String, Reader, long)
     */
    public NamedQuery setCharacterStream(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setCharacterStream(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a character stream value with a specified length.
     *
     * <p>This method is used to set very large character values when the length is known.
     * The JDBC driver will read exactly 'length' characters from the Reader. This can be
     * more efficient than the length-unspecified version.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Bind a known number of characters.
     * String content = readFileContent();
     * StringReader contentReader = new StringReader(content);
     * query.setCharacterStream("largeText", contentReader, content.length()).update();
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     * @see #setCharacterStream(String, Reader)
     */
    public NamedQuery setCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setCharacterStream(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a national character stream value.
     *
     * <p>This method is used to set very large NCHAR, NVARCHAR, or NCLOB values.
     * The data will be read from the stream as needed. This is used for databases
     * that distinguish between character and national character data types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // From file containing unicode data
     * try (Reader fileReader = new FileReader("unicode_text.txt", StandardCharsets.UTF_8)) {
     *     query.setNCharacterStream("content", fileReader).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     * @see #setNCharacterStream(String, Reader, long)
     */
    public NamedQuery setNCharacterStream(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNCharacterStream(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a national character stream value with a specified length.
     *
     * <p>This method is used to set very large NCHAR, NVARCHAR, or NCLOB values when
     * the length is known. The JDBC driver will read exactly 'length' characters from
     * the Reader.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Unicode content with known length
     * String unicodeContent = getUnicodeContent();
     * StringReader value = new StringReader(unicodeContent);
     * query.setNCharacterStream("description", value, unicodeContent.length()).update();
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     * @see #setNCharacterStream(String, Reader)
     */
    public NamedQuery setNCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNCharacterStream(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a java.sql.Blob value.
     *
     * <p>This method is used to set a BLOB (Binary Large Object) parameter. BLOBs are
     * typically used for storing large binary data such as images, audio, or video files
     * in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Creating a Blob from connection
     * Blob blob = connection.createBlob();
     * try {
     *     blob.setBytes(1, imageBytes);
     *
     *     // Keep an existing Blob valid through execution as well.
     *     Blob existingBlob = resultSet.getBlob("data");
     *     try {
     *         query.setBlob("image", blob)
     *              .setBlob("binaryData", existingBlob)
     *              .setNull("attachment", Types.BLOB)
     *              .update();
     *     } finally {
     *         if (existingBlob != null) {
     *             existingBlob.free();
     *         }
     *     }
     * } finally {
     *     blob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.sql.Blob object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setBlob(final String parameterName, final java.sql.Blob value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setBlob(index, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a BLOB value using an InputStream.
     *
     * <p>This method creates a BLOB from the provided InputStream. The JDBC driver
     * will read all available data from the stream. This is convenient when you have
     * binary data in a stream format.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // From file
     * try (InputStream fis = new FileInputStream("image.jpg")) {
     *     query.setBlob("photo", fis).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing the BLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     */
    public NamedQuery setBlob(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setBlob(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a BLOB value using an InputStream with a specified length.
     *
     * <p>This method creates a BLOB from the provided InputStream, reading exactly
     * 'length' bytes. This is more efficient when the size is known and ensures
     * exactly the specified amount of data is read.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // From file with known size
     * File imageFile = new File("large_image.jpg");
     * try (InputStream fis = new FileInputStream(imageFile)) {
     *     query.setBlob("image", fis, imageFile.length()).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied stream unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing the BLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes to read from the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream fails, in which case this query is closed
     */
    public NamedQuery setBlob(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setBlob(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a java.sql.Clob value.
     *
     * <p>This method is used to set a CLOB (Character Large Object) parameter. CLOBs are
     * typically used for storing large text data such as documents, XML, or JSON data
     * in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Creating a Clob from connection
     * Clob clob = connection.createClob();
     * try {
     *     clob.setString(1, largeTextContent);
     *
     *     // Keep an existing Clob valid through execution as well.
     *     Clob existingClob = resultSet.getClob("description");
     *     try {
     *         query.setClob("content", clob)
     *              .setClob("textData", existingClob)
     *              .setNull("notes", Types.CLOB)
     *              .update();
     *     } finally {
     *         if (existingClob != null) {
     *             existingClob.free();
     *         }
     *     }
     * } finally {
     *     clob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the java.sql.Clob object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setClob(final String parameterName, final java.sql.Clob value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setClob(index, value);
        }

        return this;
    }

    /**
     * Sets a CLOB (Character Large Object) parameter using a Reader for the specified parameter name.
     * The JDBC driver will read data from the Reader as needed until end-of-file is reached.
     *
     * <p>When the name appears once, this method passes the reader directly to the driver without
     * loading its data into memory. Repeated names require the buffering described below.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader reader = new FileReader("large_text.txt", StandardCharsets.UTF_8)) {
     *     query.setClob("content", reader).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the CLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     */
    public NamedQuery setClob(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setClob(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets a CLOB (Character Large Object) parameter using a Reader with a specified length for the parameter name.
     * The JDBC driver will read exactly 'length' characters from the Reader.
     *
     * <p>This method provides more control over the amount of data read from the Reader compared to
     * {@link #setClob(String, Reader)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setClob("description", new StringReader(longText), longText.length()).update();
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the CLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the reader at a position mapped to {@code parameterName} fails,
     *         or if buffering a repeated reader fails, in which case this query is closed
     */
    public NamedQuery setClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setClob(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets an NCLOB (National Character Large Object) parameter for the specified parameter name.
     * NCLOBs are used to store large amounts of national character set data.
     *
     * <p>If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NClob nclob = connection.createNClob();
     * try {
     *     nclob.setString(1, unicodeText);
     *     query.setNClob("unicode_content", nclob).update();
     * } finally {
     *     nclob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the NClob object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setNClob(final String parameterName, final java.sql.NClob value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setNClob(index, value);
        }

        return this;
    }

    /**
     * Sets an NCLOB (National Character Large Object) parameter using a Reader for the specified parameter name.
     * The JDBC driver will read data from the Reader as needed until end-of-file is reached.
     *
     * <p>When the name appears once, this method passes the reader directly to the driver without
     * loading its data into memory. Repeated names require the buffering described below.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader reader = new FileReader("unicode_data.txt", StandardCharsets.UTF_8)) {
     *     query.setNClob("unicode_text", reader).update();
     * }
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the NCLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated reader fails, in which case this query is closed
     */
    public NamedQuery setNClob(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNClob(index, valueSupplier == null ? value : valueSupplier.get());
        }

        return this;
    }

    /**
     * Sets an NCLOB (National Character Large Object) parameter using a Reader with a specified length.
     * The JDBC driver will read exactly 'length' characters from the Reader.
     *
     * <p>This method provides more control over the amount of Unicode data read from the Reader.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String unicodeText = "Unicode content...";
     * query.setNClob("description", new StringReader(unicodeText), unicodeText.length()).update();
     * }</pre>
     *
     * <p>Repeated occurrences of this name are buffered in memory and receive independent copies.
     * A single occurrence keeps the supplied reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the NCLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or {@code length} is negative; this query is closed
     *         before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null reader needs buffering
     * @throws SQLException if binding the reader at a position mapped to {@code parameterName} fails,
     *         or if buffering a repeated reader fails, in which case this query is closed
     */
    public NamedQuery setNClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, firstIndex, value, length, "length");

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            setNClob(index, valueSupplier == null ? value : valueSupplier.get(), length);
        }

        return this;
    }

    /**
     * Sets a URL parameter for the specified parameter name.
     *
     * <p>The URL is stored as a DATALINK value in the database. If the parameter name appears
     * multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setURL("website", URI.create("https://www.example.com").toURL());
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the URL object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setURL(final String parameterName, final URL value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setURL(index, value);
        }

        return this;
    }

    /**
     * Sets an SQL XML parameter for the specified parameter name.
     *
     * <p>The SQLXML interface is used for mapping SQL XML data type. If the parameter name appears
     * multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SQLXML xmlData = connection.createSQLXML();
     * try {
     *     try (Writer writer = xmlData.setCharacterStream()) {
     *         writer.write("<root><item>value</item></root>");
     *     }
     *     query.setSQLXML("xml_data", xmlData).update();
     * } finally {
     *     xmlData.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the SQLXML object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setSQLXML(final String parameterName, final java.sql.SQLXML value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setSQLXML(index, value);
        }

        return this;
    }

    /**
     * Sets a RowId parameter for the specified parameter name.
     *
     * <p>RowId is a SQL data type that represents the address of a row in a database table.
     * If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RowId rowId = resultSet.getRowId("ROWID");
     * query.setRowId("row_identifier", rowId).update();
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the RowId object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setRowId(final String parameterName, final java.sql.RowId value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setRowId(index, value);
        }

        return this;
    }

    /**
     * Sets a Ref (SQL REF) parameter for the specified parameter name.
     *
     * <p>A Ref is a reference to an SQL structured type value in the database.
     * If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Ref ref = resultSet.getRef("employee_ref");
     * query.setRef("manager_ref", ref).update();
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Ref object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setRef(final String parameterName, final java.sql.Ref value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setRef(index, value);
        }

        return this;
    }

    /**
     * Sets an Array parameter for the specified parameter name.
     *
     * <p>The Array interface is the mapping for the SQL ARRAY type. If the parameter name appears
     * multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Integer[] numbers = {1, 2, 3, 4, 5};
     * Array sqlArray = connection.createArrayOf("INTEGER", numbers);
     * try {
     *     query.setArray("number_list", sqlArray).update();
     * } finally {
     *     sqlArray.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Array object, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setArray(final String parameterName, final java.sql.Array value) throws IllegalArgumentException, SQLException {
        for (int index = firstParameterIndex(parameterName); index != 0; index = nextParameterIndex(parameterName, index)) {
            setArray(index, value);
        }

        return this;
    }

    /**
     * Sets an Object parameter for the specified parameter name, using the default SQL type mapping.
     *
     * <p>This is a generic method that can handle any Java object. The Abacus type system (and
     * the underlying JDBC driver) will convert the Java object to an appropriate SQL value.
     * Common mappings include:
     * <ul>
     * <li>String → VARCHAR/CHAR</li>
     * <li>Integer/Long → INTEGER/BIGINT</li>
     * <li>BigDecimal → NUMERIC/DECIMAL</li>
     * <li>Date/Timestamp → DATE/TIMESTAMP</li>
     * <li>Boolean → BOOLEAN/BIT</li>
     * <li>byte[] → BINARY/VARBINARY</li>
     * </ul>
     *
     * <p>A bean/entity value is bound as one value (its JSON string), not expanded into its properties; use
     * {@link #setParameters(Object)} to bind a bean's properties to the named parameters.
     *
     * <p>If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     * A repeated input stream or reader using a built-in binding is buffered once in memory. A registered
     * conversion for its runtime class keeps control of the binding.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("user_id", 12345)
     *      .setObject("created_date", new Timestamp(System.currentTimeMillis()))
     *      .setObject("is_active", true);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object containing the parameter value, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is absent (closing the query) or a built-in
     *         conversion to {@link Timestamp} would overflow
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered (in which case this query is closed), or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to a SQL type
     */
    public NamedQuery setObject(final String parameterName, final Object value) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);

        // A null value has no runtime type and is bound with setObject(index, null).
        return bindObject(parameterName, firstIndex, value, JdbcUtil.runtimeParameterType(value));
    }

    /**
     * Sets an Object parameter with a specified SQL type for the parameter name.
     *
     * <p>This method allows explicit control over the SQL type used when setting the parameter value.
     * Use this when the default type mapping is not sufficient or when you need to ensure a specific SQL type.
     * If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set a string as CHAR type instead of VARCHAR
     * query.setObject("code", "ABC", Types.CHAR);
     * // Set a number as DECIMAL with specific type
     * query.setObject("price", new BigDecimal("99.99"), Types.DECIMAL);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object containing the parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the SQL type (from java.sql.Types) to be used
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query,
     *                                  or {@code sqlType} is not a standard {@code java.sql.Types} constant; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered (in which case this query is closed), or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setObject(final String parameterName, final Object value, final int sqlType) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        checkSqlType(sqlType);

        if (value == null) {
            return bindNull(parameterName, firstIndex, sqlType);
        }

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        observeBinding(value);
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            stmt.setObject(index, valueSupplier == null ? value : valueSupplier.get(), sqlType);
        }

        return this;
    }

    /**
     * Sets an Object parameter with a specified SQL type and scale/length for the parameter name.
     *
     * <p>This method provides the most control over parameter setting, allowing specification of both
     * SQL type and additional type-specific information:
     * <ul>
     * <li>For numeric types (DECIMAL, NUMERIC): scaleOrLength represents the number of digits after the decimal point</li>
     * <li>For Java types {@link java.io.InputStream} and {@link java.io.Reader}: scaleOrLength represents the length of the data in the stream/reader</li>
     * <li>For all other types: this value is ignored (per the JDBC specification)</li>
     * </ul>
     *
     * <p>If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set a decimal with 2 decimal places
     * query.setObject("amount", new BigDecimal("123.45"), Types.DECIMAL, 2);
     * // Set an InputStream as BLOB with known length
     * query.setObject("data", value, Types.BLOB, contentLength);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object containing the parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the SQL type (from java.sql.Types) to be used
     * @param scaleOrLength for numeric types, the number of digits after the decimal point;
     *        for {@link java.io.InputStream}/{@link java.io.Reader}, the stream length; otherwise ignored
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query,
     *                                  {@code sqlType} is not a standard {@code java.sql.Types} constant, or the value is a stream or reader
     *                                  and {@code scaleOrLength} is negative; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered (in which case this query is closed), or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setObject(final String parameterName, final Object value, final int sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        checkSqlType(sqlType);

        if (value == null) {
            return bindNull(parameterName, firstIndex, sqlType);
        }

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, firstIndex, value, scaleOrLength, "scaleOrLength");

        observeBinding(value);
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            stmt.setObject(index, valueSupplier == null ? value : valueSupplier.get(), sqlType, scaleOrLength);
        }

        return this;
    }

    /**
     * Sets an Object parameter with a specified SQLType for the parameter name.
     *
     * <p>This method uses the JDBC 4.2 SQLType interface for type specification, providing better
     * type safety and vendor-specific type support compared to using int constants from java.sql.Types.
     * If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("user_id", 12345, JDBCType.INTEGER)
     *      .setObject("email", "user@example.com", JDBCType.VARCHAR)
     *      .setObject("balance", new BigDecimal("1000.00"), JDBCType.DECIMAL);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object containing the parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the SQLType to be used
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, or {@code sqlType} is {@code null}; this
     *         query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered (in which case this query is closed), or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed, the {@code value} cannot be converted to {@code sqlType},
     *         or the driver does not support the JDBC 4.2 {@code SQLType} overload
     */
    public NamedQuery setObject(final String parameterName, final Object value, final SQLType sqlType) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        checkArgNotNull(sqlType, cs.sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, firstIndex, value, Long.MAX_VALUE, "length");

        observeBinding(value);
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            stmt.setObject(index, valueSupplier == null ? value : valueSupplier.get(), sqlType);
        }

        return this;
    }

    /**
     * Sets an Object parameter with a specified SQLType and scale/length for the parameter name.
     *
     * <p>This method provides the most control when using JDBC 4.2 SQLType, allowing specification
     * of both SQL type and additional type-specific information. The meaning of scaleOrLength depends
     * on the SQL type being used: for numeric types it is the scale, for {@link java.io.InputStream}/{@link java.io.Reader}
     * it is the stream length, and for other types it is ignored (per the JDBC specification).
     *
     * <p>If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set a decimal with specific scale
     * query.setObject("price", new BigDecimal("99.999"), JDBCType.DECIMAL, 2);
     * // Set an InputStream as BLOB with known length
     * query.setObject("data", value, JDBCType.BLOB, contentLength);
     * }</pre>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object containing the parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the SQLType to be used
     * @param scaleOrLength for numeric types, the number of digits after the decimal point;
     *        for {@link java.io.InputStream}/{@link java.io.Reader}, the stream length; otherwise ignored
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, {@code sqlType} is {@code null}, or the value is a
     *         stream or reader and {@code scaleOrLength} is negative; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered (in which case this query is closed), or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed, the {@code value} cannot be converted to {@code sqlType},
     *         or the driver does not support the JDBC 4.2 {@code SQLType} overload
     */
    public NamedQuery setObject(final String parameterName, final Object value, final SQLType sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        checkArgNotNull(sqlType, cs.sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, firstIndex, value, scaleOrLength, "scaleOrLength");

        observeBinding(value);
        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            stmt.setObject(index, valueSupplier == null ? value : valueSupplier.get(), sqlType, scaleOrLength);
        }

        return this;
    }

    /**
     * Sets an Object parameter using a custom Type handler for the parameter name.
     *
     * <p>This method allows the use of custom type handlers from the Abacus framework, providing
     * complete control over how Java objects are converted to SQL values. This is particularly
     * useful for complex type mappings or when working with custom data types.
     *
     * <p>If the parameter name appears multiple times in the query, all occurrences will be set to the same value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Using a custom JSON type handler
     * Type<UserPreferences> jsonType = Type.of(UserPreferences.class);
     * query.setObject("preferences", userPrefs, jsonType);
     *
     * // Using an enum type handler
     * Type<Status> enumType = Type.of(Status.class);
     * query.setObject("status", Status.ACTIVE, enumType);
     * }</pre>
     *
     * @param <T> parameter value type
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object passed to the type handler; the handler determines how {@code null} is bound
     * @param type the Type handler to use for setting the parameter. Must not be {@code null}.
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the name is absent or {@code type} is {@code null} (both close the query),
     *         or a built-in conversion to {@link Timestamp} would overflow
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader handled by a built-in stream type cannot be buffered (in which case this query is closed), or if {@code type} throws
     *         {@code SQLException} while binding the {@code value} at a position mapped to {@code parameterName}, for example because the
     *         statement is closed
     */
    public <T> NamedQuery setObject(final String parameterName, final T value, final Type<T> type) throws IllegalArgumentException, SQLException {
        final int firstIndex = firstParameterIndex(parameterName);
        checkArgNotNull(type, cs.type);

        return bindObject(parameterName, firstIndex, value, type);
    }

    @SuppressWarnings("unchecked")
    private <T> NamedQuery bindObject(final String parameterName, final int firstIndex, final T value, final Type<T> type) throws SQLException {
        final Object effectiveValue;
        final Type<Object> effectiveType;

        if (Jdbc.needsHolderUnwrap(value, type)) {
            final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
            effectiveValue = unwrapped.value();
            effectiveType = unwrapped.type();
        } else {
            effectiveValue = value;
            effectiveType = (Type<Object>) type;
        }

        observeBinding(effectiveValue);
        if (nextParameterIndex(parameterName, firstIndex) == 0) {
            Jdbc.setUnwrappedTypedParameter(stmt, firstIndex, effectiveType, effectiveValue);
            return this;
        }

        // Custom Types may serialize a stream object without reading it, or require its concrete
        // subclass. Replay only the built-in stream handlers (including holder-unwrapped ones).
        if (JdbcUtil.usesBuiltInStreamBinding(effectiveValue, effectiveType)) {
            final Supplier<Object> valueSupplier = bufferInput(effectiveValue, Long.MAX_VALUE);

            for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
                effectiveType.set(stmt, index, valueSupplier.get());
            }

            return this;
        }

        for (int index = firstIndex; index != 0; index = nextParameterIndex(parameterName, index)) {
            Jdbc.setUnwrappedTypedParameter(stmt, index, effectiveType, effectiveValue);
        }

        return this;
    }

    /**
     * Sets multiple parameters from a Map containing parameter names and their values.
     *
     * <p>For each distinct named parameter declared in the SQL, this method looks the name up in the map
     * once; if the map contains a matching key, its value is bound to that parameter using the default
     * SQL type mapping (as if by {@code setObject}). The query passes each name unchanged to the map.
     * Matching follows the map's own key comparison rules, including any custom comparator.
     * A name that occurs several times in the SQL is read with one {@code containsKey} and, if
     * present, one {@code get} call, and that same value is bound at every occurrence, so a defaulting or
     * non-idempotent map (one computing or producing a new value, such as a stream, per {@code get}) binds
     * one consistent value. Map entries whose keys do not correspond to
     * named parameters in the SQL are ignored. Named parameters that are absent from the map are
     * left untouched — they keep any previously bound value or remain unbound — so several calls
     * can bind disjoint subsets; every parameter must be bound before the query is executed.
     * A binding failure closes this query because its parameters may have been only partially set.
     * A transaction rejection follows the closing rules of {@link AbstractQuery}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> params = new HashMap<>();
     * params.put("name", "John Doe");
     * params.put("age", 30);
     * params.put("email", "john@example.com");
     *
     * query.setParameters(params);
     * }</pre>
     *
     * @param parameters a map containing parameter names (without the ':' prefix) as keys and their values
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null}, or if a built-in conversion of a mapped value to
     *         {@link Timestamp} would overflow; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated non-null stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the mapped values to the underlying
     *         {@code PreparedStatement}, fails; this query is closed before the exception is rethrown
     */
    public NamedQuery setParameters(final Map<String, ?> parameters) throws IllegalArgumentException, SQLException {
        return setMapParameters(parameters);
    }

    // The Object and batch overloads accept an untyped map. Named binding only looks up
    // strings from the SQL and never needs to cast or enumerate the caller's keys.
    NamedQuery setMapParameters(final Map<?, ?> parameters) throws SQLException {
        checkOwnerThread();
        checkArgNotNull(parameters, cs.parameters);

        bindNamedValues(parameters, Map::containsKey, Map::get);
        return this;
    }

    /**
     * Sets parameters for the named query using the provided EntityId.
     * This method is used internally and is not typically called directly by users.
     *
     * <p>As in {@link #setParameters(Map)}, each distinct named parameter is looked up once ({@code containsKey}, then
     * {@code get} if present) and that value is bound at every occurrence of the name; a name absent from
     * {@code entityId} is left untouched.</p>
     *
     * @param entityId the EntityId containing parameter values; may be {@code null} only when this query has no parameters
     * @throws IllegalArgumentException if {@code entityId} is {@code null} and this query contains at least one parameter, or if a
     *         built-in conversion of one of its values to {@link Timestamp} would overflow; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated non-null stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the {@code entityId} values to the underlying
     *         {@code PreparedStatement}, fails; this query is closed before the exception is rethrown
     */
    void setParameters(final EntityId entityId) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        if (parameterCount > 0) {
            checkArgNotNull(entityId, cs.entityId);
            bindNamedValues(entityId, EntityId::containsKey, EntityId::get);
        }
    }

    // The accessors are unbound method references. Even in a large batch the query never captures or copies the source row.
    private <S> void bindNamedValues(final S parameters, final BiPredicate<S, String> containsKey, final BiFunction<S, String, Object> get)
            throws SQLException {
        try {
            final int[] firstIndexes = firstIndexesOfRepeatedNames();
            final Object[] values = firstIndexes == null ? null : borrowRepeatedNameValues();
            final boolean[] present = firstIndexes == null ? null : borrowRepeatedNamePresent();
            final Type<Object>[] types = firstIndexes == null ? null : borrowRepeatedNameTypes();
            PendingBindings<Integer> pending = null;

            try {
                for (int i = 0; i < parameterCount; i++) {
                    final String paramName = parameterNames.get(i);
                    final boolean repeated = firstIndexes != null && firstIndexes[i] != i;
                    final int firstIdx = repeated ? firstIndexes[i] : i;
                    final Object value;

                    if (repeated) {
                        // One read per key also gives stream-producing and non-idempotent sources a consistent value.
                        if (!present[firstIdx]) {
                            continue;
                        }

                        value = values[firstIdx];
                    } else {
                        // A defaulting map can produce a value even for a missing key. Leave that parameter untouched.
                        final boolean hasKey = containsKey.test(parameters, paramName);
                        value = hasKey ? get.apply(parameters, paramName) : null;

                        if (firstIndexes != null) {
                            present[i] = hasKey;
                        }

                        if (!hasKey) {
                            continue;
                        }
                    }

                    pending = bindNamedValue(i + 1, value, null, repeated, values, types, firstIdx, pending);
                }
                if (pending != null) {
                    pending.bind();
                }
            } finally {
                if (values != null) {
                    returnRepeatedNameScratch(values, present, types);
                }
            }
        } catch (final Throwable e) { // NOSONAR - user code may throw undeclared checked exceptions after partially binding a row
            closeAfterFailedBinding(e);
            throw e;
        }
    }

    /**
     * Sets parameters from various types of objects including beans, maps, collections, reference arrays, or single values.
     *
     * <p>This flexible method accepts different parameter sources:
     * <ul>
     * <li><b>Bean/Entity objects</b>: Properties matching parameter names will be used; a name may be a nested
     *     property path such as {@code address.street} (see the class documentation)</li>
     * <li><b>Map</b>: Entries with keys matching parameter names will be used</li>
     * <li><b>Collection/Object[]</b>: Elements will be assigned to parameter placeholders in positional order, one element
     *     per placeholder, so a name that occurs twice in the SQL consumes two elements</li>
     * <li><b>EntityId</b>: Values with keys matching parameter names will be used</li>
     * <li><b>Single value</b>: Used only if the query has exactly one parameter placeholder
     *     (a single named parameter appearing exactly once). With one placeholder, an object whose class looks like
     *     a bean but is bound as one value by the Abacus type system (such as a {@link java.util.Calendar}) and has no
     *     property or resolvable nested property path matching the placeholder is also bound as a single value.
     *     A matching property or nested path takes precedence even for a registered custom {@code Type}</li>
     * </ul>
     *
     * <p>A {@link Map} or {@link EntityId} supplies its entries even if its implementation also exposes bean
     * properties. A repeated name reads the entry only once, just as with the corresponding typed overload.</p>
     *
     * <p>Invalid arguments and binding failures close this query because its parameters may have been only partially set.
     * A transaction rejection follows the closing rules of {@link AbstractQuery}.
     *
     * <p>A bean property is bound through the type of the property, with one exception: an {@link InputStream} or
     * {@link Reader} held by a property without a type handler of its own (one declared as {@code Object}, as another
     * supertype of the stream such as {@code Closeable}, or as a type variable) is bound as a stream
     * ({@code setBinaryStream} or {@code setCharacterStream}) instead of with {@code setObject}. A property with a custom
     * {@code @Type} keeps its handler.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Using a bean
     * User user = new User("John", 30, "john@example.com");
     * query.setParameters(user);
     *
     * // Using a Map
     * Map<String, Object> params = Map.of("name", "John", "age", 30);
     * query.setParameters(params);
     *
     * // Using an array (parameters set by position)
     * query.setParameters(new Object[] {"John", 30, "john@example.com"});
     *
     * // Using a single value (for queries with one parameter)
     * query.setParameters("John");
     * }</pre>
     *
     * @param parameters an object containing the parameters (bean, map, collection, reference array, or single value)
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null}; if its class looks like a bean but has invalid property metadata;
     *         if it is a bean that lacks a property (or nested property path)
     *         matching one of the named parameters in the SQL (except the reserved system date/time parameter names {@code now}, {@code sysTime} and
     *         {@code sysDate}, which are skipped when no matching property exists, so they keep any value already bound to them or otherwise stay
     *         unbound — bind them separately); if it is none of a bean,
     *         {@code Map}, {@code Collection}, reference array or {@code EntityId} and the SQL does not have exactly one parameter placeholder;
     *         or if a built-in conversion of a bound value to {@link Timestamp} would overflow
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated non-null stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the parameter values to the underlying
     *         {@code PreparedStatement}, fails, for example because a collection or array supplies more values than the SQL has parameter placeholders
     * @see JdbcUtil#getNamedParameters(String)
     */
    public NamedQuery setParameters(final Object parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parameters, cs.parameters);

        try {
            // With one placeholder, classifying a class that its registered Type binds as one value resolves its bean
            // metadata, which fails for invalid property metadata (e.g. a blank-padded @Column name): close the query too.
            if (isBeanParameters(parameters)) {
                setBeanParameters(parameters, parameterNames);
            } else if (parameters instanceof final Map<?, ?> map) {
                return setMapParameters(map);
            } else if (parameters instanceof final Collection<?> values) {
                return setParameters(values);
            } else if (parameters instanceof final Object[] array) {
                return setParameters(array);
            } else if (parameters instanceof final EntityId entityId) {
                setParameters(entityId);
            } else if (parameterCount == 1) {
                setObject(1, parameters);
            } else {
                throw new IllegalArgumentException(
                        "Unsupported named parameter type: " + ClassUtil.getCanonicalClassName(parameters.getClass()) + " for SQL: " + namedSql.originalSql());
            }
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also a custom Type, Collection, or metadata failure
            closeAfterFailedBinding(e);
            throw e;
        }

        return this;
    }

    /**
     * Sets the specified named parameters from an entity (bean/record) by reading the matching properties.
     *
     * <p>For each name in {@code parameterNamesToSet}, the entity must expose a property that resolves
     * to that name — by exact property name, {@code @Column} name, or the usual case/underscore-insensitive
     * matching (so {@code :user_name} resolves to a {@code userName} property), or a nested property path
     * such as {@code address.street} (see the class documentation) — otherwise an
     * {@link IllegalArgumentException} is thrown. The value of that property is bound
     * to every occurrence of the named parameter in the SQL. Named parameters in the SQL that are
     * not listed in {@code parameterNamesToSet} are left unchanged: previously bound values are
     * retained, and parameters that remain unbound must be bound separately before execution.
     * Invalid arguments and binding failures close this query because its parameters may have been only partially set.
     * A transaction rejection follows the closing rules of {@link AbstractQuery}.
     *
     * <p>Names are processed in collection order. Listing the same name twice normally reads and binds its
     * property twice, so the last value wins. Once a name supplies a stream or reader through a built-in
     * binding, later selections of that name are skipped to avoid reading the source twice.</p>
     *
     * <p>As in {@link #setParameters(Object)}, an {@link InputStream} or {@link Reader} held by a property without a type
     * handler of its own (one declared as {@code Object}, as another supertype of the stream such as {@code Closeable}, or
     * as a type variable) is bound as a stream ({@code setBinaryStream} or {@code setCharacterStream}) instead of with
     * {@code setObject}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // SQL: UPDATE users SET name = :name, email = :email WHERE id = :id
     * User user = new User();
     * user.setId(1);
     * user.setName("John");
     * user.setEmail("john@example.com");
     *
     * // Bind only the name and email properties; bind id separately.
     * query.setParameters(user, Arrays.asList("name", "email"))
     *      .setLong("id", user.getId());
     * }</pre>
     *
     * @param entity the bean or record whose properties supply the parameter values
     * @param parameterNamesToSet the names of the parameters (and matching property names) to bind
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if {@code entity} is {@code null}, is not a bean/record class or its class has invalid property metadata,
     *         if {@code parameterNamesToSet} is {@code null}
     *         or contains a {@code null} element, if a listed property (or nested property path) does not exist on the {@code entity}, or if a listed name is not a
     *         parameter in the SQL query (all listed names are checked before any property value is read or bound), or if a built-in
     *         conversion of a property value to {@link Timestamp} would overflow
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated non-null stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the property values to the underlying
     *         {@code PreparedStatement}, fails
     * @see Beans#getPropNameList(Class)
     * @see Beans#getPropNames(Class, Collection)
     * @see JdbcUtil#getNamedParameters(String)
     */
    public NamedQuery setParameters(final Object entity, final Collection<String> parameterNamesToSet) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(entity, cs.entity);
        final Class<?> cls = entity.getClass();

        try {
            // Discovering bean properties can itself fail before getBeanInfo() is reached.
            if (!Beans.isBeanClass(cls)) {
                throw new IllegalArgumentException(
                        "Unsupported parameter type: " + ClassUtil.getCanonicalClassName(cls) + ". Only Entity/Record types are supported here");
            }
            checkArgNotNull(parameterNamesToSet, cs.parameterNamesToSet);

            // Inside the try: copying a custom Collection runs its code (toArray), which may fail, and must close the query too.
            // WHY always a copy, also of an ImmutableList: ImmutableList.wrap(list) is a live view of a mutable list, and the
            // names must not change between the check of every name and the binding loop.
            final List<String> names = new ArrayList<>(parameterNamesToSet);
            final PropInfo[] propInfos = new PropInfo[names.size()];
            final int[] parameterIndexes = new int[names.size()];
            List<PropInfo>[] propPaths = null;

            // Inside the try: invalid bean metadata (e.g. a blank-padded @Column name) fails here and must close the query too.
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);

            for (int i = 0; i < names.size(); i++) {
                final String parameterName = names.get(i);

                if (parameterName == null) {
                    throw new IllegalArgumentException("'parameterNamesToSet' cannot contain null elements");
                }

                propInfos[i] = entityInfo.getPropInfo(parameterName);

                if (propInfos[i] == null) {
                    final List<PropInfo> propPath = JdbcUtil.getNestedParameterPropPath(entityInfo, parameterName);

                    if (propPath == null) {
                        throw new IllegalArgumentException(
                                "No property found with name: " + parameterName + " in class: " + ClassUtil.getCanonicalClassName(cls));
                    }

                    if (propPaths == null) {
                        propPaths = JdbcUtil.newNestedParameterPaths(names.size());
                    }

                    propPaths[i] = propPath;
                    propInfos[i] = propPath.get(propPath.size() - 1);
                }

                parameterIndexes[i] = firstParameterIndex(parameterName);
            }

            PendingBindings<Integer> pending = null;
            Set<String> boundStreamNames = null;

            for (int parameter = 0, nameCount = names.size(); parameter < nameCount; parameter++) {
                final String parameterName = names.get(parameter);
                if (boundStreamNames != null && boundStreamNames.contains(parameterName)) {
                    // Duplicate selections must not consume the same stream a second time,
                    // including when the SQL contains only one occurrence of the name.
                    continue;
                }

                final PropInfo propInfo = propInfos[parameter];
                final Object propValue = JdbcUtil.getBeanParameterValue(entity, propInfo, propPaths == null ? null : propPaths[parameter]);
                final Type<Object> rawDbType = resolveBeanPropDbType(propInfo, propValue);
                final Object effectiveValue;
                final Type<Object> effectiveType;

                if (Jdbc.needsHolderUnwrap(propValue, rawDbType)) {
                    // WHY: Unwrap built-in holders before stream detection so holder-wrapped InputStream/Reader
                    // values are deduplicated in boundStreamNames and buffered across repeated/aliased bindings.
                    final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(propValue, rawDbType);
                    effectiveValue = unwrapped.value();
                    effectiveType = unwrapped.type();
                } else {
                    effectiveValue = propValue;
                    effectiveType = rawDbType;
                }

                final boolean hasMoreNames = parameter + 1 < nameCount;
                if (hasMoreNames && JdbcUtil.usesBuiltInStreamBinding(effectiveValue, effectiveType)) {
                    if (boundStreamNames == null) {
                        boundStreamNames = N.newHashSet();
                    }
                    boundStreamNames.add(parameterName);
                }

                for (int index = parameterIndexes[parameter]; index != 0;) {
                    final int nextIndex = nextParameterIndex(parameterName, index);
                    pending = setUnwrappedParameter(index, effectiveValue, effectiveType, hasMoreNames || nextIndex != 0, pending);
                    index = nextIndex;
                }
            }
            if (pending != null) {
                pending.bind();
            }
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also a custom Type of a property
            closeAfterFailedBinding(e);
            throw e;
        }

        return this;
    }

    /**
     * Sets parameters using a custom parameter setter function.
     *
     * <p>This method provides maximum flexibility by allowing you to define custom logic for
     * setting parameters. The setter function receives the parsed SQL, this NamedQuery instance,
     * and your parameters object. A setter failure propagates and closes this query, except when the setter
     * propagates or wraps a rejection of this query on the same thread that left it open. For example, a
     * reusable query stays open when its transaction has completed and buffering a repeated input is rejected.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * UserSearchCriteria criteria = new UserSearchCriteria();
     * criteria.setMinAge(25);
     * criteria.setMaxAge(35);
     * criteria.setActive(Boolean.TRUE);   // nullable Boolean for optional filter
     *
     * query.setParameters(criteria, (sql, q, c) -> {
     *     q.setInt("min_age", c.getMinAge());
     *     q.setInt("max_age", c.getMaxAge());
     *     if (c.getActive() != null) {
     *         q.setBoolean("is_active", c.getActive());
     *     } else {
     *         q.setNull("is_active", Types.BOOLEAN);
     *     }
     * });
     * }</pre>
     *
     * @param <T> the type of the parameters object
     * @param parameters the parameters object to pass to the setter
     * @param parametersSetter a tri-consumer that receives the parsed SQL, this NamedQuery instance, and the parameters object
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parametersSetter} is {@code null}, or if {@code parametersSetter} throws
     *         {@code IllegalArgumentException} (for example when binding an unknown parameter name)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because a value it binds is
     *         rejected by the driver
     */
    public <T> NamedQuery setParameters(final T parameters, final Jdbc.TriParametersSetter<? super NamedQuery, ? super T> parametersSetter)
            throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(namedSql, this, parameters);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): the setter may throw an undeclared checked exception
            closeAfterFailedBinding(e);
            throw e;
        }

        return this;
    }

    /**
     * Adds a collection of parameter sets for batch execution.
     *
     * <p>This method adds multiple sets of parameters to be executed as a batch operation.
     * Each element in the collection should be a parameter object compatible with
     * {@link #setParameters(Object)}, such as:
     * <ul>
     * <li>Bean objects with properties matching parameter names</li>
     * <li>Maps and {@link EntityId} objects with keys matching parameter names</li>
     * <li>{@code Object[]} arrays or Collections for positional parameters</li>
     * <li>Single values when the SQL has exactly one parameter placeholder</li>
     * </ul>
     *
     * <p>For a non-null first element, later non-null elements use the same parameter shape (see
     * {@link #addBatchParameters(Iterator)}). If the first element is {@code null}, later non-null elements are
     * dispatched individually through {@link #setParameters(Object)}. A {@code null} element is bound as SQL
     * {@code NULL}, which is only supported when the SQL has exactly one parameter placeholder.
     * If {@code batchParameters} is empty, this is a no-op and no batch is added. If a row is rejected or binding
     * or queuing a row fails, this query is closed because its batch may have been only partially queued.
     *
     * <p>After adding batch parameters, call {@link #batchUpdate()} or {@link #batchInsert()} to execute the batch.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = Arrays.asList(
     *     new User("John", 30, "john@example.com"),
     *     new User("Jane", 28, "jane@example.com"),
     *     new User("Bob", 35, "bob@example.com")
     * );
     *
     * String sql = "INSERT INTO users (name, age, email) VALUES (:name, :age, :email)";
     * try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, sql)) {
     *     query.addBatchParameters(users)
     *          .batchUpdate();
     * }
     *
     * // Using maps
     * List<Map<String, Object>> paramMaps = new ArrayList<>();
     * paramMaps.add(Map.of("id", 1, "status", "ACTIVE"));
     * paramMaps.add(Map.of("id", 2, "status", "INACTIVE"));
     *
     * String updateSql = "UPDATE users SET status = :status WHERE id = :id";
     * try (NamedQuery updateQuery = JdbcUtil.prepareNamedQuery(connection, updateSql)) {
     *     updateQuery.addBatchParameters(paramMaps)
     *                .batchUpdate();
     * }
     * }</pre>
     *
     * @param batchParameters a collection of parameter objects for batch processing
     * @return this NamedQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null}, or its {@code iterator()} returns {@code null}
     *         (this query is closed before the exception is thrown); if a row is {@code null}, or
     *         the first row is none of a bean, {@code Map}, {@code Collection}, reference array or
     *         {@code EntityId}, while the SQL does not have exactly one parameter placeholder; if the class of the first row, or, when the first
     *         row is {@code null}, of any later non-null row (each bound through {@link #setParameters(Object)}), looks like a bean but has
     *         invalid property metadata; if a bean row
     *         lacks a property (or nested property path) matching one of the named parameters, other than the reserved {@code now},
     *         {@code sysTime} and {@code sysDate} names; or a built-in conversion to {@link Timestamp} would overflow
     * @throws SQLException if buffering a repeated stream or reader, clearing or binding parameters on the underlying
     *         {@code PreparedStatement}, or adding a row to its batch, fails
     * @throws ClassCastException if the first row is a map, collection, reference array, or {@code EntityId},
     *         and a later non-null row is not of the same kind; or if the first row is a bean and a later
     *         non-null row is not an instance of the classes that declare the properties read from the first row
     *         (for example, a map, an array, or an unrelated bean with the same property names; a row of another
     *         subclass of those declaring classes is accepted — except when the SQL reads no bean properties,
     *         i.e., it has zero placeholders or only reserved {@code now}/{@code sysTime}/{@code sysDate}
     *         placeholders without matching bean properties, in which case later non-null rows must be instances
     *         of the first row's runtime class)
     * @see #setParameters(Object)
     * @see #addBatch()
     */
    @Beta
    @Override
    public NamedQuery addBatchParameters(final Collection<?> batchParameters)
            throws IllegalStateException, IllegalArgumentException, SQLException, ClassCastException {
        // Overridden only to document the named rows: the inherited method validates the collection and passes its
        // iterator to addBatchParameters(Iterator), which this class overrides.
        return super.addBatchParameters(batchParameters);
    }

    /**
     * Adds one batch row per element, binding the element to the first named parameter of the SQL.
     *
     * <p>Each element is bound, through the {@link Type} registered for {@code type}, to every occurrence of the named
     * parameter of the first placeholder, so a name the SQL repeats (as in {@code VALUES (:tag, :tag)}) receives the
     * element at each of its positions. Values already bound to the other named parameters are retained for every row.
     * A stream or reader bound to a repeated name is buffered once per row, as described in the class documentation.</p>
     *
     * <p>Unlike {@link #addBatchParameters(Collection)}, this method always binds an element as one value: a bean, map,
     * collection or array does not supply several named parameters, and a {@code null} element is bound through
     * {@code type}, also when the SQL has more than one placeholder.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO tags (name, slug) VALUES (:tag, :tag)";
     * try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, sql)) {
     *     query.addBatchParameters(List.of("java", "sql"), String.class)
     *          .batchUpdate();
     * }
     * }</pre>
     *
     * @param <T> the type of elements in the batch parameters collection
     * @param batchParameters the values, one per batch row. An empty collection adds no batch rows and returns this query unchanged.
     * @param type the class whose registered {@code Type} binds each element
     * @return this NamedQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code type} is {@code null}, {@code batchParameters.iterator()}
     *         returns {@code null}, or a built-in conversion to {@link Timestamp} would overflow (this query is closed before the
     *         exception is thrown)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty collection; whatever it throws is rethrown after closing this query, before any row is bound
     * @throws SQLException if buffering a repeated stream or reader, binding an element, or adding a row to the batch fails; this
     *         query is closed before the exception is rethrown
     * @see #addBatchParameters(Iterator, Class)
     */
    @Beta
    @Override
    public <T> NamedQuery addBatchParameters(final Collection<? extends T> batchParameters, final Class<T> type)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(type, cs.type);

        // As in the inherited method: resolve the type before the empty check, so that a malformed type also fails an empty batch.
        final Type<T> declaredType = typeOrClose(type);
        final Iterator<? extends T> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return this;
        }

        return addTypedBatchParameters(iter, declaredType);
    }

    /**
     * Adds one batch row per element of the iterator, binding the element to the first named parameter of the SQL.
     *
     * <p>As in {@link #addBatchParameters(Collection, Class)}, each element is bound as one value to every occurrence of
     * the named parameter of the first placeholder, and values already bound to the other named parameters are retained
     * for every row.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO holidays (starts_on, ends_on) VALUES (:day, :day)";
     * Iterator<LocalDate> days = holidays.iterator();
     * try (NamedQuery query = JdbcUtil.prepareNamedQuery(connection, sql)) {
     *     query.addBatchParameters(days, LocalDate.class)
     *          .batchUpdate();
     * }
     * }</pre>
     *
     * @param <T> the type of elements produced by the {@code batchParameters} iterator
     * @param batchParameters the values, one per batch row. An empty iterator adds no batch rows and returns this query unchanged.
     * @param type the class whose registered {@code Type} binds each element
     * @return this NamedQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code type} is {@code null}, or a built-in conversion to
     *         {@link Timestamp} would overflow (this query is closed before the exception is thrown)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty iterator; whatever it throws is rethrown after closing this query, before any row is bound
     * @throws SQLException if buffering a repeated stream or reader, binding an element, or adding a row to the batch fails; this
     *         query is closed before the exception is rethrown
     * @see #addBatchParameters(Collection, Class)
     */
    @Beta
    @Override
    public <T> NamedQuery addBatchParameters(final Iterator<? extends T> batchParameters, final Class<T> type)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(type, cs.type);

        return addTypedBatchParameters(batchParameters, typeOrClose(type));
    }

    private <T> NamedQuery addTypedBatchParameters(final Iterator<? extends T> batchParameters, final Type<T> type) throws SQLException {
        try {
            // WHY not position 1 only, as the inherited methods bind: a named parameter is bound at every occurrence. Position 1
            // alone left the later occurrences of a repeated first name unbound (the driver then fails the execution) or, worse,
            // bound to a value set earlier, which every row silently reused.
            // A first name that occurs once, and a SQL without placeholders (which the driver rejects), keep position 1.
            final String firstName = parameterCount > 1 ? parameterNames.get(0) : null;
            // firstParameterIndex also prepares the lookup of the later positions of a name in a large statement.
            final boolean repeated = firstName != null && nextParameterIndex(firstName, firstParameterIndex(firstName)) != 0;

            while (batchParameters.hasNext()) {
                final T value = batchParameters.next();

                if (repeated) {
                    bindObject(firstName, 1, value, type);
                } else {
                    bindTypedParameter(1, type, value);
                }

                addBatch();
            }
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also the caller's iterator or a custom Type
            closeSuppressingFailure(e);
            throw e;
        }

        return this;
    }

    /**
     * Adds a batch of parameters from an iterator for batch execution.
     *
     * <p>This method consumes parameter sets from an iterator without requiring a collection of
     * parameter objects. Each element provided by the iterator should be a parameter
     * object compatible with {@link #setParameters(Object)}, such as:
     * <ul>
     * <li>Bean objects with properties matching parameter names</li>
     * <li>Maps and {@link EntityId} objects with keys matching parameter names</li>
     * <li>{@code Object[]} arrays or Collections for positional parameters</li>
     * <li>Single values when the SQL has exactly one parameter placeholder</li>
     * </ul>
     *
     * <p>Repeated stream-valued names are buffered separately for each row as described in the class documentation.
     * The driver may retain those buffers with the queued bindings until the batch executes.
     *
     * <p>The runtime type of the first element (when it is non-null) determines how the remaining non-null
     * elements are interpreted, so they should have the same parameter shape. If the iterator is empty,
     * this is a no-op and no batch is added. A {@code null} element is only supported when the SQL has exactly one
     * parameter placeholder — a single named parameter appearing exactly once (it is bound as SQL
     * {@code NULL}); otherwise an {@link IllegalArgumentException} is thrown.
     * When the first element is {@code null}, each later non-null element is interpreted through
     * {@link #setParameters(Object)} rather than being forced to a scalar value.
     * Maps and {@link EntityId} objects are bound by key even when they also expose bean properties.
     * Bean elements resolve names, including nested property paths, as described in the class documentation.
     * With one placeholder, a bean whose {@code Type} binds it as a single value still supplies a matching property
     * or nested path; otherwise the whole object is bound, as in {@link #setParameters(Object)}.
     * For bean elements, a named parameter without a matching property is only tolerated for the reserved
     * system date/time names ({@code now}, {@code sysTime}, {@code sysDate}) — such parameters keep whatever
     * value was previously bound (or stay unbound); any other missing property causes an
     * {@link IllegalArgumentException}. If a row is rejected or binding or queuing a row fails, this query is
     * closed because its batch may have been only partially queued.
     *
     * <p>Map, collection, reference-array and {@code EntityId} rows clear all current parameter bindings
     * before each row, including the first. Consequently, missing values cannot inherit bindings from
     * a previous row or an earlier {@code setXxx} call; each such row must supply every required value.
     * When the first row is a bean, bean rows are not cleared and retain pre-bound values for the reserved system
     * date/time parameters described above (unless an intervening {@code null} row replaces the single parameter
     * binding with SQL {@code NULL}). When the first row is {@code null}, every later non-null row is
     * bound after all current parameter bindings are cleared.</p>
     *
     * <p>After adding batch parameters, call {@link #batchUpdate()} or {@link #batchInsert()} to execute the batch.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "UPDATE users SET email = :email WHERE id = :id";
     * // The iterator supplies one bean per batch entry. All entries are queued before execution.
     * try (java.util.stream.Stream<User> active = users.stream().filter(User::isActive);
     *      NamedQuery update = JdbcUtil.prepareNamedQuery(dataSource, sql)) {
     *     int[] counts = update.addBatchParameters(active.iterator()).batchUpdate();
     *     System.out.println("Submitted " + counts.length + " updates");
     * }
     * }</pre>
     *
     * @param batchParameters an iterator providing parameter objects for batch processing
     * @return this NamedQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null} (this query is closed before the exception is
     *         thrown); if a row is {@code null}, or
     *         the first row is none of a bean, {@code Map}, {@code Collection}, reference array or
     *         {@code EntityId}, while the SQL does not have exactly one parameter placeholder; if the class of the first row, or, when the first
     *         row is {@code null}, of any later non-null row (each bound through {@link #setParameters(Object)}), looks like a bean but has
     *         invalid property metadata; if a bean row
     *         lacks a property (or nested property path) matching one of the named parameters, other than the reserved {@code now},
     *         {@code sysTime} and {@code sysDate} names; or a built-in conversion to {@link Timestamp} would overflow
     * @throws SQLException if buffering a repeated stream or reader, clearing or binding parameters on the underlying
     *         {@code PreparedStatement}, or adding a row to its batch, fails
     * @throws ClassCastException if the first row is a map, collection, reference array, or {@code EntityId},
     *         and a later non-null row is not of the same kind; or if the first row is a bean and a later
     *         non-null row is not an instance of the classes that declare the properties read from the first row
     *         (for example, a map, an array, or an unrelated bean with the same property names; a row of another
     *         subclass of those declaring classes is accepted — except when the SQL reads no bean properties,
     *         i.e., it has zero placeholders or only reserved {@code now}/{@code sysTime}/{@code sysDate}
     *         placeholders without matching bean properties, in which case later non-null rows must be instances
     *         of the first row's runtime class)
     * @see #setParameters(Object)
     * @see #addBatchParameters(Collection)
     * @see #addBatch()
     */
    @Beta
    @Override
    public NamedQuery addBatchParameters(final Iterator<?> batchParameters)
            throws IllegalStateException, IllegalArgumentException, SQLException, ClassCastException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);

        try {
            if (!batchParameters.hasNext()) {
                return this;
            }

            final Object first = batchParameters.next();

            if (first == null) {
                addNullBatchParameter();

                while (batchParameters.hasNext()) {
                    final Object params = batchParameters.next();

                    if (params == null) {
                        addNullBatchParameter();
                    } else {
                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                }
            } else {
                final Class<?> cls = first.getClass();

                if (isBeanParameters(first)) {
                    final BeanParameterPlan plan = resolveOrGetCachedBeanParameters(cls, parameterNames);
                    // Reused across rows and across calls (cleared by setBeanParameters after every row).
                    final Object[] values = plan.firstIndexes() == null ? null : borrowRepeatedNameValues();

                    try {
                        setBeanParameters(first, plan, values);
                        addBatch();

                        while (batchParameters.hasNext()) {
                            final Object params = batchParameters.next();

                            if (params == null) {
                                addNullBatchParameter();
                                continue;
                            }

                            // Reject an incompatible row before any of its values is bound.
                            if (!cls.isInstance(params) && !plan.canRead(params)) {
                                throw new ClassCastException(
                                        "Cannot cast " + ClassUtil.getCanonicalClassName(params.getClass()) + " to " + ClassUtil.getCanonicalClassName(cls));
                            }

                            setBeanParameters(params, plan, values);
                            addBatch();
                        }
                    } finally {
                        if (values != null) {
                            repeatedNameValues = values;
                        }
                    }
                } else if (first instanceof final Map<?, ?> map) {
                    // Clear before every row (including the first) so no row can inherit positions bound
                    // earlier via setXxx. (The bean branch above deliberately never clears: pre-bound
                    // non-property named parameters are expected to survive across bean rows.)
                    stmt.clearParameters();
                    setMapParameters(map);
                    addBatch();

                    while (batchParameters.hasNext()) {
                        final Map<?, ?> params = (Map<?, ?>) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setMapParameters(params);
                        addBatch();
                    }
                } else if (first instanceof final Collection<?> values) {
                    stmt.clearParameters();
                    setParameters(values);
                    addBatch();

                    while (batchParameters.hasNext()) {
                        final Collection<?> params = (Collection<?>) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (first instanceof final Object[] array) {
                    stmt.clearParameters();
                    setParameters(array);
                    addBatch();

                    while (batchParameters.hasNext()) {
                        final Object[] params = (Object[]) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (first instanceof final EntityId entityId) {
                    stmt.clearParameters();
                    setParameters(entityId);
                    addBatch();

                    while (batchParameters.hasNext()) {
                        final EntityId params = (EntityId) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (parameterCount == 1) {
                    Class<?> lastClass = cls;
                    Type<Object> lastType = JdbcUtil.runtimeParameterType(first);
                    bindTypedParameter(1, lastType, first);
                    addBatch();

                    while (batchParameters.hasNext()) {
                        final Object val = batchParameters.next();

                        if (val == null) {
                            stmt.setObject(1, null);
                        } else {
                            final Class<?> valCls = val.getClass();

                            if (valCls != lastClass) {
                                lastType = JdbcUtil.runtimeParameterType(val);
                                lastClass = valCls;
                            }

                            bindTypedParameter(1, lastType, val);
                        }

                        addBatch();
                    }
                } else {
                    throw new IllegalArgumentException(
                            "Unsupported named parameter type: " + ClassUtil.getCanonicalClassName(cls) + " for SQL: " + namedSql.originalSql());
                }
            }

        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also the caller's iterator
            closeSuppressingFailure(e);
            throw e;
        }

        return this;
    }

    /**
     * Whether {@code parameters} is bound property-by-property as a bean by {@link #setParameters(Object)} and
     * {@link #addBatchParameters(Iterator)}.
     *
     * @param parameters the non-null parameters object
     * @return {@code true} if the object's properties supply the named parameter values
     */
    private boolean isBeanParameters(final Object parameters) {
        // Proxies can expose bean accessors unrelated to their keys. Keep the Object and batch paths
        // consistent with the typed overloads, regardless of the number of SQL placeholders.
        if (JdbcUtil.isKeyedParameter(parameters)) {
            return false;
        }

        final Class<?> cls = parameters.getClass();

        if (!Beans.isBeanClass(cls)) {
            return false;
        }

        if (parameterCount != 1 || Type.of(cls).isBean()) {
            return true;
        }

        // Some value classes pass Beans.isBeanClass only because they expose getter/setter pairs: classes the Abacus
        // type system binds as one value (GregorianCalendar, MutableBoolean, a class with a registered Type). With exactly
        // one placeholder, bind such a value directly, as the "single value" contract promises, instead of failing to find
        // a property named after the parameter. Matching direct/mapped properties and nested paths take precedence:
        // otherwise the same path binds the whole object with one placeholder but its leaf with several placeholders.
        // Resolve metadata only here; reading a getter during classification would evaluate it again during binding.
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(cls);
        final String parameterName = parameterNames.get(0);
        return beanInfo.getPropInfo(parameterName) != null || JdbcUtil.getNestedParameterPropPath(beanInfo, parameterName) != null;
    }

    /**
     * Adds one batch entry with the single parameter set to {@code null}, for a {@code null} element
     * encountered while iterating batch parameters. Only supported when the SQL has exactly one
     * parameter placeholder.
     *
     * @throws IllegalArgumentException if {@code parameterCount} is not exactly {@code 1}
     * @throws SQLException if clearing the parameters, binding SQL {@code NULL}, or adding the row to the batch fails
     */
    private void addNullBatchParameter() throws IllegalArgumentException, SQLException {
        if (parameterCount != 1) {
            throw new IllegalArgumentException(
                    "A null batch parameter is only supported when the SQL has exactly one parameter placeholder. SQL: " + namedSql.originalSql());
        }

        stmt.clearParameters();
        stmt.setObject(1, null);
        addBatch();
    }

}
