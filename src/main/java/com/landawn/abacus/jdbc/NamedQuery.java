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
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import com.landawn.abacus.util.IntList;
import com.landawn.abacus.util.N;

/**
 * A JDBC wrapper class that provides named parameter support for SQL queries, similar to Spring's
 * {@code NamedParameterJdbcTemplate}. This class wraps a {@link PreparedStatement} and lets you bind
 * values using named parameters (e.g. {@code :name}, {@code :age}, or the MyBatis-style {@code #{name}})
 * instead of positional placeholders ({@code ?}). The same named parameter may appear multiple times in the SQL; every occurrence is
 * bound to the same value. For stream and {@code Reader} values (the {@code setXxxStream},
 * {@code setBlob(String, InputStream...)}, {@code setClob(String, Reader...)} and
 * {@code setNClob(String, Reader...)} setters), repeated occurrences are buffered in memory once and
 * bound using independent streams or readers. A single occurrence is passed directly to the driver.
 * An explicit length limits the buffered bytes or characters, and the caller retains ownership of
 * the original stream or reader. Use distinct parameter names with separate streams for large values
 * that must remain streamed without buffering.
 * The same replay behavior applies to JDBC-typed object setters and built-in stream types used by
 * {@code setObject(String, Object)}, {@code setObject(String, Object, Type)} and map/bean parameter
 * binding on this {@code NamedQuery}, including its batch methods. Direct named-SQL execution through
 * {@link JdbcUtil} also replays built-in stream values for repeated Map, bean, record and EntityId names.
 * Custom {@code Type} implementations retain their own binding behavior and receive the original value.
 * Before buffering a repeated, non-null stream or reader, an already closed query is rejected with
 * {@link IllegalStateException} without consuming caller data.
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
 * idempotent still binds the same value to every occurrence of the name; {@link #setParameters(Object, Collection)}
 * reads a value once per listed name, so a name listed twice is read twice (a stream or reader value only once, however
 * often it is listed).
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
 * Lazy streams retain the statement until the stream is closed, and asynchronous operations retain
 * it until the task completes.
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
    private static final Type<Object> INPUT_STREAM_TYPE = (Type) N.typeOf(InputStream.class);

    /**
     * The built-in type that binds a {@link Reader} of any class with {@code setCharacterStream}; see
     * {@link #resolveBeanPropDbType(PropInfo, Object)}.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static final Type<Object> READER_TYPE = (Type) N.typeOf(Reader.class);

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

    /**
     * Lazily built index from parameter name to its 1-based parameter positions. The named setters
     * use it when {@code parameterCount >= MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP}; selective bean
     * binding also uses it for smaller queries. It is {@code null} until first needed.
     */
    private Map<String, IntList> paramNameIndexMap;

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
     * distinct name's value, and whether it is present), lazily allocated and reused by later calls (such as every row of
     * {@code addBatchParameters} with {@code Map} rows), or {@code null} while not allocated or borrowed by a running call.
     * {@link #setParameters(Object)} with a bean borrows only the value array.
     */
    private Object[] repeatedNameValues;

    /**
     * See {@link #repeatedNameValues}.
     */
    private boolean[] repeatedNamePresent;

    /**
     * The bean parameter plan resolved for the last bean class bound by this query (see
     * {@link #resolveOrGetCachedBeanParameters(Class)}), reused while the same class is bound again (a batch of beans, or a
     * reusable query), or {@code null}. It references that class, and so its class loader, only while this query is open:
     * {@link #closeStatement()} drops it, and a bean bound after the close is not cached, so a closed query a caller keeps
     * does not pin a bean class loaded by a child class loader. An open query pins it no longer than the statement and connection it holds.
     */
    private BeanParameterPlan cachedBeanParameterPlan;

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
            // statement, but if this ever fires, close this query (suppressing any close failure) so stmt does not leak.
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

    /**
     * Builds {@link #paramNameIndexMap}, mapping each parameter name to the 1-based positions of all
     * its occurrences in placeholder order. Callers invoke it only while the map is {@code null}; calling it again
     * rebuilds the map.
     */
    private void initParamNameIndexMap() {
        paramNameIndexMap = N.newHashMap(parameterCount);
        int index = 1;

        for (final String paramName : parameterNames) {
            final IntList indexes = paramNameIndexMap.computeIfAbsent(paramName, k -> new IntList(1));

            indexes.add(index++);
        }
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
     * Creates the "named parameter not found" exception and closes this query (and its statement),
     * suppressing any close failure into the exception, so the caller can simply throw the result.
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
     * Checks a named parameter before converting or validating its value or type.
     *
     * @param parameterName the exact parameter name to locate
     * @throws IllegalArgumentException if {@code parameterName} is absent from the SQL, including when it is {@code null};
     *         this query is closed before the exception is thrown
     */
    private void checkParameterName(final String parameterName) throws IllegalArgumentException {
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            for (final String name : parameterNames) {
                if (name.equals(parameterName)) {
                    return;
                }
            }

            throw closeAfterNamedParameterNotFound(parameterName);
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }
            if (!paramNameIndexMap.containsKey(parameterName)) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        }
    }

    private boolean isRepeatedParameter(final String parameterName) {
        checkParameterName(parameterName);

        return parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP ? parameterNames.indexOf(parameterName) != parameterNames.lastIndexOf(parameterName)
                : paramNameIndexMap.get(parameterName).size() > 1;
    }

    private <T> Supplier<T> repeatableStream(final String parameterName, final T value, final long length) throws SQLException {
        final boolean repeated = isRepeatedParameter(parameterName);
        if (length < 0) {
            checkArgument(false, "'length' can't be negative: " + length);
        }
        if (value == null || !repeated) {
            return () -> value;
        }
        assertNotClosed();
        try {
            return JdbcUtil.bufferForRepeatedBinding(value, length);
        } catch (final Throwable e) { // NOSONAR
            // Throwable: the caller's stream or reader can throw a checked exception it does not declare (Kotlin, a sneaky
            // throw), which skipped the cleanup and left a data-source query holding its connection.
            closeSuppressingFailure(e);
            throw e;
        }
    }

    private Supplier<?> repeatableParameter(final String parameterName, final Object value, final long length) throws SQLException {
        if (value instanceof InputStream input) {
            return repeatableStream(parameterName, input, length);
        } else if (value instanceof Reader reader) {
            return repeatableStream(parameterName, reader, length);
        }

        return () -> value;
    }

    @SuppressWarnings("unchecked")
    private <T> Supplier<T> repeatableParameter(final String parameterName, final T value, final Type<T> type) throws SQLException {
        // Custom Types may serialize a stream object without reading it, or require its concrete
        // subclass. Replay only the built-in stream handlers and keep invoking the originally chosen Type.
        if (JdbcUtil.usesBuiltInStreamBinding(value, type)) {
            return value instanceof InputStream ? (Supplier<T>) repeatableStream(parameterName, (InputStream) value, Long.MAX_VALUE)
                    : (Supplier<T>) repeatableStream(parameterName, (Reader) value, Long.MAX_VALUE);
        }

        return () -> value;
    }

    /**
     * The resolved bean properties that supply this query's placeholders for one bean class.
     *
     * @param beanClass the bean class the plan was resolved for
     * @param propInfos per placeholder, the property whose value and type are bound (see
     *        {@link #resolveBeanParameters(Class, PropInfo[])})
     * @param propPaths per placeholder, the nested property path to read, or {@code null} if no name resolves to one
     */
    private record BeanParameterPlan(Class<?> beanClass, PropInfo[] propInfos, List<PropInfo>[] propPaths) {
    }

    @SuppressWarnings("unchecked")
    private <T> Map<String, Supplier<?>> setParameter(final int parameterIndex, final String parameterName, final T value, final Type<T> type,
            Map<String, Supplier<?>> repeatedValues) throws SQLException {
        if (type == null) {
            stmt.setObject(parameterIndex, value);
        } else if (JdbcUtil.usesBuiltInStreamBinding(value, type)
                && ((repeatedValues != null && repeatedValues.containsKey(parameterName)) || isRepeatedParameter(parameterName))) {
            if (repeatedValues == null) {
                repeatedValues = N.newHashMap();
            }

            Supplier<?> supplier = repeatedValues.get(parameterName);
            if (supplier == null) {
                supplier = repeatableParameter(parameterName, value, type);
                repeatedValues.put(parameterName, supplier);
            }

            type.set(stmt, parameterIndex, (T) supplier.get());
        } else {
            type.set(stmt, parameterIndex, value);
        }

        return repeatedValues;
    }

    /**
     * Returns, for each placeholder, the index of the first placeholder with the same name, or {@code null} if no name
     * repeats; computed once per query.
     */
    private int[] firstIndexesOfRepeatedNames() {
        if (!firstIndexesOfRepeatedNamesResolved) {
            firstIndexesOfRepeatedNames = JdbcUtil.firstIndexesOfRepeatedNames(parameterNames);
            firstIndexesOfRepeatedNamesResolved = true;
        }

        return firstIndexesOfRepeatedNames;
    }

    /**
     * Takes {@link #repeatedNameValues} (allocating it if needed) for one {@code setParameters(Map|EntityId)} call; returned
     * by {@link #returnRepeatedNameScratch(Object[], boolean[])} (or, by a bean {@code setParameters(Object)} call, put back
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
     * Clears {@code values} (so this query retains no bound value) and keeps both arrays for the next call. Stale
     * {@code present} flags need no clearing: a call writes a name's flag at its first occurrence before any later
     * occurrence reads it.
     */
    private void returnRepeatedNameScratch(final Object[] values, final boolean[] present) {
        java.util.Arrays.fill(values, null);
        repeatedNameValues = values;
        repeatedNamePresent = present;
    }

    /**
     * Returns the bean parameter plan of {@code cls}: the cached one if {@code cls} is the class last bound, otherwise a newly
     * resolved one, which replaces it in the cache unless this query is closed. A class whose names fail to resolve leaves the
     * cache unchanged.
     *
     * @param cls the bean class
     * @return the plan of {@code cls}
     * @throws IllegalArgumentException if a placeholder name resolves to no property of {@code cls} (see
     *         {@link #resolveBeanParameters(Class, PropInfo[])})
     */
    private BeanParameterPlan resolveOrGetCachedBeanParameters(final Class<?> cls) throws IllegalArgumentException {
        final BeanParameterPlan cached = cachedBeanParameterPlan;

        // WHY one cached record: rebuilding a record from separate fields on every hit allocated it once per bound bean.
        if (cached != null && cached.beanClass() == cls) {
            return cached;
        }

        final PropInfo[] propInfos = new PropInfo[parameterCount];
        final List<PropInfo>[] propPaths = resolveBeanParameters(cls, propInfos);
        final BeanParameterPlan plan = new BeanParameterPlan(cls, propInfos, propPaths);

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
     * @param propInfos receives, per placeholder, the property whose value and type are bound (the leaf of a nested
     *        path), or {@code null} for a reserved system date/time name without a matching property
     * @return per placeholder, the nested property path to read (see {@link JdbcUtil#getNestedParameterPropPath}); or
     *         {@code null} if no name resolves to a nested property path
     * @throws IllegalArgumentException if a name other than a reserved system date/time name resolves to neither a property
     *         nor a nested property path of the bean
     */
    @SuppressWarnings("unchecked")
    private List<PropInfo>[] resolveBeanParameters(final Class<?> cls, final PropInfo[] propInfos) throws IllegalArgumentException {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        List<PropInfo>[] propPaths = null;

        for (int i = 0; i < parameterCount; i++) {
            final String parameterName = parameterNames.get(i);
            PropInfo propInfo = entityInfo.getPropInfo(parameterName);

            if (propInfo == null) {
                final List<PropInfo> propPath = JdbcUtil.getNestedParameterPropPath(entityInfo, parameterName);

                if (propPath != null) {
                    if (propPaths == null) {
                        propPaths = new List[parameterCount];
                    }

                    propPaths[i] = propPath;
                    propInfo = propPath.get(propPath.size() - 1);
                } else if (!JdbcUtil.SYS_DATE_TIME_NAME_SET.contains(parameterName)) {
                    throw new IllegalArgumentException("No property found with name: " + parameterName + " in class: " + ClassUtil.getCanonicalClassName(cls));
                }
            }

            propInfos[i] = propInfo;
        }

        return propPaths;
    }

    /**
     * Binds one bean's values to the placeholders resolved by {@link #resolveBeanParameters(Class, PropInfo[])}.
     *
     * @param bean the bean supplying the values
     * @param propInfos the resolved properties
     * @param propPaths the resolved nested property paths, or {@code null}
     * @param firstIndexes the result of {@link #firstIndexesOfRepeatedNames()}
     * @param values scratch space of {@code parameterCount} elements, required only when {@code firstIndexes} is not {@code null}
     * @throws SQLException if buffering a repeated stream or reader, or binding a value, fails
     */
    private void setBeanParameters(final Object bean, final PropInfo[] propInfos, final List<PropInfo>[] propPaths, final int[] firstIndexes,
            final Object[] values) throws SQLException {
        // A buffered replay of a repeated stream belongs to this bean only; a later batch row may supply a new stream.
        Map<String, Supplier<?>> repeatedValues = null;

        try {
            for (int i = 0; i < parameterCount; i++) {
                final PropInfo propInfo = propInfos[i];

                if (propInfo == null) {
                    continue;
                }

                final Object value;

                if (firstIndexes != null && firstIndexes[i] != i) {
                    // Every occurrence of a name binds the value read for its first occurrence: a getter need not be
                    // idempotent, and it may open a stream that would never be bound or closed.
                    value = values[firstIndexes[i]];
                } else {
                    value = JdbcUtil.getBeanParameterValue(bean, propInfo, propPaths == null ? null : propPaths[i]);

                    if (firstIndexes != null) {
                        values[i] = value;
                    }
                }

                repeatedValues = setParameter(i + 1, parameterNames.get(i), value, resolveBeanPropDbType(propInfo, value), repeatedValues);
            }
        } finally {
            if (values != null) {
                java.util.Arrays.fill(values, null);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNull(i + 1, sqlType);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNull(indexes.get(0), sqlType);
                } else if (indexes.size() == 2) {
                    setNull(indexes.get(0), sqlType);
                    setNull(indexes.get(1), sqlType);
                } else if (indexes.size() == 3) {
                    setNull(indexes.get(0), sqlType);
                    setNull(indexes.get(1), sqlType);
                    setNull(indexes.get(2), sqlType);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNull(indexes.get(i), sqlType);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNull(i + 1, sqlType, typeName);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNull(indexes.get(0), sqlType, typeName);
                } else if (indexes.size() == 2) {
                    setNull(indexes.get(0), sqlType, typeName);
                    setNull(indexes.get(1), sqlType, typeName);
                } else if (indexes.size() == 3) {
                    setNull(indexes.get(0), sqlType, typeName);
                    setNull(indexes.get(1), sqlType, typeName);
                    setNull(indexes.get(2), sqlType, typeName);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNull(indexes.get(i), sqlType, typeName);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBoolean(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBoolean(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setBoolean(indexes.get(0), value);
                    setBoolean(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setBoolean(indexes.get(0), value);
                    setBoolean(indexes.get(1), value);
                    setBoolean(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBoolean(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.BOOLEAN);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setByte(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setByte(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setByte(indexes.get(0), value);
                    setByte(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setByte(indexes.get(0), value);
                    setByte(indexes.get(1), value);
                    setByte(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setByte(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.TINYINT);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setShort(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setShort(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setShort(indexes.get(0), value);
                    setShort(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setShort(indexes.get(0), value);
                    setShort(indexes.get(1), value);
                    setShort(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setShort(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.SMALLINT);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setInt(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setInt(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setInt(indexes.get(0), value);
                    setInt(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setInt(indexes.get(0), value);
                    setInt(indexes.get(1), value);
                    setInt(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setInt(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.INTEGER);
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
            setNull(parameterName, java.sql.Types.INTEGER);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setLong(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setLong(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setLong(indexes.get(0), value);
                    setLong(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setLong(indexes.get(0), value);
                    setLong(indexes.get(1), value);
                    setLong(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setLong(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.BIGINT);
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
     *         is closed or the driver rejects the {@code value}; for a non-{@code null} {@code value} the underlying statement is also closed
     */
    public NamedQuery setLong(final String parameterName, final BigInteger value) throws IllegalArgumentException, ArithmeticException, SQLException {
        checkParameterName(parameterName);

        if (value == null) {
            setNull(parameterName, java.sql.Types.BIGINT);
        } else {
            try {
                setLong(parameterName, value.longValueExact());
            } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
                // Close on any failure, as the positional AbstractQuery and the CallableQuery overloads do.
                closeSuppressingFailure(e);
                throw e;
            }
        }

        return this;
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setFloat(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setFloat(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setFloat(indexes.get(0), value);
                    setFloat(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setFloat(indexes.get(0), value);
                    setFloat(indexes.get(1), value);
                    setFloat(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setFloat(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.REAL);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setDouble(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setDouble(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setDouble(indexes.get(0), value);
                    setDouble(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setDouble(indexes.get(0), value);
                    setDouble(indexes.get(1), value);
                    setDouble(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setDouble(indexes.get(i), value);
                    }
                }
            }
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
            setNull(parameterName, java.sql.Types.DOUBLE);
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBigDecimal(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBigDecimal(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setBigDecimal(indexes.get(0), value);
                    setBigDecimal(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setBigDecimal(indexes.get(0), value);
                    setBigDecimal(indexes.get(1), value);
                    setBigDecimal(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBigDecimal(indexes.get(i), value);
                    }
                }
            }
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
        checkParameterName(parameterName);

        if (value == null) {
            return setNull(parameterName, Types.DECIMAL);
        } else {
            return setBigDecimal(parameterName, new BigDecimal(value));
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setString(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setString(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setString(indexes.get(0), value);
                    setString(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setString(indexes.get(0), value);
                    setString(indexes.get(1), value);
                    setString(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setString(indexes.get(i), value);
                    }
                }
            }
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
        checkParameterName(parameterName);

        return setString(parameterName, value == null ? (String) null : value.toString()); //NOSONAR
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
        // No name check of its own: setNull(String, int) and setString(String, String) reject an unknown name (closing this
        // query) before they bind anything.
        if (value == null) {
            return setNull(parameterName, Types.VARCHAR);
        } else {
            return setString(parameterName, value.toString(10));
        }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNString(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNString(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setNString(indexes.get(0), value);
                    setNString(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setNString(indexes.get(0), value);
                    setNString(indexes.get(1), value);
                    setNString(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNString(indexes.get(i), value);
                    }
                }
            }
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
        checkParameterName(parameterName);

        return setNString(parameterName, value == null ? (String) null : value.toString()); //NOSONAR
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setDate(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setDate(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setDate(indexes.get(0), value);
                    setDate(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setDate(indexes.get(0), value);
                    setDate(indexes.get(1), value);
                    setDate(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setDate(indexes.get(i), value);
                    }
                }
            }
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
        checkParameterName(parameterName);

        setDate(parameterName, value == null ? null : value instanceof java.sql.Date ? (java.sql.Date) value : new java.sql.Date(value.getTime()));

        return this;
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setDate(final String parameterName, final LocalDate value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setDate(parameterName, value == null ? null : java.sql.Date.valueOf(value));

        return this;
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setTime(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setTime(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setTime(indexes.get(0), value);
                    setTime(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setTime(indexes.get(0), value);
                    setTime(indexes.get(1), value);
                    setTime(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setTime(indexes.get(i), value);
                    }
                }
            }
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
        checkParameterName(parameterName);

        setTime(parameterName, value == null ? null : value instanceof java.sql.Time ? (java.sql.Time) value : new java.sql.Time(value.getTime()));

        return this;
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
        checkParameterName(parameterName);

        setTime(parameterName, value == null ? null : java.sql.Time.valueOf(value));

        return this;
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setTimestamp(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setTimestamp(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setTimestamp(indexes.get(0), value);
                    setTimestamp(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setTimestamp(indexes.get(0), value);
                    setTimestamp(indexes.get(1), value);
                    setTimestamp(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setTimestamp(indexes.get(i), value);
                    }
                }
            }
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final java.util.Date value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setTimestamp(parameterName,
                value == null ? null : value instanceof java.sql.Timestamp ? (java.sql.Timestamp) value : new java.sql.Timestamp(value.getTime()));

        return this;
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final LocalDateTime value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setTimestamp(parameterName, value == null ? null : Timestamp.valueOf(value));

        return this;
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, or the {@code value} is outside the range supported
     *         by {@link Timestamp}. The range check is performed by {@link Timestamp#from(Instant)} and depends on the Java runtime: JDK 25
     *         throws, while older runtimes such as JDK 21 silently overflow and bind an incorrect timestamp instead
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final ZonedDateTime value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setTimestamp(parameterName, value == null ? null : Timestamp.from(value.toInstant()));

        return this;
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, or the {@code value} is outside the range supported
     *         by {@link Timestamp}. The range check is performed by {@link Timestamp#from(Instant)} and depends on the Java runtime: JDK 25
     *         throws, while older runtimes such as JDK 21 silently overflow and bind an incorrect timestamp instead
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final OffsetDateTime value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setTimestamp(parameterName, value == null ? null : Timestamp.from(value.toInstant()));

        return this;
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, or the {@code value} is outside the range supported
     *         by {@link Timestamp}. The range check is performed by {@link Timestamp#from(Instant)} and depends on the Java runtime: JDK 25
     *         throws, while older runtimes such as JDK 21 silently overflow and bind an incorrect timestamp instead
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}
     */
    public NamedQuery setTimestamp(final String parameterName, final Instant value) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);

        setTimestamp(parameterName, value == null ? null : Timestamp.from(value));

        return this;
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBytes(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBytes(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setBytes(indexes.get(0), value);
                    setBytes(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setBytes(indexes.get(0), value);
                    setBytes(indexes.get(1), value);
                    setBytes(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBytes(indexes.get(i), value);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setAsciiStream(String, InputStream, long)
     */
    public NamedQuery setAsciiStream(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setAsciiStream(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setAsciiStream(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setAsciiStream(indexes.get(0), valueSupplier.get());
                    setAsciiStream(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setAsciiStream(indexes.get(0), valueSupplier.get());
                    setAsciiStream(indexes.get(1), valueSupplier.get());
                    setAsciiStream(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setAsciiStream(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setAsciiStream(String, InputStream)
     */
    public NamedQuery setAsciiStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setAsciiStream(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setAsciiStream(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setAsciiStream(indexes.get(0), valueSupplier.get(), length);
                    setAsciiStream(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setAsciiStream(indexes.get(0), valueSupplier.get(), length);
                    setAsciiStream(indexes.get(1), valueSupplier.get(), length);
                    setAsciiStream(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setAsciiStream(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing binary data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setBinaryStream(String, InputStream, long)
     */
    public NamedQuery setBinaryStream(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBinaryStream(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBinaryStream(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setBinaryStream(indexes.get(0), valueSupplier.get());
                    setBinaryStream(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setBinaryStream(indexes.get(0), valueSupplier.get());
                    setBinaryStream(indexes.get(1), valueSupplier.get());
                    setBinaryStream(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBinaryStream(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing binary data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setBinaryStream(String, InputStream)
     */
    public NamedQuery setBinaryStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBinaryStream(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBinaryStream(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setBinaryStream(indexes.get(0), valueSupplier.get(), length);
                    setBinaryStream(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setBinaryStream(indexes.get(0), valueSupplier.get(), length);
                    setBinaryStream(indexes.get(1), valueSupplier.get(), length);
                    setBinaryStream(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBinaryStream(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing character data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setCharacterStream(String, Reader, long)
     */
    public NamedQuery setCharacterStream(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setCharacterStream(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setCharacterStream(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setCharacterStream(indexes.get(0), valueSupplier.get());
                    setCharacterStream(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setCharacterStream(indexes.get(0), valueSupplier.get());
                    setCharacterStream(indexes.get(1), valueSupplier.get());
                    setCharacterStream(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setCharacterStream(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setCharacterStream(String, Reader)
     */
    public NamedQuery setCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setCharacterStream(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setCharacterStream(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setCharacterStream(indexes.get(0), valueSupplier.get(), length);
                    setCharacterStream(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setCharacterStream(indexes.get(0), valueSupplier.get(), length);
                    setCharacterStream(indexes.get(1), valueSupplier.get(), length);
                    setCharacterStream(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setCharacterStream(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setNCharacterStream(String, Reader, long)
     */
    public NamedQuery setNCharacterStream(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNCharacterStream(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get());
                    setNCharacterStream(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get());
                    setNCharacterStream(indexes.get(1), valueSupplier.get());
                    setNCharacterStream(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNCharacterStream(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     * @see #setNCharacterStream(String, Reader)
     */
    public NamedQuery setNCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNCharacterStream(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get(), length);
                    setNCharacterStream(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setNCharacterStream(indexes.get(0), valueSupplier.get(), length);
                    setNCharacterStream(indexes.get(1), valueSupplier.get(), length);
                    setNCharacterStream(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNCharacterStream(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBlob(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBlob(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setBlob(indexes.get(0), value);
                    setBlob(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setBlob(indexes.get(0), value);
                    setBlob(indexes.get(1), value);
                    setBlob(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBlob(indexes.get(i), value);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing the BLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     */
    public NamedQuery setBlob(final String parameterName, final InputStream value) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBlob(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBlob(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setBlob(indexes.get(0), valueSupplier.get());
                    setBlob(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setBlob(indexes.get(0), valueSupplier.get());
                    setBlob(indexes.get(1), valueSupplier.get());
                    setBlob(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBlob(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the InputStream containing the BLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes to read from the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     */
    public NamedQuery setBlob(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<InputStream> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setBlob(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setBlob(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setBlob(indexes.get(0), valueSupplier.get(), length);
                    setBlob(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setBlob(indexes.get(0), valueSupplier.get(), length);
                    setBlob(indexes.get(1), valueSupplier.get(), length);
                    setBlob(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setBlob(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setClob(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setClob(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setClob(indexes.get(0), value);
                    setClob(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setClob(indexes.get(0), value);
                    setClob(indexes.get(1), value);
                    setClob(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setClob(indexes.get(i), value);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the CLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     */
    public NamedQuery setClob(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setClob(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setClob(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setClob(indexes.get(0), valueSupplier.get());
                    setClob(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setClob(indexes.get(0), valueSupplier.get());
                    setClob(indexes.get(1), valueSupplier.get());
                    setClob(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setClob(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the CLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the reader at a position mapped to {@code parameterName} fails,
     *         or if buffering a repeated reader fails
     */
    public NamedQuery setClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setClob(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setClob(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setClob(indexes.get(0), valueSupplier.get(), length);
                    setClob(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setClob(indexes.get(0), valueSupplier.get(), length);
                    setClob(indexes.get(1), valueSupplier.get(), length);
                    setClob(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setClob(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNClob(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNClob(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setNClob(indexes.get(0), value);
                    setNClob(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setNClob(indexes.get(0), value);
                    setNClob(indexes.get(1), value);
                    setNClob(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNClob(indexes.get(i), value);
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the NCLOB data, or {@code null} to set SQL {@code NULL}
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the {@code value} at a position mapped to {@code parameterName} fails, for example because the statement
     *         is closed or the driver rejects the {@code value}; also if buffering a repeated stream or reader fails
     */
    public NamedQuery setNClob(final String parameterName, final Reader value) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNClob(i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNClob(indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    setNClob(indexes.get(0), valueSupplier.get());
                    setNClob(indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    setNClob(indexes.get(0), valueSupplier.get());
                    setNClob(indexes.get(1), valueSupplier.get());
                    setNClob(indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNClob(indexes.get(i), valueSupplier.get());
                    }
                }
            }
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
     * A single occurrence keeps the supplied stream or reader unchanged for the driver.</p>
     *
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the Reader object containing the NCLOB data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query or length is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if binding the reader at a position mapped to {@code parameterName} fails,
     *         or if buffering a repeated reader fails
     */
    public NamedQuery setNClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        final Supplier<Reader> valueSupplier = repeatableStream(parameterName, value, length);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setNClob(i + 1, valueSupplier.get(), length);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setNClob(indexes.get(0), valueSupplier.get(), length);
                } else if (indexes.size() == 2) {
                    setNClob(indexes.get(0), valueSupplier.get(), length);
                    setNClob(indexes.get(1), valueSupplier.get(), length);
                } else if (indexes.size() == 3) {
                    setNClob(indexes.get(0), valueSupplier.get(), length);
                    setNClob(indexes.get(1), valueSupplier.get(), length);
                    setNClob(indexes.get(2), valueSupplier.get(), length);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setNClob(indexes.get(i), valueSupplier.get(), length);
                    }
                }
            }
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
     * query.setURL("website", new URL("https://www.example.com"));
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setURL(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setURL(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setURL(indexes.get(0), value);
                    setURL(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setURL(indexes.get(0), value);
                    setURL(indexes.get(1), value);
                    setURL(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setURL(indexes.get(i), value);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setSQLXML(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setSQLXML(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setSQLXML(indexes.get(0), value);
                    setSQLXML(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setSQLXML(indexes.get(0), value);
                    setSQLXML(indexes.get(1), value);
                    setSQLXML(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setSQLXML(indexes.get(i), value);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setRowId(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setRowId(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setRowId(indexes.get(0), value);
                    setRowId(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setRowId(indexes.get(0), value);
                    setRowId(indexes.get(1), value);
                    setRowId(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setRowId(indexes.get(i), value);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setRef(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setRef(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setRef(indexes.get(0), value);
                    setRef(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setRef(indexes.get(0), value);
                    setRef(indexes.get(1), value);
                    setRef(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setRef(indexes.get(i), value);
                    }
                }
            }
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
        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setArray(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setArray(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setArray(indexes.get(0), value);
                    setArray(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setArray(indexes.get(0), value);
                    setArray(indexes.get(1), value);
                    setArray(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setArray(indexes.get(i), value);
                    }
                }
            }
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
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered, or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to a SQL type
     */
    public NamedQuery setObject(final String parameterName, final Object value) throws IllegalArgumentException, SQLException {
        if (value instanceof InputStream || value instanceof Reader) {
            return setObject(parameterName, value, Type.of(value.getClass()));
        }

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setObject(i + 1, value);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setObject(indexes.get(0), value);
                } else if (indexes.size() == 2) {
                    setObject(indexes.get(0), value);
                    setObject(indexes.get(1), value);
                } else if (indexes.size() == 3) {
                    setObject(indexes.get(0), value);
                    setObject(indexes.get(1), value);
                    setObject(indexes.get(2), value);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setObject(indexes.get(i), value);
                    }
                }
            }
        }

        return this;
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
     *                                  or {@code sqlType} is not a standard {@code java.sql.Types} constant
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered, or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setObject(final String parameterName, final Object value, final int sqlType) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);
        checkSqlType(sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setObject(i + 1, valueSupplier.get(), sqlType);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                } else if (indexes.size() == 2) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType);
                } else if (indexes.size() == 3) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType);
                    setObject(indexes.get(2), valueSupplier.get(), sqlType);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setObject(indexes.get(i), valueSupplier.get(), sqlType);
                    }
                }
            }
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
     *                                  and {@code scaleOrLength} is negative
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader cannot be buffered, or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed or the {@code value} cannot be converted to {@code sqlType}
     * @see java.sql.Types
     */
    public NamedQuery setObject(final String parameterName, final Object value, final int sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);
        checkSqlType(sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, value, scaleOrLength);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setObject(i + 1, valueSupplier.get(), sqlType, scaleOrLength);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                } else if (indexes.size() == 2) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType, scaleOrLength);
                } else if (indexes.size() == 3) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(2), valueSupplier.get(), sqlType, scaleOrLength);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setObject(indexes.get(i), valueSupplier.get(), sqlType, scaleOrLength);
                    }
                }
            }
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
     * @throws SQLException if a repeated stream or reader cannot be buffered, or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed, the {@code value} cannot be converted to {@code sqlType},
     *         or the driver does not support the JDBC 4.2 {@code SQLType}
     *         overload
     */
    public NamedQuery setObject(final String parameterName, final Object value, final SQLType sqlType) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);
        checkArgNotNull(sqlType, cs.sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, value, Long.MAX_VALUE);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setObject(i + 1, valueSupplier.get(), sqlType);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                } else if (indexes.size() == 2) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType);
                } else if (indexes.size() == 3) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType);
                    setObject(indexes.get(2), valueSupplier.get(), sqlType);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setObject(indexes.get(i), valueSupplier.get(), sqlType);
                    }
                }
            }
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
     * @throws SQLException if a repeated stream or reader cannot be buffered, or binding the {@code value} at a position mapped to
     *         {@code parameterName} fails, for example because the statement is closed, the {@code value} cannot be converted to {@code sqlType},
     *         or the driver does not support the JDBC 4.2 {@code SQLType}
     *         overload
     */
    public NamedQuery setObject(final String parameterName, final Object value, final SQLType sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);
        checkArgNotNull(sqlType, cs.sqlType);

        final Supplier<?> valueSupplier = repeatableParameter(parameterName, value, scaleOrLength);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    setObject(i + 1, valueSupplier.get(), sqlType, scaleOrLength);
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                } else if (indexes.size() == 2) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType, scaleOrLength);
                } else if (indexes.size() == 3) {
                    setObject(indexes.get(0), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(1), valueSupplier.get(), sqlType, scaleOrLength);
                    setObject(indexes.get(2), valueSupplier.get(), sqlType, scaleOrLength);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        setObject(indexes.get(i), valueSupplier.get(), sqlType, scaleOrLength);
                    }
                }
            }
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
     * Type<UserPreferences> jsonType = TypeFactory.getType(UserPreferences.class);
     * query.setObject("preferences", userPrefs, jsonType);
     *
     * // Using an enum type handler
     * Type<Status> enumType = TypeFactory.getType(Status.class);
     * query.setObject("status", Status.ACTIVE, enumType);
     * }</pre>
     *
     * @param <T> parameter value type
     * @param parameterName the name of the parameter to be set (without the ':' prefix)
     * @param value the object passed to the type handler; the handler determines how {@code null} is bound
     * @param type the Type handler to use for setting the parameter. Must not be {@code null}.
     * @return this NamedQuery instance for method chaining
     * @throws IllegalArgumentException if the parameter name is not found in the SQL query, or {@code type} is {@code null}; this
     *         query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if a repeated stream or reader handled by a built-in stream type cannot be buffered, or if {@code type} throws
     *         {@code SQLException} while binding the {@code value} at a position mapped to {@code parameterName}, for example because the
     *         statement is closed
     */
    public <T> NamedQuery setObject(final String parameterName, final T value, final Type<T> type) throws IllegalArgumentException, SQLException {
        checkParameterName(parameterName);
        checkArgNotNull(type, cs.type);

        final Supplier<T> valueSupplier = repeatableParameter(parameterName, value, type);

        if (parameterCount < MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP) {
            int cnt = 0;

            for (int i = 0; i < parameterCount; i++) {
                if (parameterNames.get(i).equals(parameterName)) {
                    type.set(stmt, i + 1, valueSupplier.get());
                    cnt++;
                }
            }

            if (cnt == 0) {
                throw closeAfterNamedParameterNotFound(parameterName);
            }
        } else {
            if (paramNameIndexMap == null) {
                initParamNameIndexMap();
            }

            final IntList indexes = paramNameIndexMap.get(parameterName);

            if (indexes == null) {
                throw closeAfterNamedParameterNotFound(parameterName);
            } else {
                if (indexes.size() == 1) {
                    type.set(stmt, indexes.get(0), valueSupplier.get());
                } else if (indexes.size() == 2) {
                    type.set(stmt, indexes.get(0), valueSupplier.get());
                    type.set(stmt, indexes.get(1), valueSupplier.get());
                } else if (indexes.size() == 3) {
                    type.set(stmt, indexes.get(0), valueSupplier.get());
                    type.set(stmt, indexes.get(1), valueSupplier.get());
                    type.set(stmt, indexes.get(2), valueSupplier.get());
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        type.set(stmt, indexes.get(i), valueSupplier.get());
                    }
                }
            }
        }

        return this;
    }

    /**
     * Sets multiple parameters from a Map containing parameter names and their values.
     *
     * <p>For each distinct named parameter declared in the SQL, this method looks the name up in the map
     * once; if the map contains a matching key, its value is bound to that parameter using the default
     * SQL type mapping (as if by {@code setObject}). Keys are matched with {@code containsKey}, so they
     * must equal the parameter names exactly; unlike bean binding, no case or underscore normalization is
     * applied. A name that occurs several times in the SQL is read with one {@code containsKey} and, if
     * present, one {@code get} call, and that same value is bound at every occurrence, so a defaulting or
     * non-idempotent map (one computing or producing a new value, such as a stream, per {@code get}) binds
     * one consistent value. Map entries whose keys do not correspond to
     * named parameters in the SQL are ignored. Named parameters that are absent from the map are
     * left untouched — they keep any previously bound value or remain unbound — so several calls
     * can bind disjoint subsets; every parameter must be bound before the query is executed.
     * If any binding fails, this query is closed because its parameters may have been only partially set.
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
     * @throws IllegalArgumentException if {@code parameters} is {@code null}; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the mapped values to the underlying
     *         {@code PreparedStatement}, fails; this query is closed before the exception is rethrown
     */
    public NamedQuery setParameters(final Map<String, ?> parameters) throws IllegalArgumentException, SQLException {
        checkArgNotNull(parameters, cs.parameters);

        try {
            final int[] firstIndexes = firstIndexesOfRepeatedNames();
            // Reused across calls (e.g. every Map row of addBatchParameters) instead of allocated per call.
            final Object[] values = firstIndexes == null ? null : borrowRepeatedNameValues();
            final boolean[] present = firstIndexes == null ? null : borrowRepeatedNamePresent();
            Map<String, Supplier<?>> repeatedValues = null;

            try {
                for (int i = 0; i < parameterCount; i++) {
                    final String paramName = parameterNames.get(i);
                    final Object value;

                    if (firstIndexes != null && firstIndexes[i] != i) {
                        // Read each distinct key once so non-idempotent or stream-producing Map implementations
                        // bind a single consistent value across repeated placeholders without leaking extra streams.
                        final int firstIdx = firstIndexes[i];

                        if (!present[firstIdx]) {
                            continue;
                        }

                        value = values[firstIdx];
                    } else {
                        // WHY: containsKey before get, as documented: a defaulting Map (get returns a default for a missing key)
                        // must leave an absent name untouched instead of binding the default over an earlier binding.
                        final boolean hasKey = parameters.containsKey(paramName);
                        value = hasKey ? parameters.get(paramName) : null;

                        if (firstIndexes != null) {
                            present[i] = hasKey;
                            values[i] = value;
                        }

                        if (!hasKey) {
                            continue;
                        }
                    }

                    repeatedValues = setParameter(i + 1, paramName, value, value == null ? null : Type.of(value.getClass()), repeatedValues);
                }
            } finally {
                if (values != null) {
                    returnRepeatedNameScratch(values, present);
                }
            }
        } catch (final Throwable e) { // NOSONAR
            // Throwable: user code run here (a custom Map, a custom Type, the caller's stream or reader) written in Kotlin or
            // using a sneaky throw can throw a checked exception it does not declare, which skipped the close and left the
            // statement (and a data-source query's connection) open.
            closeSuppressingFailure(e);
            throw e;
        }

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
     * @throws IllegalArgumentException if {@code entityId} is {@code null} and this query contains at least one parameter;
     *         this query is closed before the exception is thrown
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the {@code entityId} values to the underlying
     *         {@code PreparedStatement}, fails; this query is closed before the exception is rethrown
     */
    void setParameters(final EntityId entityId) throws IllegalArgumentException, SQLException {
        if (parameterCount > 0) {
            checkArgNotNull(entityId, cs.entityId);
        }

        try {
            final int[] firstIndexes = firstIndexesOfRepeatedNames();
            // Reused across calls (e.g. every EntityId of addBatchParameters) instead of allocated per call.
            final Object[] values = firstIndexes == null ? null : borrowRepeatedNameValues();
            final boolean[] present = firstIndexes == null ? null : borrowRepeatedNamePresent();
            Map<String, Supplier<?>> repeatedValues = null;

            try {
                for (int i = 0; i < parameterCount; i++) {
                    final String paramName = parameterNames.get(i);
                    final Object value;

                    if (firstIndexes != null && firstIndexes[i] != i) {
                        final int firstIdx = firstIndexes[i];

                        if (!present[firstIdx]) {
                            continue;
                        }

                        value = values[firstIdx];
                    } else {
                        // WHY: containsKey before get, as in setParameters(Map): an absent key leaves the parameter untouched.
                        final boolean hasKey = entityId.containsKey(paramName);
                        value = hasKey ? entityId.get(paramName) : null;

                        if (firstIndexes != null) {
                            present[i] = hasKey;
                            values[i] = value;
                        }

                        if (!hasKey) {
                            continue;
                        }
                    }

                    repeatedValues = setParameter(i + 1, paramName, value, value == null ? null : Type.of(value.getClass()), repeatedValues);
                }
            } finally {
                if (values != null) {
                    returnRepeatedNameScratch(values, present);
                }
            }
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map)
            closeSuppressingFailure(e);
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
     * <p>If {@code parameters} is rejected or any binding fails, this query is closed because its parameters may
     * have been only partially set.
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
     *         matching one of the named parameters in the SQL (except the reserved system date/time parameter names {@code now}, {@code sysTime} and {@code
     *         sysDate}, which are skipped when no matching property exists, so they keep any value already bound to them or otherwise stay
     *         unbound — bind them separately); or if it is none of a bean,
     *         {@code Map}, {@code Collection}, reference array or {@code EntityId} and the SQL does not have exactly one parameter placeholder
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the parameter values to the underlying
     *         {@code PreparedStatement}, fails, for example because a collection or array supplies more values than the SQL has parameter placeholders
     * @see JdbcUtil#getNamedParameters(String)
     */
    @SuppressWarnings("rawtypes")
    public NamedQuery setParameters(final Object parameters) throws IllegalArgumentException, SQLException {
        checkArgNotNull(parameters, cs.parameters);

        final Class<?> cls = parameters.getClass();
        final boolean isBean;

        try {
            // With one placeholder, classifying a class that its registered Type binds as one value resolves its bean
            // metadata, which fails for invalid property metadata (e.g. a blank-padded @Column name): close the query too.
            isBean = isBeanParameters(parameters);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map)
            closeSuppressingFailure(e);
            throw e;
        }

        if (isBean) {
            try {
                final BeanParameterPlan plan = resolveOrGetCachedBeanParameters(cls);
                final int[] firstIndexes = firstIndexesOfRepeatedNames();

                // Reused across calls (e.g. a bean bound per execution) instead of allocated per call, as in setParameters(Map).
                final Object[] values = firstIndexes == null ? null : borrowRepeatedNameValues();

                try {
                    setBeanParameters(parameters, plan.propInfos(), plan.propPaths(), firstIndexes, values);
                } finally {
                    if (values != null) {
                        // Cleared by setBeanParameters. Every property is present, so no presence flags are borrowed.
                        repeatedNameValues = values;
                    }
                }
            } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also a custom Type of a property
                closeSuppressingFailure(e);
                throw e;
            }
        } else if (parameters instanceof Map) {
            return setParameters((Map<String, ?>) parameters);
        } else if (parameters instanceof Collection) {
            try {
                return setParameters((Collection) parameters);
            } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also a custom Collection
                closeSuppressingFailure(e);
                throw e;
            }
        } else if (parameters instanceof Object[]) {
            try {
                return setParameters((Object[]) parameters);
            } catch (final Throwable e) { // NOSONAR - as in setParameters(Map)
                closeSuppressingFailure(e);
                throw e;
            }
        } else if (parameters instanceof EntityId) {
            setParameters((EntityId) parameters);
        } else if (parameterCount == 1) {
            try {
                setObject(1, parameters);
            } catch (final Throwable e) { // NOSONAR - as in setParameters(Map)
                closeSuppressingFailure(e);
                throw e;
            }
        } else {
            final IllegalArgumentException iae = new IllegalArgumentException(
                    "Unsupported named parameter type: " + ClassUtil.getCanonicalClassName(parameters.getClass()) + " for SQL: " + namedSql.originalSql());

            closeSuppressingFailure(iae);
            throw iae;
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
     * If an argument is rejected or any binding fails, this query is closed because its parameters may have
     * been only partially set.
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
     *         if {@code parameterNamesToSet} is {@code
     *         null} or contains a {@code null} element, if a listed property (or nested property path) does not exist on the {@code entity}, or if a listed name is not a
     *         parameter in the SQL query; all listed names are checked before any property value is read or bound
     * @throws IllegalStateException if this query is closed and a repeated non-null stream or reader needs buffering
     * @throws SQLException if buffering a repeated stream or reader, or binding one of the property values to the underlying
     *         {@code PreparedStatement}, fails
     * @see Beans#getPropNameList(Class)
     * @see Beans#getPropNames(Class, Collection)
     * @see JdbcUtil#getNamedParameters(String)
     */
    @SuppressWarnings("unchecked")
    public NamedQuery setParameters(final Object entity, final Collection<String> parameterNamesToSet) throws IllegalArgumentException, SQLException {
        checkArgNotNull(entity, cs.entity);
        final Class<?> cls = entity.getClass();
        checkArgument(Beans.isBeanClass(cls),
                "Unsupported parameter type: " + ClassUtil.getCanonicalClassName(cls) + ". Only Entity/Record types are supported here");
        checkArgNotNull(parameterNamesToSet, cs.parameterNamesToSet);

        if (paramNameIndexMap == null) {
            initParamNameIndexMap();
        }

        try {
            // Inside the try: copying a custom Collection runs its code (toArray), which may fail, and must close the query too.
            // WHY always a copy, also of an ImmutableList: ImmutableList.wrap(list) is a live view of a mutable list, and the
            // names must not change between the check of every name and the binding loop.
            final List<String> names = new ArrayList<>(parameterNamesToSet);
            final PropInfo[] propInfos = new PropInfo[names.size()];
            final IntList[] parameterIndexes = new IntList[names.size()];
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
                        propPaths = new List[names.size()];
                    }

                    propPaths[i] = propPath;
                    propInfos[i] = propPath.get(propPath.size() - 1);
                }

                parameterIndexes[i] = paramNameIndexMap.get(parameterName);

                if (parameterIndexes[i] == null) {
                    throw closeAfterNamedParameterNotFound(parameterName);
                }
            }

            Map<String, Supplier<?>> repeatedValues = null;
            Set<String> boundStreamNames = null;

            for (int parameter = 0; parameter < names.size(); parameter++) {
                final String parameterName = names.get(parameter);
                if (boundStreamNames != null && boundStreamNames.contains(parameterName)) {
                    // Duplicate selections must not consume the same stream a second time,
                    // including when the SQL contains only one occurrence of the name.
                    continue;
                }

                final PropInfo propInfo = propInfos[parameter];
                final Object propValue = JdbcUtil.getBeanParameterValue(entity, propInfo, propPaths == null ? null : propPaths[parameter]);
                final Type<Object> dbType = resolveBeanPropDbType(propInfo, propValue);
                final IntList indexes = parameterIndexes[parameter];

                if (JdbcUtil.usesBuiltInStreamBinding(propValue, dbType)) {
                    if (boundStreamNames == null) {
                        boundStreamNames = N.newHashSet();
                    }
                    boundStreamNames.add(parameterName);
                }

                if (indexes.size() == 1) {
                    repeatedValues = setParameter(indexes.get(0), parameterName, propValue, dbType, repeatedValues);
                } else if (indexes.size() == 2) {
                    repeatedValues = setParameter(indexes.get(0), parameterName, propValue, dbType, repeatedValues);
                    repeatedValues = setParameter(indexes.get(1), parameterName, propValue, dbType, repeatedValues);
                } else if (indexes.size() == 3) {
                    repeatedValues = setParameter(indexes.get(0), parameterName, propValue, dbType, repeatedValues);
                    repeatedValues = setParameter(indexes.get(1), parameterName, propValue, dbType, repeatedValues);
                    repeatedValues = setParameter(indexes.get(2), parameterName, propValue, dbType, repeatedValues);
                } else {
                    for (int i = 0, size = indexes.size(); i < size; i++) {
                        repeatedValues = setParameter(indexes.get(i), parameterName, propValue, dbType, repeatedValues);
                    }
                }
            }
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): also a custom Type of a property
            closeSuppressingFailure(e);
            throw e;
        }

        return this;
    }

    /**
     * Sets parameters using a custom parameter setter function.
     *
     * <p>This method provides maximum flexibility by allowing you to define custom logic for
     * setting parameters. The setter function receives the parsed SQL, this NamedQuery instance,
     * and your parameters object. If the setter throws, the backing statement is closed and the
     * exception propagates to the caller.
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
     *         {@code IllegalArgumentException} (for example when binding an unknown parameter name); this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because a value it binds is
     *         rejected by the driver; any exception thrown by {@code parametersSetter} closes this query before propagating
     */
    public <T> NamedQuery setParameters(final T parameters, final Jdbc.TriParametersSetter<? super NamedQuery, ? super T> parametersSetter)
            throws IllegalArgumentException, SQLException {
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(namedSql, this, parameters);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(Map): the setter may throw an undeclared checked exception
            closeSuppressingFailure(e);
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
     * <li>Maps with keys matching parameter names</li>
     * <li>{@code Object[]} arrays or Collections for positional parameters</li>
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
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null}, or its {@code iterator()} returns {@code null}
     *         (this query is closed before the exception is thrown); if a row is {@code null}, or
     *         the first row is none of a bean, {@code Map}, {@code Collection}, reference array or
     *         {@code EntityId}, while the SQL does not have exactly one parameter placeholder; if the class of the first row, or, when the first
     *         row is {@code null}, of any later non-null row (each bound through {@link #setParameters(Object)}), looks like a bean but has
     *         invalid property metadata; or if a bean row
     *         lacks a property (or nested property path) matching one of the named parameters, other than the reserved {@code now},
     *         {@code sysTime} and {@code sysDate} names
     * @throws SQLException if buffering a repeated stream or reader, clearing or binding parameters on the underlying
     *         {@code PreparedStatement}, or adding a row to its batch, fails
     * @throws ClassCastException if the first row is a map, collection, reference array, or {@code EntityId},
     *         and a later non-null row is not of the same kind; or if the first row is a bean and a later
     *         non-null row is not an instance of the classes that declare the properties read from the first row
     *         (for example, a map, an array, or an unrelated bean with the same property names; a row of another
     *         subclass of those declaring classes is accepted)
     * @see #setParameters(Object)
     * @see #addBatch()
     */
    @Beta
    @Override
    public NamedQuery addBatchParameters(final Collection<?> batchParameters)
            throws IllegalStateException, IllegalArgumentException, SQLException, ClassCastException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);

        final Iterator<?> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return this;
        }

        return addBatchParameters(iter);
    }

    /**
     * Adds a batch of parameters from an iterator for batch execution.
     *
     * <p>This method consumes parameter sets from an iterator without requiring a collection of
     * parameter objects. Each element provided by the iterator should be a parameter
     * object compatible with {@link #setParameters(Object)}, such as:
     * <ul>
     * <li>Bean objects with properties matching parameter names</li>
     * <li>Maps with keys matching parameter names</li>
     * <li>{@code Object[]} arrays or Collections for positional parameters</li>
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
     * // Using an iterator from a database result
     * Iterator<User> userIterator = getUsersFromSource();
     * query.addBatchParameters(userIterator)
     *      .batchUpdate();
     *
     * // Using a separately prepared query and a stream of parameter objects
     * anotherQuery.addBatchParameters(
     *     userRepository.findAllActive()
     *                  .stream()
     *                  .filter(u -> u.getLastLogin().isAfter(oneMonthAgo))
     *                  .iterator()
     * ).batchUpdate();
     *
     * // Consume an existing stream; all rows are queued before the batch executes.
     * insertQuery.addBatchParameters(streamOfRecords.iterator())
     *            .batchUpdate();
     * }</pre>
     *
     * @param batchParameters an iterator providing parameter objects for batch processing
     * @return this NamedQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null} (this query is closed before the exception is
     *         thrown); if a row is {@code null}, or
     *         the first row is none of a bean, {@code Map}, {@code Collection}, reference array or
     *         {@code EntityId}, while the SQL does not have exactly one parameter placeholder; if the class of the first row, or, when the first
     *         row is {@code null}, of any later non-null row (each bound through {@link #setParameters(Object)}), looks like a bean but has
     *         invalid property metadata; or if a bean row
     *         lacks a property (or nested property path) matching one of the named parameters, other than the reserved {@code now},
     *         {@code sysTime} and {@code sysDate} names
     * @throws SQLException if buffering a repeated stream or reader, clearing or binding parameters on the underlying
     *         {@code PreparedStatement}, or adding a row to its batch, fails
     * @throws ClassCastException if the first row is a map, collection, reference array, or {@code EntityId},
     *         and a later non-null row is not of the same kind; or if the first row is a bean and a later
     *         non-null row is not an instance of the classes that declare the properties read from the first row
     *         (for example, a map, an array, or an unrelated bean with the same property names; a row of another
     *         subclass of those declaring classes is accepted)
     * @see #setParameters(Object)
     * @see #addBatchParameters(Collection)
     * @see #addBatch()
     */
    @Beta
    @Override
    @SuppressWarnings("rawtypes")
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
                    final BeanParameterPlan plan = resolveOrGetCachedBeanParameters(cls);
                    final PropInfo[] propInfos = plan.propInfos();
                    final List<PropInfo>[] propPaths = plan.propPaths();
                    final int[] firstIndexes = firstIndexesOfRepeatedNames();
                    // Reused by every row: each row overwrites a name's slot before its later occurrences read it.
                    final Object[] values = firstIndexes == null ? null : new Object[parameterCount];

                    setBeanParameters(first, propInfos, propPaths, firstIndexes, values);
                    addBatch();

                    Object params = null;
                    while (batchParameters.hasNext()) {
                        params = batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        } else if (params instanceof Object[]) {
                            // A property of a record or other immutable bean reads an Object[] as the bean's internal value
                            // array (by component order), so such a row would be bound silently instead of being rejected.
                            throw new ClassCastException(
                                    "Cannot cast " + ClassUtil.getCanonicalClassName(params.getClass()) + " to " + ClassUtil.getCanonicalClassName(cls));
                        }

                        setBeanParameters(params, propInfos, propPaths, firstIndexes, values);
                        addBatch();
                    }
                } else if (Map.class.isAssignableFrom(cls)) {
                    // Clear before every row (including the first) so no row can inherit positions bound
                    // earlier via setXxx. (The bean branch above deliberately never clears: pre-bound
                    // non-property named parameters are expected to survive across bean rows.)
                    stmt.clearParameters();
                    setParameters((Map<String, ?>) first);
                    addBatch();

                    Map<String, ?> params = null;

                    while (batchParameters.hasNext()) {
                        params = (Map<String, ?>) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (first instanceof Collection) {
                    stmt.clearParameters();
                    setParameters((Collection) first);
                    addBatch();

                    Collection params = null;
                    while (batchParameters.hasNext()) {
                        params = (Collection) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (first instanceof Object[]) {
                    stmt.clearParameters();
                    setParameters((Object[]) first);
                    addBatch();

                    Object[] params = null;
                    while (batchParameters.hasNext()) {
                        params = (Object[]) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (first instanceof EntityId) {
                    stmt.clearParameters();
                    setParameters((EntityId) first);
                    addBatch();

                    EntityId params = null;
                    while (batchParameters.hasNext()) {
                        params = (EntityId) batchParameters.next();

                        if (params == null) {
                            addNullBatchParameter();
                            continue;
                        }

                        stmt.clearParameters();
                        setParameters(params);
                        addBatch();
                    }
                } else if (parameterCount == 1) {
                    setObject(1, first); // typed binding via the Abacus type system, like the non-batch path
                    addBatch();

                    while (batchParameters.hasNext()) {
                        setObject(1, batchParameters.next());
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
        final Class<?> cls = parameters.getClass();

        if (!Beans.isBeanClass(cls)) {
            return false;
        }

        if (parameterCount != 1 || N.typeOf(cls).isBean()) {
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
