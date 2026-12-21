/*
 * Copyright (c) 2021, Haiyang Li.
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
package com.landawn.abacus.jdbc.dao;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Time;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ExceptionUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Wrapper;
import com.landawn.abacus.util.function.Function;

/**
 * Internal utility class providing helper methods for DAO operations.
 * <p>
 * This class contains static utility methods used internally by the DAO framework to support
 * various operations including:
 * <ul>
 *   <li>Capability detection — determining which optional DAO interfaces (for example
 *       {@link CrudDao}, {@link JoinEntityHelper}) a given DAO
 *       interface extends</li>
 *   <li>Method classification — recognizing whether a method's declaring class belongs to the base
 *       DAO, CRUD DAO, or join-entity-helper families, used to drive proxy-based dispatch</li>
 *   <li>ID handling — extraction of single and composite IDs from entities
 *       and client-side ID generation (see {@link #generateId(DaoBase)})</li>
 *   <li>Refresh support — computing the set of properties to select so that ID columns are always
 *       included</li>
 *   <li>DAO type casting and validation — narrowing join-entity helpers to their backing
 *       read and CRUD read views</li>
 *   <li>Asynchronous operation completion and result aggregation — joining batches of futures,
 *       restoring the interrupt status when needed, and combining failures without losing their causes</li>
 *   <li>Join metadata retrieval — looking up {@link JoinInfo} for an entity's join properties</li>
 *   <li>Data-source pinning — keeping a multi-statement operation (a join load, batched read or upsert) on one
 *       data source of the calling thread (see {@link #withPinnedDataSource(DaoBase, DataSource, Throwables.Supplier)})</li>
 *   <li>Key matching — typed bind parameters ({@link TypedParameter}) and comparison hints that group batch lookup
 *       results with their requested keys; the SQL predicate, never a hint, decides whether two keys match</li>
 * </ul>
 *
 * <p>
 * This class is marked as {@link Internal} and is not intended for direct use by application code.
 * It is designed to support the internal implementation of DAO interfaces and should only be
 * used by the framework itself.
 * </p>
 *
 * @see Dao
 * @see CrudDao
 * @see UncheckedDao
 * @see UncheckedCrudDao
 */
@Internal
public final class DaoUtil {
    // The metadata API returns an ordered list. Index it once for refresh and upsert validation
    // so checking every column stays linear without retaining an application class loader.
    private static final ClassValue<Set<String>> MAPPED_COLUMNS = new ClassValue<>() {
        @Override
        protected Set<String> computeValue(final Class<?> type) {
            return Set.copyOf(JdbcUtil.getSelectPropNames(type));
        }
    };

    // Probing an enum binding can call a JSON value accessor for every constant, so remember the answer
    // per enum class: slot 0 for the ordinal and slot 1 for the code representation. The values reference
    // only JDK classes, so an entry on a JDK enum (such as TimeUnit) keeps no class loader of this library reachable.
    private static final ClassValue<AtomicReferenceArray<Boolean>> INTEGER_ENUM_BINDINGS = new ClassValue<>() {
        @Override
        protected AtomicReferenceArray<Boolean> computeValue(final Class<?> type) {
            return new AtomicReferenceArray<>(2);
        }
    };

    // An excluded field can still have a getter and even a physical column. A default SELECT
    // omits it, so it cannot supply the stored value for a refresh or an upsert match.
    /**
     * Resolves {@code name} against {@code bean} and verifies that the property maps to a column
     * included in the default SELECT projection (excluding {@code @Transient} and {@code @JoinedBy} properties).
     *
     * @param bean the entity bean metadata
     * @param name the property or column name to resolve
     * @return the resolved {@link PropInfo}, or {@code null} if {@code name} does not match a property of {@code bean}
     * @throws IllegalArgumentException if {@code name} matches a transient or non-mapped property, or is blank/commented
     */
    @Internal
    public static PropInfo mappedProperty(final BeanInfo bean, final String name) {
        final PropInfo property = selectedProperty(bean, name);
        if (property != null && (property.isTransient || !MAPPED_COLUMNS.get(bean.clazz).contains(property.name))) {
            throw new IllegalArgumentException("Property '" + name + "' is not a mapped column of " + bean.clazz.getName());
        }
        return property;
    }

    private DaoUtil() {
    }

    // A handler or an override of update(Map, ...) may add an audit column. The map must also accept SQL nulls.
    static Map<String, Object> singleUpdate(final String property, final Object value) {
        final Map<String, Object> update = N.newHashMap(1);
        update.put(property, value);
        return update;
    }

    private record PinnedDataSource(DaoBase<?, ?> dao, DataSource source, PinnedDataSource previous) {
    }

    private static final ThreadLocal<PinnedDataSource> PINNED_DATA_SOURCE = new ThreadLocal<>();

    /**
     * Pins {@code source} as the active data source for {@code dao} on the current thread while {@code operation}
     * executes. Nested calls form a stack and the {@link ThreadLocal} entry is removed when the outermost call
     * unwinds so no thread-local reference leaks across pooled threads or class loaders.
     *
     * @param <T> the result type of {@code operation}
     * @param <E> the exception type that {@code operation} may throw
     * @param dao the DAO whose data source is pinned; must not be {@code null}
     * @param source the data source to pin; must not be {@code null}
     * @param operation the operation to execute while {@code source} is pinned; must not be {@code null}
     * @return the value returned by {@code operation}
     * @throws IllegalArgumentException if {@code dao}, {@code source}, or {@code operation} is {@code null}
     * @throws E if {@code operation} throws {@code E}
     */
    @Internal
    public static <T, E extends Throwable> T withPinnedDataSource(final DaoBase<?, ?> dao, final DataSource source, final Throwables.Supplier<T, E> operation)
            throws E {
        N.checkArgNotNull(dao, cs.dao);
        N.checkArgNotNull(source, cs.source);
        N.checkArgNotNull(operation, cs.operation);

        final PinnedDataSource previous = PINNED_DATA_SOURCE.get();
        PINNED_DATA_SOURCE.set(new PinnedDataSource(dao, source, previous));

        try {
            return operation.get();
        } finally {
            // WHY: remove the ThreadLocal entry when unwinding the outermost frame so pooled
            // threads never retain DAO, DataSource, or application ClassLoader references.
            if (previous == null) {
                PINNED_DATA_SOURCE.remove();
            } else {
                PINNED_DATA_SOURCE.set(previous);
            }
        }
    }

    /**
     * Returns the data source currently pinned on the calling thread for {@code dao} via
     * {@link #withPinnedDataSource(DaoBase, DataSource, Throwables.Supplier)}, or {@code null} if none is pinned.
     *
     * @param dao the DAO to inspect; may be {@code null}
     * @return the pinned {@link DataSource} for {@code dao}, or {@code null} if none is active
     */
    @Internal
    public static DataSource pinnedDataSource(final DaoBase<?, ?> dao) {
        if (dao == null) {
            return null;
        }

        for (PinnedDataSource frame = PINNED_DATA_SOURCE.get(); frame != null; frame = frame.previous) {
            if (frame.dao == dao) {
                return frame.source;
            }
        }

        return null;
    }

    /**
     * Keeps a join load, batched read or upsert on one database. Resolve only after argument
     * validation and honor an enclosing pin even when a custom DAO overrides {@code dataSource()}.
     * A DAO without a data source can still execute an in-memory operation.
     */
    static <T> T callPinned(final DaoBase<?, ?> dao, final Throwables.Supplier<T, SQLException> operation) throws SQLException {
        if (pinnedDataSource(dao) != null) {
            return operation.get();
        }

        final DataSource source = dao.dataSource();
        return source == null ? operation.get() : withPinnedDataSource(dao, source, operation);
    }

    static <T> T readBatches(final DaoBase<?, ?> dao, final boolean multipleQueries, final Throwables.Supplier<T, SQLException> read) throws SQLException {
        return multipleQueries ? callPinned(dao, read) : read.get();
    }

    /**
     * Rejects an operation documented to run in one transaction on a DAO whose {@code dataSource()} returns
     * {@code null} (allowed by {@code callPinned}): without a data source no transaction can be opened, and
     * running the statements one by one would silently lose the documented all-or-nothing behavior.
     *
     * @param operation a short description of the operation, used as the start of the message
     * @return the exception to throw
     */
    static IllegalStateException noDataSourceForTransaction(final String operation) {
        return new IllegalStateException(operation + " runs in a transaction, which requires the DAO's dataSource(); this DAO returns null");
    }

    static <T> T executeUpsert(final DaoBase<?, ?> dao, final boolean multipleRows, final Throwables.Supplier<T, SQLException> operation) throws SQLException {
        return callPinned(dao, () -> {
            final DataSource source = pinnedDataSource(dao);
            // Include the lookup in the rollback scope. A single row outside a transaction must
            // still work on externally managed connections that prohibit local transactions.
            // A DAO without a data source (see callPinned) has no transaction to open or join:
            // a single row runs without one; several rows fail before any statement rather than
            // lose their all-or-nothing scope (isInTransaction/beginTransaction would reject the
            // null source with an unrelated IAE).
            if (source == null && multipleRows) {
                throw noDataSourceForTransaction("An upsert of more than one entity");
            }

            final SqlTransaction transaction = source != null && (multipleRows || JdbcUtil.isInTransaction(source)) ? JdbcUtil.beginTransaction(source) : null;
            Throwable failure = null;

            try {
                final T result = operation.get();
                if (transaction != null) {
                    transaction.commit();
                }
                return result;
            } catch (final Throwable ex) {
                failure = ex;
                throw ex;
            } finally {
                rollbackIfNotCommitted(transaction, failure);
            }
        });
    }

    /**
     * A default method can enter a join helper through {@code Interface.super} without invoking
     * the proxy for the helper. The nested parent SELECT still goes through the proxy and must
     * not hand out a cached object that the helper will populate in place.
     *
     * @param dao the DAO performing the SELECT, or {@code null}
     * @return whether the current join helper is reading its parent through this DAO ({@code false} if {@code dao} is {@code null})
     */
    @Internal
    public static boolean isReadingJoinParent(final DaoBase<?, ?> dao) {
        return dao != null && JoinTasks.isReadingParent(dao);
    }

    private record JoinDeleteObserver(DaoBase<?, ?> dao, Throwables.TriConsumer<Collection<String>, Integer, DataSource, SQLException> observer,
            JoinDeleteObserver previous) {
    }

    private static final ThreadLocal<JoinDeleteObserver> JOIN_DELETE_OBSERVER = new ThreadLocal<>();

    /**
     * Reports each group of executor deletes to the calling proxy after all its workers finish,
     * including on failure. A forwarding default method can read the affected tables before it
     * returns. Observing only the helper leaves its executor and unrelated tasks untouched.
     * Observers nest per thread: the innermost one registered for the deleting DAO is notified, and the thread-local
     * entry is removed when the outermost call returns.
     *
     * @param <T> the invocation result type
     * @param <E> the failure type of the invocation
     * @param dao the DAO issuing the deletes
     * @param observer receives the selected names, row count (null on failure), and resolved data source on the submitting thread
     * @param operation the invocation to observe
     * @return the result of the invocation
     * @throws IllegalArgumentException if {@code dao}, {@code observer}, or {@code operation} is {@code null}
     * @throws E if the invocation fails
     */
    @Internal
    public static <T, E extends Throwable> T withJoinDeleteObserver(final DaoBase<?, ?> dao,
            final Throwables.TriConsumer<Collection<String>, Integer, DataSource, SQLException> observer, final Throwables.Supplier<T, E> operation) throws E {
        N.checkArgNotNull(dao, cs.dao);
        N.checkArgNotNull(observer, "observer");
        N.checkArgNotNull(operation, cs.operation);

        final JoinDeleteObserver previous = JOIN_DELETE_OBSERVER.get();
        JOIN_DELETE_OBSERVER.set(new JoinDeleteObserver(dao, observer, previous));
        try {
            return operation.get();
        } finally {
            if (previous == null) {
                JOIN_DELETE_OBSERVER.remove();
            } else {
                JOIN_DELETE_OBSERVER.set(previous);
            }
        }
    }

    static void completedJoinDeletes(final JoinEntityBase<?, ?> dao, final java.util.function.Supplier<Collection<String>> names, final int count,
            final DataSource source, final Throwable failure) throws SQLException {
        // A callback inside another DAO's default can still submit deletes for the outer DAO.
        JoinDeleteObserver current = JOIN_DELETE_OBSERVER.get();
        while (current != null && current.dao != dao) {
            current = current.previous;
        }
        if (current != null) {
            try {
                current.observer.accept(names.get(), failure == null ? count : null, source);
            } catch (final Throwable refreshFailure) {
                // The executor may have committed a delete and then rejected the submission.
                // Preserve that failure as well as any error invalidating the caller's cache.
                if (failure == null) {
                    throw refreshFailure;
                }
                if (refreshFailure instanceof final VirtualMachineError fatal && !(failure instanceof VirtualMachineError)) {
                    addSuppressedIfDifferent(fatal, failure);
                    throw fatal;
                }
                addSuppressedIfDifferent(failure, refreshFailure);
            }
        }
    }

    private record UpsertMatchContext(DaoBase<?, ?> dao, Condition cond, Collection<String> propNames, UpsertMatchContext previous) {
    }

    private static final ThreadLocal<UpsertMatchContext> UPSERT_MATCH_CONTEXT = new ThreadLocal<>();

    /**
     * Carries canonical match property names from {@code Dao.upsert(entity, matchPropNames)} across its delegation to
     * {@code upsert(entity, cond)} so stored match columns are preserved during merge without breaking overrides or mocks
     * of {@code upsert(T, Condition)}.
     */
    static <T> T withUpsertMatchPropNames(final DaoBase<?, ?> dao, final Condition cond, final Collection<String> propNames,
            final Throwables.Supplier<T, SQLException> action) throws SQLException {
        final UpsertMatchContext previous = UPSERT_MATCH_CONTEXT.get();
        UPSERT_MATCH_CONTEXT.set(new UpsertMatchContext(dao, cond, propNames, previous));

        try {
            return action.get();
        } finally {
            if (previous == null) {
                UPSERT_MATCH_CONTEXT.remove();
            } else {
                UPSERT_MATCH_CONTEXT.set(previous);
            }
        }
    }

    static Collection<String> upsertMatchPropNames(final DaoBase<?, ?> dao, final Condition cond) {
        for (UpsertMatchContext frame = UPSERT_MATCH_CONTEXT.get(); frame != null; frame = frame.previous) {
            if (frame.dao == dao && frame.cond == cond) {
                return frame.propNames;
            }
        }

        return null;
    }

    /** One lookup and its eventual result for all refresh targets sharing an ID. */
    static final class RefreshGroup<T> {
        final Object id;
        final Object key;
        final T firstTarget;
        List<T> additionalTargets;
        T source;

        RefreshGroup(final Object id, final Object key, final T target) {
            this.id = id;
            this.key = key;
            firstTarget = target;
        }

        void add(final T target) {
            if (additionalTargets == null) {
                additionalTargets = new ArrayList<>(1);
            }
            additionalTargets.add(target);
        }
    }

    // Column expressions have no property metadata. Use the normalizing reader for those and the
    // property's own JDBC conversion for mapped names. The caller chooses R through type inference.
    @SuppressWarnings({ "deprecation", "unchecked" })
    static <R> Jdbc.RowMapper<R> columnMapper(final DaoBase<?, ?> dao, final String name) {
        final Class<?> entityClass = dao.targetEntityClass();
        // WHY: a DAO double can omit targetEntityClass() or declare a non-bean scalar type (e.g. String);
        // ParserUtil.getBeanInfo rejects non-bean classes with IllegalArgumentException.
        final PropInfo property = entityClass != null && Beans.isBeanClass(entityClass) ? selectedProperty(ParserUtil.getBeanInfo(entityClass), name) : null;
        if (property == null) {
            return ColumnOne.getObject();
        }

        // The class mapper releases undelivered JDBC handles. A distinct property handler can lend a
        // handle or define a different conversion, even when it compares equal to the class's default.
        return property.dbType == N.typeOf(property.clazz) ? ColumnOne.get((Class<R>) property.clazz) : ColumnOne.get((Type<R>) property.dbType);
    }

    @SuppressWarnings("deprecation")
    static Jdbc.RowConsumer disposableRowConsumer(final DaoBase<?, ?> dao, final Consumer<DisposableObjArray> rowConsumer) {
        final Class<?> entityClass = dao.targetEntityClass();
        // WHY: forDisposableObjArray(Class, Consumer) looks up BeanInfo on the first row and throws
        // IllegalArgumentException for non-bean types (e.g. String); fall back when null or non-bean.
        return entityClass != null && Beans.isBeanClass(entityClass) ? Jdbc.RowConsumer.forDisposableObjArray(entityClass, rowConsumer)
                : Jdbc.RowConsumer.forDisposableObjArray(rowConsumer);
    }

    @SuppressWarnings("deprecation")
    static <T> Collection<String> updatePropNames(final DaoBase<?, ?> dao, final T entity) {
        final Class<?> entityClass = dao.targetEntityClass();
        return JdbcUtil.getUpdatePropNames(entityClass != null ? entityClass : entity.getClass());
    }

    /**
     * A value to be bound with a given type (that of the entity property it is written to or compared with) instead of the
     * type of its runtime class, e.g. an enum id stored as its ordinal. It is passed to the query builder as an ordinary
     * value, so that it keeps its position among the built statement's parameters, and the DAO implementation binds it with
     * that type. Deliberately not a bean or record: the builder must not read it as one.
     */
    @Internal
    public static final class TypedParameter {
        // The built-in stream types, shared by every stream value. WHY not Type.of(value.getClass()): that registers one Type per
        // runtime stream class in TypeFactory's static cache, which keeps that class (and its class loader) reachable.
        @SuppressWarnings({ "rawtypes", "unchecked" })
        private static final Type<Object> INPUT_STREAM_TYPE = (Type) N.typeOf(java.io.InputStream.class);
        @SuppressWarnings({ "rawtypes", "unchecked" })
        private static final Type<Object> READER_TYPE = (Type) N.typeOf(java.io.Reader.class);

        private final Object value;
        // A type can retain class metadata. The DAO records its binding separately from the serialized values.
        private final transient Type<Object> type;

        private TypedParameter(final Object value, final Type<Object> type) {
            this.value = value;
            this.type = type;
        }

        /**
         * Identifies the JDBC conversion used for this parameter. A cache key must distinguish
         * equal values with different bindings, for example an enum bound by name or by ordinal.
         *
         * @return the type used by {@link #setTo(PreparedStatement, int)}
         */
        public Type<?> bindingType() {
            return type;
        }

        /**
         * Returns the value wrapped to be bound with the property's type, or the value itself (bound by its runtime class) when
         * it is not an instance of the property's class: the property type would reject it, e.g. a {@code Long} given for an
         * {@code int} property. An {@link java.io.InputStream} or {@link java.io.Reader} given for a property whose type is the
         * built-in {@code ObjectType} (a property declared {@code Object}, {@code Closeable}, {@code Readable}, a type variable,
         * ...; not one with a custom {@code @Type}) is wrapped to be bound as a stream, with the built-in type of
         * {@code InputStream} or {@code Reader}. A {@code null} value is wrapped too: it renders {@code = ?} and binds SQL {@code NULL} with the
         * property's type (in a {@code SET} clause, or a by-id predicate, which then matches no row), not {@code IS NULL}.
         *
         * @param value the value; may be {@code null}
         * @param propInfo the property the value is written to or compared with; must not be {@code null}
         * @return the wrapped value, or {@code value}
         * @throws IllegalArgumentException if {@code propInfo} is {@code null}
         */
        public static Object of(final Object value, final PropInfo propInfo) throws IllegalArgumentException {
            N.checkArgNotNull(propInfo, cs.propInfo);

            // An InputStream/Reader held by a property of the built-in ObjectType is bound as a stream, as the entity binders do
            // (NamedQuery.resolveBeanPropDbType): the ObjectType would pass it to setObject, which drivers reject or do not read
            // as a stream. WHY the ObjectType class, not the instance of Object.class: a property declared Closeable,
            // AutoCloseable or Readable (or a type variable bounded by one) has an ObjectType instance of its own, and its
            // stream was bound with setObject. A custom @Type is another class and keeps its conversion.
            if (propInfo.dbType.getClass() == ObjectType.class) {
                if (value instanceof java.io.InputStream) {
                    return new TypedParameter(value, INPUT_STREAM_TYPE);
                } else if (value instanceof java.io.Reader) {
                    return new TypedParameter(value, READER_TYPE);
                }
            }

            final Class<?> targetClass = propInfo.clazz.isPrimitive() ? ClassUtil.wrap(propInfo.clazz) : propInfo.clazz;
            return value == null || targetClass.isInstance(value) ? new TypedParameter(value, propInfo.dbType) : value;
        }

        /**
         * Returns the wrapped value for binding and cache-key construction. Keep this method free of a
         * getter prefix so the SQL builder does not treat the parameter as a bean.
         *
         * @return the value
         */
        public Object value() {
            return value;
        }

        /**
         * Binds the value to the statement parameter with the property's type.
         *
         * @param stmt the statement
         * @param parameterIndex the 1-based parameter index
         * @throws SQLException if the driver fails to bind the value
         */
        public void setTo(final PreparedStatement stmt, final int parameterIndex) throws SQLException {
            Jdbc.setTypedParameter(stmt, parameterIndex, type, value);
        }

        // Arrays compare and render by content. Distinct conversion instances can bind the same value
        // differently even if the types implement value equality.
        @Override
        public boolean equals(final Object obj) {
            return this == obj || (obj instanceof final TypedParameter other && type == other.type && N.deepEquals(value, other.value));
        }

        @Override
        public int hashCode() {
            return 31 * N.deepHashCode(value) + System.identityHashCode(type);
        }

        @Override
        public String toString() {
            return N.deepToString(value);
        }
    }

    /**
     * Returns the value an id property is compared with: wrapped to be bound with the property's type (see
     * {@link TypedParameter}) when {@code entityInfo} is given and declares the property, otherwise the value itself.
     */
    private static Object idValue(final Object value, final String idPropName, final BeanInfo entityInfo) {
        final PropInfo propInfo = entityInfo == null ? null : entityInfo.getPropInfo(idPropName);

        return propInfo == null ? value : TypedParameter.of(value, propInfo);
    }

    // A metadata callback or a computed getter can remove a later match column without
    // triggering ConcurrentModificationException. A partial lookup could update the wrong row.
    static List<String> snapshotMatchPropNames(final Collection<String> matchPropNames) {
        final List<String> names = snapshotArguments(matchPropNames);
        N.checkArgNotEmpty(names, cs.matchPropNames);
        return names;
    }

    /**
     * Builds the condition the upsert family matches a row with: {@code name = ?} for each of {@code matchPropNames}, with the
     * entity's value bound with the property's type (see {@link TypedParameter}), and {@code name IS NULL} for a {@code null}
     * value, the documented upsert match of a null key. Each name must be a property of the entity's class: a nested property
     * path (such as {@code "address.street"}) is rejected, since it is not a column of the entity's table and would be rendered
     * into the SQL as a qualified name.
     *
     * <p>WHY: {@code Filters.allEqual} binds each value by its runtime class, so an ID or match property with a custom
     * {@code @Type} (an enum stored as its ordinal) failed to convert, or on a lenient database compared with another value.</p>
     *
     * @param entity the entity holding the values to match
     * @param matchPropNames the properties to match (each resolved to its canonical property name)
     * @return the condition
     * @throws IllegalArgumentException if {@code entity} is {@code null}, {@code matchPropNames} is {@code null} or empty, or
     *                                  a name does not resolve to a mapped column of the entity's class
     */
    static Condition typedAllEqual(final Object entity, final Collection<String> matchPropNames) throws IllegalArgumentException {
        return typedAllEqual(entity, matchPropNames, null);
    }

    /**
     * Builds the condition of {@link #typedAllEqual(Object, Collection)}, with the names resolved against
     * {@code targetEntityClass} (the DAO's entity class) instead of the entity's runtime class when it is given: the values are
     * still read from {@code entity}, which may be an instance of a subclass, but a property only the subclass declares is
     * rejected, since it is not a column of the DAO's table.
     *
     * @param entity the entity holding the values to match
     * @param matchPropNames the properties to match (each resolved to its canonical property name of {@code targetEntityClass})
     * @param targetEntityClass the class the names are resolved against, or {@code null} for the entity's class
     * @return the condition
     * @throws IllegalArgumentException if {@code entity} is {@code null}, {@code matchPropNames} is {@code null} or empty, or
     *                                  a name does not resolve to a mapped column of {@code targetEntityClass}
     *                                  (or, if it is {@code null}, of the entity's class)
     */
    static Condition typedAllEqual(final Object entity, final Collection<String> matchPropNames, final Class<?> targetEntityClass)
            throws IllegalArgumentException {
        return typedAllEqual(entity, matchPropNames, targetEntityClass, null);
    }

    static Condition typedAllEqual(final Object entity, final Collection<String> matchPropNames, final Class<?> targetEntityClass,
            final Set<String> resolvedPropNames) throws IllegalArgumentException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotEmpty(matchPropNames, cs.matchPropNames);

        final Class<?> cls = targetEntityClass != null ? targetEntityClass : entity.getClass();
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final List<Condition> conditions = new ArrayList<>(matchPropNames.size());
        final Set<String> seen = resolvedPropNames != null ? resolvedPropNames : (matchPropNames.size() > 1 ? HashSet.newHashSet(matchPropNames.size()) : null);

        for (final String propName : matchPropNames) {
            final PropInfo propInfo = mappedProperty(entityInfo, propName);

            // WHY no nested paths: Filters.allEqual read "address.street" through the nested bean but rendered it as a
            // qualified column, so the lookup failed in the database ("Column ADDRESS.STREET not found").
            N.checkArgument(propInfo != null, "No property found with name: %s in class: %s", propName, ClassUtil.getCanonicalClassName(cls));

            // A second spelling of a match column must not re-read a computed getter or bind a stream a second time.
            if (seen != null && !seen.add(propInfo.name)) {
                continue;
            }

            conditions.add(typedEqual(propInfo.name, propInfo.getPropValue(entity), propInfo));
        }

        return Filters.and(conditions);
    }

    // Most text keys are used only for hash lookups. Compute the normalized String hash
    // directly for Latin-1. Materialize the folded text only for other scripts or when two
    // different spellings have the same hash.
    private static final class TextCandidate implements Comparable<TextCandidate> {
        private static final int[] FOLDED_HASH = new int[256];
        private static final int[] MULTIPLIER = new int[256];

        static {
            // Latin-1 case folding is independent of the surrounding characters. Appending
            // a folded string of length n multiplies the old hash by 31^n, even when a
            // character disappears (n = 0) or expands into several letters.
            for (int i = 0; i < FOLDED_HASH.length; i++) {
                final String folded = unicodeCandidate(String.valueOf((char) i));
                FOLDED_HASH[i] = folded.hashCode();
                int multiplier = 1;
                for (int j = 0; j < folded.length(); j++) {
                    multiplier *= 31;
                }
                MULTIPLIER[i] = multiplier;
            }
        }

        private final String text;
        private final int hash;
        private volatile String normalized;

        TextCandidate(final String text) {
            this.text = text;
            int result = 0;
            for (int i = 0; i < text.length(); i++) {
                final int ch = text.charAt(i);
                if (ch >= FOLDED_HASH.length) {
                    normalized = unicodeCandidate(text);
                    hash = normalized.hashCode();
                    return;
                }
                result = result * MULTIPLIER[ch] + FOLDED_HASH[ch];
            }
            hash = result;
        }

        private String folded() {
            String folded = normalized;
            if (folded == null) {
                folded = unicodeCandidate(text);
                normalized = folded;
            }
            return folded;
        }

        // HashMap can order a tree of distinct keys with equal hashes. Reuse the same
        // folded spelling for ordering and equality, including when a Latin-1 key expands.
        @Override
        public int compareTo(final TextCandidate other) {
            return folded().compareTo(other.folded());
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            return this == obj
                    || obj instanceof final TextCandidate other && hash == other.hash && (text.equals(other.text) || folded().equals(other.folded()));
        }
    }

    private static String unicodeCandidate(final String value) {
        // Compatibility decomposition also covers full-width, circled and ligature forms. Fold
        // both cases for pairs like dotless i and final sigma and expansions like sharp s to SS.
        final String decomposed = Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD).toUpperCase(Locale.ROOT);
        final StringBuilder folded = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length();) {
            final int cp = decomposed.codePointAt(i);
            final int kind = Character.getType(cp);
            if (kind == Character.DECIMAL_DIGIT_NUMBER) {
                folded.append((char) ('0' + Character.digit(cp, 10)));
            } else if (kind != Character.NON_SPACING_MARK && kind != Character.COMBINING_SPACING_MARK && kind != Character.ENCLOSING_MARK
                    && kind != Character.DASH_PUNCTUATION && cp != '\u2212' && kind != Character.CONTROL && kind != Character.FORMAT
                    && !Character.isSpaceChar(cp)) {
                // NFKD leaves some letters intact that primary-strength collations such as MySQL's
                // utf8mb4_0900_ai_ci equate with plain letters. Without a shared hint, an exact
                // hit in the batch can hide a second spelling. SQL verifies the original bindings.
                final int lower = Character.toLowerCase(cp);
                switch (lower) {
                    // Finnish can equate V with W, and Lithuanian I with Y, even for ASCII
                    // keys. Include these pairs in the Latin-1 hash too. SQL decides the match.
                    case 'w' -> folded.append('v');
                    case 'i' -> folded.append('y');
                    case '\u00e6' -> folded.append("ae");
                    case '\u0153' -> folded.append("oe");
                    case '\u00fe' -> folded.append("th");
                    case '\u00f0', '\u0111' -> folded.append('d');
                    case '\u0127' -> folded.append('h');
                    case '\u0142' -> folded.append('l');
                    case '\u00f8' -> folded.append('o');
                    case '\u00b7' -> {
                        // NFKD represents L with middle dot (U+013F) as two characters.
                    }
                    case '\u03b9' -> {
                        // Combining iota (U+0345) disappears in primary comparisons but uppercases
                        // to Greek iota in case-insensitive comparisons. Ask SQL about both spellings.
                    }
                    default -> folded.appendCodePoint(lower >= 'ぁ' && lower <= 'ヶ' ? kanaCandidate(lower) : lower);
                }
            }
            i += Character.charCount(cp);
        }
        // TextCandidate retains the original key. Avoid retaining a second copy of unchanged text.
        return value.contentEquals(folded) ? value : folded.toString();
    }

    private static int kanaCandidate(final int cp) {
        // The basic katakana and hiragana blocks are aligned. Some collations also ignore kana
        // size. Width and voiced marks have already been handled by compatibility decomposition.
        final int hiragana = cp >= 'ァ' ? cp - ('ァ' - 'ぁ') : cp;
        return switch (hiragana) {
            case 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'っ', 'ゃ', 'ゅ', 'ょ', 'ゎ' -> hiragana + 1;
            case 'ゕ' -> 'か';
            case 'ゖ' -> 'け';
            default -> hiragana;
        };
    }

    /**
     * Indicates whether a declared key can contain a JDBC scalar whose Java equality is by identity
     * ({@link StringBuilder}, {@link StringBuffer} or an atomic number/boolean): {@code true} for those types and their
     * supertypes such as {@code Object}, {@code CharSequence} or {@code Number}.
     *
     * @param type the declared component type; must not be {@code null}
     * @return whether the key may need a value snapshot for comparison (see {@link #keyComponent(Object)})
     * @throws NullPointerException if {@code type} is {@code null}
     */
    @Internal
    public static boolean hasIdentityKeyType(final Class<?> type) {
        return type.isAssignableFrom(StringBuilder.class) || type.isAssignableFrom(StringBuffer.class) || type.isAssignableFrom(AtomicInteger.class)
                || type.isAssignableFrom(AtomicLong.class) || type.isAssignableFrom(AtomicBoolean.class) || AtomicInteger.class.isAssignableFrom(type)
                || AtomicLong.class.isAssignableFrom(type) || AtomicBoolean.class.isAssignableFrom(type);
    }

    /**
     * Recognizes scalar JDBC types that also expose bean properties. Both DAO creation and ID batch
     * validation must allow these when the entity actually declares the corresponding scalar.
     *
     * @param type the declared ID type; may be {@code null}
     * @return whether this type (a {@link Calendar} or {@link AtomicBoolean}, or a subclass) has a scalar binding despite
     *         its bean accessors; {@code false} for {@code null}
     */
    @Internal
    public static boolean isScalarIdWithAccessors(final Class<?> type) {
        return type != null && (Calendar.class.isAssignableFrom(type) || AtomicBoolean.class.isAssignableFrom(type));
    }

    /**
     * Returns the value used to compare a scalar key component. The original object is still required for JDBC binding.
     *
     * @param value the component, possibly {@code null}
     * @return an immutable snapshot for text builders and atomic scalars, otherwise the original component
     */
    @Internal
    public static Object keyComponent(final Object value) {
        // A fresh object returned by a JDBC reader never equals the caller's builder or atomic wrapper.
        // Comparing those objects directly lost batch matches even for the same exact database value.
        if (value instanceof StringBuilder || value instanceof StringBuffer) {
            return value.toString();
        } else if (value instanceof final AtomicInteger number) {
            return number.get();
        } else if (value instanceof final AtomicLong number) {
            return number.get();
        } else if (value instanceof final AtomicBoolean flag) {
            return flag.get();
        }
        return value;
    }

    /**
     * Checks unresolved keys from one batch in encounter order. A database collation or a
     * driver's timestamp precision can make another key match a row that already has an exact match.
     * An empty result rules out a whole range. Split only ranges with a hit, so a batch of
     * new keys takes one query, and a single hidden match takes logarithmically many queries.
     *
     * @param <K> the key or input type
     * @param keys the distinct inputs to check, within the original query size limit; a single input goes straight to
     *        {@code verifyOne}, and an empty list runs no lookup
     * @param hasMatch tests whether a group of two or more inputs selects any row
     * @param verifyOne runs the individual lookup for a possible match, which can still be absent
     * @throws SQLException if either lookup fails
     */
    @Internal
    public static <K> void verifyMissingKeys(final List<K> keys, final Throwables.Predicate<List<K>, SQLException> hasMatch,
            final Throwables.Consumer<K, SQLException> verifyOne) throws SQLException {
        if (keys.size() == 1) {
            verifyOne.accept(keys.getFirst());
        } else if (!keys.isEmpty() && hasMatch.test(keys)) {
            // A row can satisfy a predicate in both halves. A hit on the left does not rule out the right.
            final int middle = keys.size() / 2;
            verifyMissingKeys(keys.subList(0, middle), hasMatch, verifyOne);
            verifyMissingKeys(keys.subList(middle, keys.size()), hasMatch, verifyOne);
        }
    }

    /**
     * Determines whether a key can match a row even when its comparison hint differs.
     * Collations can ignore characters, a driver can round or truncate fractional seconds,
     * fixed-length binary columns can right-pad bytes, and custom/domain scalar types (such as
     * {@link java.net.URI}) can bind to text or normalized columns whose SQL equality differs from
     * local Java equality. Retain the full precision in the hint and check unresolved predicates in
     * SQL. Only exact scalar types ({@link #mayHaveKeyAliases(Class)} is {@code false}), exact
     * {@link BigDecimal} (canonicalized by {@code stripTrailingZeros()}), and floating-point signed
     * zero ({@code float}/{@code double}) are fully covered by local hints.
     *
     * @param type the declared key component type, or {@code null} if unknown
     * @return whether an unmatched key can need a further SQL lookup; {@code true} for {@code null}
     */
    @Internal
    public static boolean mayMatchOutsideHint(final Class<?> type) {
        return mayHaveKeyAliases(type) && type != BigDecimal.class && type != float.class && type != Float.class && type != double.class
                && type != Double.class;
    }

    /**
     * Whether the database can compare distinct Java keys of this declared type as equal.
     * For example, the default enum mapping binds names, so a case-insensitive column can
     * match two different constants even when the enum does not implement {@link CharSequence}.
     *
     * @param type the declared key component type, or {@code null} if unknown
     * @return whether this component can need verification against the database; {@code true} for {@code null}
     */
    @Internal
    public static boolean mayHaveKeyAliases(final Class<?> type) {
        // WHY: default to true for custom/unknown scalar types, binary arrays (e.g. fixed-length
        // BINARY right-padding), and BigDecimal subclasses; only standard exact scalar types with
        // one-to-one SQL representations can safely skip database verification.
        if (type == null) {
            return true;
        }

        return !(type == boolean.class || type == Boolean.class || type == byte.class || type == Byte.class || type == short.class || type == Short.class
                || type == int.class || type == Integer.class || type == long.class || type == Long.class || type == BigInteger.class || type == UUID.class
                || type == LocalDate.class || type == AtomicInteger.class || type == AtomicLong.class || type == AtomicBoolean.class);
    }

    /**
     * Whether the database can compare distinct Java keys of this property as equal.
     * Unlike {@link #mayHaveKeyAliases(Class)}, this also reads the property's persistence type: an enum
     * property mapped by ordinal or code (for example {@code @Type(enumerated = EnumType.ORDINAL)}) binds a
     * distinct integer for each constant, so two constants can never select the same row.
     *
     * @param property the key property, possibly {@code null}
     * @return whether this component can need verification against the database
     */
    @Internal
    public static boolean mayHaveKeyAliasesFor(final PropInfo property) {
        // WHY: the declared class alone treats every enum as text-bound, because the default name
        // binding can meet a case-insensitive column. An ordinal or code binding paid the same
        // extra verification queries although SQL integer equality cannot alias two constants.
        if (property == null) {
            return true;
        }
        if (bindsDistinctIntegers(property)) {
            return false;
        }
        // A custom @Type on a scalar class can bind text, rounded values, or normalized encodings.
        if (property.dbType != N.typeOf(property.clazz)) {
            return true;
        }
        return mayHaveKeyAliases(property.clazz);
    }

    /**
     * Same as {@link #mayMatchOutsideHint(Class)}, but an enum property bound by ordinal or code is
     * an exact key (see {@link #mayHaveKeyAliasesFor(PropInfo)}).
     *
     * @param property the key property, possibly {@code null}
     * @return whether an unmatched key can need a further SQL lookup
     */
    @Internal
    public static boolean mayMatchOutsideHintFor(final PropInfo property) {
        if (property == null) {
            return true;
        }
        if (bindsDistinctIntegers(property)) {
            return false;
        }
        if (property.dbType != N.typeOf(property.clazz)) {
            return true;
        }
        return mayMatchOutsideHint(property.clazz);
    }

    static boolean mayHaveKeyAliases(final BeanInfo bean, final List<String> properties) {
        for (final String name : properties) {
            if (mayHaveKeyAliasesFor(bean.getPropInfo(name))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the property's persistence type binds every enum constant as a different integer.
     * The configured ordinal or code representation is not enough: a JSON value accessor on the enum
     * takes precedence and can bind text. Bind each constant to a recording statement to see what
     * the DAO actually sends. The answer depends only on the enum class and its representation,
     * because the enum type handler is final and reads the accessor from the enum's annotations.
     */
    private static boolean bindsDistinctIntegers(final PropInfo property) {
        if (!(property.dbType instanceof final com.landawn.abacus.type.EnumType<?> enumType)
                || enumType.enumerated() == com.landawn.abacus.util.EnumType.NAME) {
            return false;
        }

        final AtomicReferenceArray<Boolean> answers = INTEGER_ENUM_BINDINGS.get(enumType.javaType());
        final int slot = enumType.enumerated() == com.landawn.abacus.util.EnumType.ORDINAL ? 0 : 1;
        Boolean answer = answers.get(slot);
        if (answer == null) {
            // Concurrent callers can probe twice. They compute the same answer.
            answer = probeDistinctIntegers(enumType);
            answers.set(slot, answer);
        }
        return answer;
    }

    private static boolean probeDistinctIntegers(final com.landawn.abacus.type.EnumType<?> enumType) {
        final Object[] constants = enumType.javaType().getEnumConstants();
        if (N.isEmpty(constants)) {
            return false;
        }

        final List<Object> bound = new ArrayList<>(1);
        final PreparedStatement recorder = (PreparedStatement) Proxy.newProxyInstance(DaoUtil.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class }, (proxy, method, args) -> {
                    final String name = method.getName();
                    if (args != null && args.length == 2
                            && (name.equals("setInt") || name.equals("setLong") || name.equals("setShort") || name.equals("setByte"))) {
                        bound.add(((Number) args[1]).longValue());
                    } else {
                        bound.add(method);
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    } else if (method.getReturnType() == int.class) {
                        return 0;
                    } else if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    return null;
                });

        @SuppressWarnings("unchecked")
        final Type<Object> type = (Type<Object>) (Type<?>) enumType;
        final Set<Long> values = N.newHashSet(constants.length);
        for (final Object constant : constants) {
            bound.clear();
            try {
                type.set(recorder, 1, constant);
            } catch (final SQLException | RuntimeException e) {
                // Unknown binding: keep the conservative text rule.
                return false;
            }
            if (bound.size() != 1 || !(bound.getFirst() instanceof final Long value) || !values.add(value)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Selects, from the keys of a lookup index, one comparison hint function to apply to all stored and requested keys
     * of that lookup. Primary-strength collations can equate Y with Ü or Ű in Swedish, aa with å in Danish
     * and Norwegian, and æ with ä in Danish. Accent folding alone hides such collisions
     * when both spellings have exact hits. Broaden these hints only for batches containing
     * the affected letters, so ordinary U and Y keys can still share one batch lookup.
     *
     * @param keys the keys in the lookup index; must not be {@code null}
     * @param composite whether each key contains several components
     * @return a function for grouping candidate matches ({@link #normalizedMatchCandidate(Object)} when no key contains an
     *         affected letter). The original SQL predicate still decides equality
     */
    @Internal
    public static Function<Object, Object> matchHintForBatch(final Collection<?> keys, final boolean composite) {
        final TextVariants variants = new TextVariants();
        for (final Object key : keys) {
            if (key instanceof final IdValuesKey id) {
                variants.includeAll(id.comparison);
            } else if (!composite) {
                variants.include(key);
            } else if (key instanceof final EntityId id) {
                for (final String name : id.keySet()) {
                    variants.include(id.get(name));
                }
            } else if (key instanceof final Wrapper<?> wrapper && wrapper.value() instanceof final Object[] values) {
                variants.includeAll(values);
            } else if (key instanceof final Tuple<?> tuple) {
                variants.includeAll(tuple.toArray());
            } else if (key instanceof final List<?> values) {
                values.forEach(variants::include);
            }
        }
        return variants.foldY || variants.foldAa || variants.foldAe ? variants::hint : DaoUtil::normalizedMatchCandidate;
    }

    private static final class TextVariants {
        private boolean foldY;
        private boolean foldAa;
        private boolean foldAe;

        void includeAll(final Object[] values) {
            for (final Object value : values) {
                include(value);
            }
        }

        void include(final Object value) {
            if (value instanceof final Character ch) {
                include(ch.charValue());
            } else {
                final CharSequence text = value instanceof final Enum<?> constant ? constant.name()
                        : value instanceof final String str ? str
                                : value instanceof StringBuilder || value instanceof StringBuffer ? (CharSequence) value : null;
                if (text != null) {
                    for (int i = 0; i < text.length(); i++) {
                        include(text.charAt(i));
                    }
                }
            }
        }

        private void include(final char ch) {
            switch (ch) {
                case 'Ü', 'ü', 'Ű', 'ű', '\u030b' -> foldY = true;
                case 'Å', 'å', 'Ǻ', 'ǻ', '\u212b', '\u030a' -> foldAa = true;
                case 'Ä', 'ä' -> foldAe = true;
                case '\u0308' -> foldY = foldAe = true; // Combining diaeresis, as in U + ¨ or A + ¨.
                default -> {
                    // Other characters require no additional folding.
                }
            }
        }

        Object hint(final Object value) {
            final Object hint = normalizedMatchCandidate(value);
            if (!(hint instanceof final TextCandidate candidate)) {
                return hint;
            }

            final String text = foldY ? candidate.folded().replace('y', 'u') : candidate.folded();
            if (!foldAa && !foldAe) {
                return text;
            }

            // Fold entire runs so embedded and overlapping pairs (aaa vs åa) agree.
            // Avoid a copy for the other components of the batch.
            StringBuilder result = null;
            boolean afterA = false;
            for (int i = 0; i < text.length(); i++) {
                final char ch = text.charAt(i);
                if (afterA && ((foldAa && ch == 'a') || (foldAe && ch == 'e'))) {
                    if (result == null) {
                        result = new StringBuilder(text.length()).append(text, 0, i);
                    }
                } else {
                    if (result != null) {
                        result.append(ch);
                    }
                    afterA = ch == 'a';
                }
            }
            return result == null ? text : result.toString();
        }
    }

    // Refresh extracts a composite EntityId. Upsert captures the same components in a compact
    // array. Compare the values in declared order, retaining content equality for binary keys.
    static Object normalizedMatchKey(final Object key, final List<String> properties, final Function<Object, Object> hint) {
        if (properties.size() == 1) {
            return hint.apply(matchValue(key, 0));
        }

        final Object[] values = new Object[properties.size()];
        for (int i = 0; i < values.length; i++) {
            final Object value = key instanceof final EntityId id ? id.get(properties.get(i)) : matchValue(key, i);
            values[i] = hint.apply(value);
        }
        return Arrays.asList(values);
    }

    /**
     * Groups possible aliases for SQL verification. Text hints include compatibility forms, common
     * Latin variants (including Finnish V/W and Lithuanian I/Y), decimal digits from different
     * scripts and equivalent kana spellings. These values must never replace the actual bind
     * parameters or decide a match by themselves. For example, a binary collation distinguishes
     * {@code O} from {@code Ø}, and a custom type may persist the offset as well as the instant.
     *
     * @param value one key component, possibly {@code null}
     * @return a comparison hint for common SQL conversions and collations
     */
    @Internal
    public static Object normalizedMatchCandidate(final Object value) {
        final Object component = keyComponent(value);
        if (component != value) {
            return normalizedMatchCandidate(component);
        }
        if (value instanceof final String text) {
            return new TextCandidate(text);
        } else if (value instanceof final Character ch) {
            return new TextCandidate(ch.toString());
        } else if (value instanceof final Enum<?> constant) {
            // An overridden toString() can differ from the stored name. Keep the original
            // binding for SQL verification because a property may instead use ordinals.
            return new TextCandidate(constant.name());
        } else if (value instanceof final BigDecimal decimal) {
            return decimal.stripTrailingZeros();
        } else if (value instanceof final Instant instant) {
            return timestampCandidate(instant);
        } else if (value instanceof final OffsetDateTime time) {
            return timestampCandidate(time.toInstant());
        } else if (value instanceof final OffsetTime time) {
            // TIME WITH TIME ZONE can compare by UTC clock time. The database still decides
            // whether a change of day across the offset boundary matters.
            return time.withOffsetSameInstant(ZoneOffset.UTC).toLocalTime();
        } else if (value instanceof final ZonedDateTime time) {
            return timestampCandidate(time.toInstant());
        } else if (value instanceof final Calendar calendar) {
            return timestampCandidate(calendar.toInstant());
        } else if (value instanceof final Date date) {
            return date.toLocalDate();
        } else if (value instanceof final Time time) {
            return time.toLocalTime();
        } else if (value instanceof final java.util.Date date) {
            // Timestamp.toInstant preserves the nanoseconds that Date.getTime would discard.
            return timestampCandidate(date.toInstant());
        } else if (value instanceof final Double number && number == 0d) {
            return 0d;
        } else if (value instanceof final Float number && number == 0f) {
            return 0f;
        }
        return valueKey(value);
    }

    private static Object timestampCandidate(final Instant instant) {
        // setTimestamp can send the same local TIMESTAMP for both occurrences of a repeated hour.
        // Only the SQL predicate can say whether the column distinguishes the two instants.
        // Custom bindings can also accept instants outside the range of LocalDateTime.
        final long seconds = instant.getEpochSecond();
        return seconds < Long.MIN_VALUE / 1_000 || seconds > Long.MAX_VALUE / 1_000 ? instant : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    /**
     * Captures the values used to match rows in batch reads and upserts. An array of components is
     * smaller than an EntityId and its map per row. A non-array scalar can serve as its own comparison key.
     */
    static Object matchKey(final Object entity, final PropInfo[] properties) {
        if (properties.length == 1) {
            return valueKey(properties[0].getPropValue(entity));
        }

        final Object[] values = new Object[properties.length];
        for (int i = 0; i < properties.length; i++) {
            values[i] = properties[i].getPropValue(entity);
        }
        return new IdValuesKey(values, properties);
    }

    /**
     * Returns an equality-only row ID key matching {@link #mappedIdKey(Object[])} for cross-batch
     * deduplication in {@code batchGet}, regardless of whether a batch ran with or without {@code BatchProjection}.
     */
    static Object rowIdKey(final Object entity, final PropInfo[] properties) {
        if (properties.length == 1) {
            final Object component = keyComponent(properties[0].getPropValue(entity));
            if (component != null && component.getClass().isArray()) {
                final Object[] wrapped = new Object[] { component };
                return new IdValuesKey(wrapped, null, wrapped);
            }
            return component;
        }

        final Object[] values = new Object[properties.length];
        for (int i = 0; i < properties.length; i++) {
            values[i] = keyComponent(properties[i].getPropValue(entity));
        }
        return new IdValuesKey(values, null, values);
    }

    // All rows in this lookup use the same entity mapping. Reuse the mapper's captured components
    // directly, including a null scalar ID, instead of wrapping each ID in another array.
    static Object mappedIdKey(final Object[] values) {
        // BatchProjection has already normalized every component for comparison.
        return values.length == 1 && (values[0] == null || !values[0].getClass().isArray()) ? values[0] : new IdValuesKey(values, null, values);
    }

    /** Returns the original JDBC value, including a scalar array wrapped by {@link #valueKey(Object)}. */
    static Object matchValue(final Object key, final int index) {
        return key instanceof final IdValuesKey captured ? captured.values[index] : key;
    }

    /**
     * Leaves a null value unwrapped so the builder renders IS NULL. Binding a typed null to
     * an equality predicate would never match an existing row.
     */
    static Condition typedEqual(final String propName, final Object value, final PropInfo propInfo) {
        return Filters.eq(propName, value == null || propInfo == null ? value : TypedParameter.of(value, propInfo));
    }

    /**
     * Returns whether the specified DAO interface supports DAO result caching.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} extends {@link NonUpdateDao} or {@link ReadOnlyDao}
     *         (and therefore cannot perform update/delete operations that would invalidate cached rows);
     *         otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isCacheable(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return NonUpdateDao.class.isAssignableFrom(daoInterface) || ReadOnlyDao.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns whether the specified DAO interface exposes readable CRUD operations.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} exposes readable CRUD operations (such as {@link CrudDao} or {@link ReadOnlyCrudDao}); otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isCrudReadOps(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return CrudReadOps.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns the {@code idExtractor()} declared by the given DAO when it is a CRUD-insert-capable DAO
     * (any {@code CrudInsertOps} variant, including {@link CrudDao} and {@link NonUpdateCrudDao}), otherwise {@code null}.
     *
     * @param dao the DAO instance to inspect; may be {@code null}.
     * @return the DAO's declared id extractor, or {@code null} if {@code dao} is {@code null}, is not CRUD-insert-capable,
     *         or declares none.
     */
    public static Jdbc.BiRowMapper<?> getDeclaredIdExtractor(final DaoBase<?, ?> dao) {
        return dao instanceof final CrudInsertOps<?, ?, ?> inserts ? inserts.idExtractor() : null;
    }

    /**
     * Returns whether the specified DAO interface exposes readable CRUD join-entity helper operations.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} exposes readable CRUD join-entity operations (such as {@link CrudJoinEntityHelper} or {@link ReadOnlyCrudJoinEntityHelper}); otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isCrudJoinEntityReadOps(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return CrudJoinEntityReadOps.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns whether the specified DAO interface exposes readable join-entity helper operations.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} exposes readable join-entity operations (such as {@link JoinEntityHelper} or {@link ReadOnlyJoinEntityHelper}); otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isJoinEntityReadOps(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return JoinEntityReadOps.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns whether the specified DAO interface exposes join-entity delete helper operations.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} exposes join-entity delete operations (such as {@link JoinEntityHelper}); otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isJoinEntityDeleteOps(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return JoinEntityDeleteOps.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns whether the specified DAO interface exposes unchecked readable operations.
     *
     * @param daoInterface the DAO interface to inspect.
     * @return {@code true} if {@code daoInterface} exposes unchecked read operations (such as {@link UncheckedDao} or {@link UncheckedReadOnlyDao}); otherwise {@code false}.
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}
     */
    public static boolean isUncheckedReadOps(final Class<?> daoInterface) throws IllegalArgumentException {
        N.checkArgNotNull(daoInterface, cs.daoInterface);

        return UncheckedReadOps.class.isAssignableFrom(daoInterface);
    }

    /**
     * Returns whether methods declared by the specified class are handled as base DAO operations.
     *
     * @param declaringClass the declaring class of a DAO method.
     * @return {@code true} if methods declared by {@code declaringClass} are base DAO operations; otherwise {@code false}.
     * @throws IllegalArgumentException if {@code declaringClass} is {@code null}
     */
    public static boolean isDaoOperationDeclaringClass(final Class<?> declaringClass) throws IllegalArgumentException {
        N.checkArgNotNull(declaringClass, cs.declaringClass);

        return declaringClass.equals(Dao.class) || declaringClass.equals(UncheckedDao.class) || declaringClass.equals(ReadOps.class)
                || declaringClass.equals(InsertOps.class) || declaringClass.equals(UpdateOps.class) || declaringClass.equals(DeleteOps.class)
                || declaringClass.equals(UncheckedReadOps.class) || declaringClass.equals(UncheckedInsertOps.class)
                || declaringClass.equals(UncheckedUpdateOps.class) || declaringClass.equals(UncheckedDeleteOps.class) || declaringClass.equals(DaoBase.class)
                || declaringClass.equals(UncheckedDaoBase.class);
    }

    /**
     * Returns whether methods declared by the specified class are handled as CRUD DAO operations.
     *
     * @param declaringClass the declaring class of a DAO method.
     * @return {@code true} if methods declared by {@code declaringClass} are CRUD DAO operations; otherwise {@code false}.
     * @throws IllegalArgumentException if {@code declaringClass} is {@code null}
     */
    public static boolean isCrudDaoOperationDeclaringClass(final Class<?> declaringClass) throws IllegalArgumentException {
        N.checkArgNotNull(declaringClass, cs.declaringClass);

        return declaringClass.equals(CrudDao.class) || declaringClass.equals(UncheckedCrudDao.class) || declaringClass.equals(CrudReadOps.class)
                || declaringClass.equals(CrudInsertOps.class) || declaringClass.equals(CrudUpdateOps.class) || declaringClass.equals(CrudDeleteOps.class)
                || declaringClass.equals(UncheckedCrudReadOps.class) || declaringClass.equals(UncheckedCrudInsertOps.class)
                || declaringClass.equals(UncheckedCrudUpdateOps.class) || declaringClass.equals(UncheckedCrudDeleteOps.class);
    }

    /**
     * Returns whether methods declared by the specified class are handled as join-entity helper operations.
     *
     * @param declaringClass the declaring class of a DAO method.
     * @return {@code true} if methods declared by {@code declaringClass} are join-entity helper operations; otherwise {@code false}.
     * @throws IllegalArgumentException if {@code declaringClass} is {@code null}
     */
    public static boolean isJoinEntityHelperDeclaringClass(final Class<?> declaringClass) throws IllegalArgumentException {
        N.checkArgNotNull(declaringClass, cs.declaringClass);

        return declaringClass.equals(JoinEntityBase.class) || declaringClass.equals(JoinEntityReadOps.class) || declaringClass.equals(JoinEntityDeleteOps.class)
                || declaringClass.equals(CrudJoinEntityReadOps.class) || declaringClass.equals(UncheckedJoinEntityReadOps.class)
                || declaringClass.equals(UncheckedJoinEntityDeleteOps.class) || declaringClass.equals(UncheckedCrudJoinEntityReadOps.class)
                || declaringClass.equals(JoinEntityHelper.class) || declaringClass.equals(UncheckedJoinEntityHelper.class)
                || declaringClass.equals(CrudJoinEntityHelper.class) || declaringClass.equals(UncheckedCrudJoinEntityHelper.class)
                || declaringClass.equals(ReadOnlyJoinEntityHelper.class) || declaringClass.equals(UncheckedReadOnlyJoinEntityHelper.class)
                || declaringClass.equals(ReadOnlyCrudJoinEntityHelper.class) || declaringClass.equals(UncheckedReadOnlyCrudJoinEntityHelper.class);
    }

    /**
     * Generates a new ID for entity insertion by delegating to the DAO's {@code generateId()} method.
     * <p>
     * The default {@code generateId()} implementation throws {@link UnsupportedOperationException};
     * a value is only produced when the DAO overrides it with a client-side ID generation strategy
     * (for example a UUID or sequence). ID generation is normally handled by the database, so this
     * path is rarely used.
     * </p>
     *
     * @param dao the DAO used to generate the identifier; must support CRUD insert operations (such as {@link CrudDao} or {@link NonUpdateCrudDao}).
     * @return the generated identifier.
     * @throws IllegalArgumentException if {@code dao} is {@code null}
     * @throws ClassCastException if {@code dao} does not support CRUD insert operations.
     * @throws UnsupportedOperationException if {@code dao} does not override {@code generateId()}.
     * @throws UncheckedSQLException if {@code dao} is an unchecked CRUD DAO (such as {@link UncheckedCrudDao}) and its overriding ID generator throws {@link UncheckedSQLException}.
     * @throws SQLException if the DAO's overriding ID generator fails while accessing the database.
     */
    @SuppressWarnings({ "rawtypes", "deprecation" })
    public static Object generateId(final DaoBase dao) throws IllegalArgumentException, ClassCastException, UnsupportedOperationException, SQLException {
        N.checkArgNotNull(dao, cs.dao);

        return ((CrudInsertOps) dao).generateId();
    }

    /**
     * Extracts the ID value(s) from an entity instance.
     * <p>
     * If the entity has a single ID property, returns the value directly.
     * If the entity has a composite ID (multiple ID properties), returns a {@link Seid} instance
     * containing all ID property values.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Single ID property
     * User user = new User();
     * user.setId(123L);
     * List<String> idPropNames = Arrays.asList("id");
     * Long id = DaoUtil.extractId(user, idPropNames, userBeanInfo);
     * // id = 123L
     *
     * // Composite ID (multiple properties)
     * OrderLine orderLine = new OrderLine();
     * orderLine.setOrderId(100);
     * orderLine.setLineNumber(5);
     * List<String> compositeIdPropNames = Arrays.asList("orderId", "lineNumber");
     * Seid compositeId = DaoUtil.extractId(orderLine, compositeIdPropNames, orderLineBeanInfo);
     * // compositeId contains both orderId=100 and lineNumber=5
     * }</pre>
     *
     * @param <T> the entity type
     * @param <ID> the ID type of the entity
     * @param entity the entity instance from which to extract the ID. Must not be {@code null}.
     * @param idPropNameList the list of ID property names. Must not be {@code null} or empty.
     * @param entityInfo the bean information for the entity class. Must not be {@code null}.
     * @return the extracted ID value (simple value for single ID, possibly {@code null}; a new {@link Seid} for a
     *         composite ID, which holds {@code null} for a {@code null} component)
     * @throws IllegalArgumentException if an argument is null or the ID property list is empty or contains an unknown name
     */
    static <T, ID> ID extractId(final T entity, final List<String> idPropNameList, final BeanInfo entityInfo) throws IllegalArgumentException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotEmpty(idPropNameList, cs.idPropNameList);
        N.checkArgNotNull(entityInfo, cs.entityInfo);

        if (idPropNameList.size() == 1) {
            return idProperty(idPropNameList.get(0), entityInfo).getPropValue(entity);
        }

        return compositeId(entity, entityInfo, idProperties(idPropNameList, entityInfo));
    }

    /**
     * Creates a function that extracts ID value(s) from entity instances.
     * <p>
     * This method returns a reusable function that can extract IDs from multiple entities.
     * For single ID properties, it returns the value directly. For composite IDs, it returns
     * a {@link Seid} instance containing all ID property values.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create an ID extractor for single ID
     * List<String> idPropNames = Arrays.asList("id");
     * Function<User, Long> idExtractor = DaoUtil.createIdExtractor(idPropNames, userBeanInfo);
     *
     * // Use the extractor on multiple entities
     * List<User> users = Arrays.asList(user1, user2, user3);
     * List<Long> ids = users.stream().map(idExtractor).toList();
     *
     * // Create an extractor for composite ID
     * List<String> compositeIdPropNames = Arrays.asList("orderId", "lineNumber");
     * Function<OrderLine, Seid> compositeIdExtractor = DaoUtil.createIdExtractor(compositeIdPropNames, orderLineBeanInfo);
     * Seid id = compositeIdExtractor.apply(orderLine);
     * }</pre>
     *
     * @param <T> the entity type
     * @param <ID> the ID type of the entity
     * @param idPropNameList the list of ID property names. Must not be {@code null} or empty. The names are resolved
     *        once, when the function is created.
     * @param entityInfo the bean information for the entity class. Must not be {@code null}.
     * @return a function that extracts ID values from entities (a new {@link Seid} per call for a composite ID)
     * @throws IllegalArgumentException if an argument is null or the ID property list is empty or contains an unknown name
     */
    static <T, ID> Function<T, ID> createIdExtractor(final List<String> idPropNameList, final BeanInfo entityInfo) throws IllegalArgumentException {
        N.checkArgNotEmpty(idPropNameList, cs.idPropNameList);
        N.checkArgNotNull(entityInfo, cs.entityInfo);

        if (idPropNameList.size() == 1) {
            return idProperty(idPropNameList.get(0), entityInfo)::getPropValue;
        }

        final PropInfo[] properties = idProperties(idPropNameList, entityInfo);
        return entity -> compositeId(entity, entityInfo, properties);
    }

    private static PropInfo idProperty(final String name, final BeanInfo info) {
        final PropInfo property = Strings.isBlank(name) ? null : info.getPropInfo(name);

        if (property == null) {
            throw new IllegalArgumentException("Id property '" + name + "' is not readable from " + info.clazz.getName());
        }

        return property;
    }

    static PropInfo[] idProperties(final List<String> names, final BeanInfo info) {
        final PropInfo[] properties = new PropInfo[names.size()];
        int index = 0;
        for (final String name : names) {
            properties[index++] = idProperty(name, info);
        }

        return properties;
    }

    @SuppressWarnings({ "deprecation", "unchecked" })
    private static <ID> ID compositeId(final Object entity, final BeanInfo info, final PropInfo[] properties) {
        final Seid id = Seid.of(info.simpleClassName);

        for (final PropInfo property : properties) {
            id.set(property.name, property.getPropValue(entity));
        }

        return (ID) id;
    }

    /**
     * Compares declared ID values by content, including binary keys. Different bean and record classes
     * can describe the same key when they share the same conversions for every declared component.
     *
     * @param values ID property values in declaration order
     * @param bindings properties used to bind the values, or {@code null} for untyped values and equality-only keys
     * @param comparison snapshots for comparison, sharing the values array when all components already compare by value
     */
    private record IdValuesKey(Object[] values, PropInfo[] bindings, Object[] comparison) {
        private IdValuesKey(final Object[] values, final PropInfo[] bindings) {
            this(values, bindings, comparisonValues(values));
        }

        private static Object[] comparisonValues(final Object[] values) {
            Object[] comparison = values;
            for (int i = 0; i < values.length; i++) {
                final Object component = keyComponent(values[i]);
                if (component != values[i]) {
                    if (comparison == values) {
                        comparison = values.clone();
                    }
                    comparison[i] = component;
                }
            }
            return comparison;
        }

        boolean isComplete() {
            for (final Object value : values) {
                if (value == null) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public boolean equals(final Object obj) {
            if (!(obj instanceof final IdValuesKey other) || !Arrays.deepEquals(comparison, other.comparison)) {
                return false;
            }

            if (bindings == other.bindings) {
                return true;
            }
            if (bindings == null || other.bindings == null) {
                return false;
            }

            // Equal enum constants, for example, can represent a name in one key and an ordinal in another.
            for (int i = 0; i < bindings.length; i++) {
                if (bindings[i].dbType != other.bindings[i].dbType) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public int hashCode() {
            return Arrays.deepHashCode(comparison);
        }

        @Override
        public String toString() {
            return Arrays.deepToString(values);
        }
    }

    /**
     * Returns a hash key that compares arrays, text builders and atomic scalar values by content.
     * An extracted composite ID already compares arrays by content. Copy it only if a scalar needs a snapshot.
     *
     * @param value the key value; may be {@code null}
     * @return a key with content-based {@code equals}/{@code hashCode} for {@code value}
     */
    @SuppressWarnings("deprecation")
    static Object valueKey(final Object value) {
        if (value instanceof final Seid id) {
            Seid result = id;
            for (final String name : id.keySet()) {
                final Object original = id.get(name);
                final Object component = keyComponent(original);
                if (original != component) {
                    if (result == id) {
                        result = id.copy();
                    }
                    result.set(name, component);
                }
            }
            return result;
        }
        if (value != null && value.getClass().isArray()) {
            return new IdValuesKey(new Object[] { value }, null);
        }
        final Object component = keyComponent(value);
        return component == value ? value : new IdValuesKey(new Object[] { value }, null, new Object[] { component });
    }

    /**
     * IDs validated and de-duplicated before splitting a lookup into queries. Each condition is built on demand,
     * so the number of live SQL parameters and predicates is bounded by the requested batch size.
     */
    sealed interface LookupIds {
        int size();

        Condition condition(int fromIndex, int toIndex);
    }

    private record ScalarIds(List<Object> ids, String name, BeanInfo entityInfo) implements LookupIds {
        @Override
        public int size() {
            return ids.size();
        }

        @Override
        public Condition condition(final int fromIndex, final int toIndex) {
            return singlePropValuesToCondition(name, ids.subList(fromIndex, toIndex), entityInfo);
        }
    }

    private record CompositeIds(List<IdValuesKey> keys, List<String> names) implements LookupIds {
        @Override
        public int size() {
            return keys.size();
        }

        @Override
        public Condition condition(final int fromIndex, final int toIndex) {
            final Condition[] alternatives = new Condition[toIndex - fromIndex];
            // Filters.and copies its operands. Reuse the scratch array for every composite key in this batch.
            final Condition[] parts = new Condition[names.size()];

            for (int i = fromIndex; i < toIndex; i++) {
                final IdValuesKey key = keys.get(i);

                for (int j = 0; j < parts.length; j++) {
                    final Object value = key.values[j];
                    final PropInfo binding = key.bindings == null ? null : key.bindings[j];
                    parts[j] = Filters.eq(names.get(j), binding == null ? value : TypedParameter.of(value, binding));
                }

                alternatives[i - fromIndex] = Filters.and(parts);
            }

            return Filters.or(alternatives);
        }
    }

    /**
     * Validates every ID, including duplicates, before the first query. A scalar null matches via IS NULL.
     * A missing or null composite component cannot match the equality predicate used by single-row lookups.
     * Only complete keys count toward a batch's size and duplicate-row limit.
     *
     * @param ids the nonempty input in encounter order
     * @param names the entity's declared ID properties in binding order
     * @param entityInfo the entity mapping, or {@code null} to use unwrapped values
     * @return the distinct, matchable keys for {@code batchGet} and {@code count}
     * @throws IllegalArgumentException if the IDs have incompatible shapes or lack required bean properties
     */
    static LookupIds distinctIds(final Collection<?> ids, final List<String> names, final BeanInfo entityInfo) {
        N.checkArgNotEmpty(ids, cs.ids);
        N.checkArgNotEmpty(names, cs.idPropNameList);

        if (names.size() == 1) {
            return distinctScalarIds(ids, names.get(0), entityInfo);
        }

        return distinctCompositeIds(ids, names, entityInfo);
    }

    private static ScalarIds distinctScalarIds(final Collection<?> ids, final String name, final BeanInfo entityInfo) {
        final List<Object> distinct = new ArrayList<>(ids.size());
        final Set<Object> seen = N.newHashSet(ids.size());
        Class<?> checkedClass = null;

        for (final Object id : ids) {
            if (id != null && id.getClass() != checkedClass) {
                // Concrete calendars and atomic booleans have bean accessors. A scalar mapping
                // still needs values of the declared type, never arbitrary beans in the same batch.
                final PropInfo mapped = isScalarIdWithAccessors(id.getClass()) && entityInfo != null ? entityInfo.getPropInfo(name) : null;
                if (id instanceof EntityId || id instanceof Map
                        || (Beans.isBeanClass(id.getClass()) && (mapped == null || !isScalarIdWithAccessors(mapped.clazz) || !mapped.clazz.isInstance(id)))) {
                    throw new IllegalArgumentException("Input 'ids' cannot contain EntityIds, Maps or beans for a single id");
                }

                checkedClass = id.getClass();
            }

            if (seen.add(valueKey(id))) {
                distinct.add(id);
            }
        }

        return new ScalarIds(distinct, name, entityInfo);
    }

    private enum CompositeIdKind {
        ENTITY_ID, MAP, BEAN
    }

    private static CompositeIds distinctCompositeIds(final Collection<?> ids, final List<String> names, final BeanInfo entityInfo) {
        final List<IdValuesKey> distinct = new ArrayList<>(ids.size());
        final Set<IdValuesKey> seen = N.newHashSet(ids.size());
        Class<?> lastBeanClass = null;
        PropInfo[] properties = null;
        Map<Class<?>, PropInfo[]> byClass = null;
        CompositeIdKind kind = null;
        boolean hasNull = false;

        for (final Object id : ids) {
            if (id == null) {
                hasNull = true;
                continue;
            }

            if (kind == null) {
                kind = id instanceof EntityId ? CompositeIdKind.ENTITY_ID : id instanceof Map ? CompositeIdKind.MAP : CompositeIdKind.BEAN;
                if (kind != CompositeIdKind.BEAN && entityInfo != null) {
                    properties = idProperties(names, entityInfo);
                }
            }

            // Retain the exact values used for equality. A getter may compute its result or make a defensive copy,
            // and the caller's map can change while earlier batches are being queried.
            final Object[] values = new Object[names.size()];

            if (kind == CompositeIdKind.ENTITY_ID) {
                N.checkArgument(id instanceof EntityId, "All elements of 'ids' must be EntityIds, but found: %s", id.getClass());
                final EntityId entityId = (EntityId) id;
                N.checkArgument(!entityId.isEmpty(), "An element of 'ids' is an EntityId with no keys");

                for (int i = 0; i < values.length; i++) {
                    values[i] = entityId.get(names.get(i));
                }
            } else if (kind == CompositeIdKind.MAP) {
                N.checkArgument(id instanceof Map && !(id instanceof EntityId), "All non-null elements of 'ids' must be Maps, but found: %s", id.getClass());
                final Map<?, ?> map = (Map<?, ?>) id;

                for (int i = 0; i < values.length; i++) {
                    values[i] = map.get(names.get(i));
                }
            } else {
                final Class<?> cls = id.getClass();
                if (cls != lastBeanClass) {
                    N.checkArgument(!(id instanceof Map) && !(id instanceof EntityId) && Beans.isBeanClass(cls),
                            "All non-null elements of 'ids' must be beans or records, but found: %s", cls);
                    // As in getOrNull, an ID bean supplies its own binding types. The entity may expose the stored
                    // representation (e.g. int) while the ID declares an enum with an ordinal mapping.
                    if (lastBeanClass == null) {
                        properties = idProperties(names, ParserUtil.getBeanInfo(cls));
                    } else {
                        // Pay for a per-batch cache only if the collection mixes different ID classes.
                        if (byClass == null) {
                            byClass = new IdentityHashMap<>(2);
                            byClass.put(lastBeanClass, properties);
                        }

                        properties = byClass.computeIfAbsent(cls, type -> idProperties(names, ParserUtil.getBeanInfo(type)));
                    }
                    lastBeanClass = cls;
                }

                for (int i = 0; i < values.length; i++) {
                    values[i] = properties[i].getPropValue(id);
                }
            }

            final IdValuesKey key = new IdValuesKey(values, entityInfo == null ? null : properties);

            if (key.isComplete() && seen.add(key)) {
                distinct.add(key);
            }
        }

        N.checkArgument(kind != null, "All specified ids are null");
        N.checkArgument(kind != CompositeIdKind.ENTITY_ID || !hasNull, "An 'id' in a collection of EntityIds cannot be null");
        return new CompositeIds(distinct, names);
    }

    /**
     * Checks that {@code selectPropNames}, when not {@code null}, holds no {@code null}, empty or blank property name. A
     * {@code null} or empty collection (select all) is accepted.
     *
     * <p>WHY: called before the early returns of the batch lookups ({@code batchGet} with an empty {@code ids}, or with only
     * unmatchable composite ids), which run no query: the SQL builder rejected such a name only once a query was built, so
     * whether the documented {@code IllegalArgumentException} was thrown depended on the contents of {@code ids}.</p>
     *
     * @param selectPropNames the property names to select; may be {@code null}
     * @param argName the parameter name reported in the exception message
     * @throws IllegalArgumentException if an element is {@code null}, empty or blank
     */
    static void checkSelectPropNames(final Collection<String> selectPropNames, final String argName) throws IllegalArgumentException {
        if (selectPropNames != null) {
            for (final String propName : selectPropNames) {
                if (Strings.isBlank(propName)) {
                    throw new IllegalArgumentException("'" + argName + "' cannot contain a null, empty or blank property name: " + selectPropNames);
                }
            }
        }
    }

    /**
     * Checks the {@code joinSelectPropNames} of a join load: a {@code null} or empty collection (select all) is accepted,
     * while a {@code null}, empty or blank element is rejected.
     *
     * <p>WHY: such a name was rejected only by the SQL builder, once a join query was built, so a load with nothing to load
     * (no entities, or a {@code loadJoinEntitiesIfAbsent} whose property is already set on every entity) accepted it, and
     * whether the documented {@code IllegalArgumentException} was thrown depended on the data.</p>
     *
     * @param joinSelectPropNames the properties to select from the join entities; may be {@code null}
     * @throws IllegalArgumentException if an element is {@code null}, empty or blank
     */
    public static void checkJoinSelectPropNames(final Collection<String> joinSelectPropNames) throws IllegalArgumentException {
        checkSelectPropNames(joinSelectPropNames, "joinSelectPropNames");
    }

    // Validate the same projection used to add required join keys and fetch the parent. In
    // particular, clearing a restricted selection during routing would select every column.
    static List<String> snapshotSourceSelectPropNames(final Collection<String> sourceSelectPropNames) {
        final List<String> selection = snapshotArguments(sourceSelectPropNames);
        checkSelectPropNames(selection, cs.sourceSelectPropNames);
        return selection;
    }

    /**
     * Checks all source keys before a load changes the first association or a delete opens a transaction scope.
     * See {@link JoinInfo#checkJoinKeys(Object)} for the permitted values.
     *
     * <p>WHY: a disallowed {@code null}/default key was rejected only while the first DELETE was bound, inside the scope, so
     * this documented {@code IllegalArgumentException} marked the caller's transaction rollback-only, while the delete of a
     * single property of a single entity (which opens no scope) left it active.</p>
     *
     * @param dao the DAO that defines the joins
     * @param joinEntityPropNames the join property names, already checked to name join properties
     * @param entity the source entity; must not be {@code null}
     * @throws IllegalArgumentException if a source join key of {@code entity} is {@code null} or its type default and the DAO
     *                                  does not allow that
     */
    @SuppressWarnings("deprecation")
    static void checkJoinKeys(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames, final Object entity)
            throws IllegalArgumentException {
        final Map<String, JoinInfo> entityJoinInfo = getEntityJoinInfo(dao.targetDaoInterface(), dao.targetEntityClass(), dao.targetTableName());

        for (final String joinEntityPropName : joinEntityPropNames) {
            final JoinInfo joinInfo = entityJoinInfo.get(joinEntityPropName);

            // The load or delete operation rejects unknown names.
            if (joinInfo != null) {
                joinInfo.checkJoinKeys(entity);
            }
        }
    }

    /**
     * Checks the source join keys of every element of {@code entities}, as
     * {@link #checkJoinKeys(JoinEntityBase, Collection, Object)} does for one entity, in property order.
     *
     * @param dao the DAO that defines the joins
     * @param joinEntityPropNames the join property names, already checked to name join properties
     * @param entities the source entities, already checked to hold no {@code null} element
     * @throws IllegalArgumentException if a source join key of an element is {@code null} or its type default and the DAO does
     *                                  not allow that
     */
    @SuppressWarnings("deprecation")
    static void checkAllJoinKeys(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames, final Collection<?> entities)
            throws IllegalArgumentException {
        final Map<String, JoinInfo> entityJoinInfo = getEntityJoinInfo(dao.targetDaoInterface(), dao.targetEntityClass(), dao.targetTableName());

        for (final String joinEntityPropName : joinEntityPropNames) {
            final JoinInfo joinInfo = entityJoinInfo.get(joinEntityPropName);

            if (joinInfo != null) {
                joinInfo.checkAllJoinKeys(entities);
            }
        }
    }

    /**
     * Checks all keys needed by a multi-property conditional load before any query or task starts.
     * The same property can be missing on one entity and already loaded on another. The latter
     * does not need a valid key for that property, even if other properties still need loading.
     *
     * @param dao the DAO defining the joins
     * @param joinEntityPropNames the requested join properties
     * @param entities the entities to populate, already checked for null elements
     * @throws IllegalArgumentException if a missing property requires a key that the join disallows
     */
    @SuppressWarnings("deprecation")
    static void checkMissingJoinKeys(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames, final Collection<?> entities) {
        final Class<?> daoInterface = dao.targetDaoInterface();
        final Class<?> entityClass = dao.targetEntityClass();
        final String tableName = dao.targetTableName();

        // A DAO that delegates individual loads can have neither join metadata nor a declared entity class.
        if (daoInterface == null || entityClass == null || tableName == null) {
            return;
        }

        final Map<String, JoinInfo> joins = getEntityJoinInfo(daoInterface, entityClass, tableName);

        if (joins.isEmpty()) {
            return;
        }

        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);

        for (final String name : joinEntityPropNames) {
            final JoinInfo join = joins.get(name);

            if (join != null) {
                final PropInfo property = entityInfo.getPropInfo(name);

                for (final Object entity : entities) {
                    if (property.getPropValue(entity) == null) {
                        join.checkJoinKeys(entity);
                    }
                }
            }
        }
    }

    /**
     * Validates join keys for every missing association on a single entity and appends the absent
     * property names to {@code absentPropNames} in one {@link BeanInfo} pass.
     *
     * @param dao the DAO defining the joins
     * @param joinEntityPropNames the requested join properties
     * @param entity the entity to populate; must not be {@code null}
     * @param absentPropNames receives each property name whose value on {@code entity} is {@code null}
     * @return {@code true} if the entity properties were inspected and {@code absentPropNames} is authoritative;
     *         {@code false} if {@code dao} reports no entity class
     * @throws IllegalArgumentException if a missing property requires a key that the join disallows
     */
    @SuppressWarnings("deprecation")
    static boolean checkMissingJoinKeysAndCollectAbsent(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames, final Object entity,
            final List<String> absentPropNames) {
        final Class<?> daoInterface = dao.targetDaoInterface();
        final Class<?> entityClass = dao.targetEntityClass();
        final String tableName = dao.targetTableName();
        if (daoInterface == null || entityClass == null || tableName == null) {
            return false;
        }

        final Map<String, JoinInfo> joins = getEntityJoinInfo(daoInterface, entityClass, tableName);
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);

        // WHY: validate missing join keys and collect absent property names in one pass instead of
        // resolving BeanInfo and reading each property twice.
        for (final String name : joinEntityPropNames) {
            final PropInfo property = entityInfo.getPropInfo(name);
            if (property == null) {
                absentPropNames.add(name);
                continue;
            }

            if (property.getPropValue(entity) == null) {
                final JoinInfo join = joins.get(name);
                if (join != null) {
                    join.checkJoinKeys(entity);
                }
                absentPropNames.add(name);
            }
        }

        return true;
    }

    /**
     * Validates join keys for every missing association across {@code entities} and appends the
     * property names that are {@code null} on at least one entity to {@code absentPropNames} in one
     * {@link BeanInfo} and entity pass.
     *
     * @param dao the DAO defining the joins
     * @param joinEntityPropNames the requested join properties
     * @param entities the entities to populate, already checked for null elements
     * @param absentPropNames receives each property name that is {@code null} on at least one entity
     * @return {@code true} if the entity properties were inspected and {@code absentPropNames} is authoritative;
     *         {@code false} if {@code dao} reports no entity class
     * @throws IllegalArgumentException if a missing property requires a key that the join disallows
     */
    @SuppressWarnings("deprecation")
    static boolean checkMissingJoinKeysAndCollectAbsent(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames,
            final Collection<?> entities, final List<String> absentPropNames) {
        final Class<?> daoInterface = dao.targetDaoInterface();
        final Class<?> entityClass = dao.targetEntityClass();
        final String tableName = dao.targetTableName();
        if (daoInterface == null || entityClass == null || tableName == null) {
            return false;
        }

        final Map<String, JoinInfo> joins = getEntityJoinInfo(daoInterface, entityClass, tableName);
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);

        // WHY: validate missing join keys and collect absent property names in a single O(K * N) scan
        // instead of resolving BeanInfo and scanning every entity twice.
        for (final String name : joinEntityPropNames) {
            final PropInfo property = entityInfo.getPropInfo(name);
            if (property == null) {
                absentPropNames.add(name);
                continue;
            }

            final JoinInfo join = joins.get(name);
            boolean absent = false;

            for (final Object entity : entities) {
                if (property.getPropValue(entity) == null) {
                    if (join != null) {
                        join.checkJoinKeys(entity);
                    }
                    absent = true;
                    if (join == null) {
                        break;
                    }
                }
            }

            if (absent) {
                absentPropNames.add(name);
            }
        }

        return true;
    }

    /**
     * Builds the condition matching the row an {@link EntityId} composite id identifies, comparing every DECLARED id
     * property of the entity ({@code name = ?} for each name of {@code idPropNameList}, with the id's value for it), as the
     * single-id lookups ({@code getOrNull}, {@code exists}, {@code deleteById}, {@code update(Map, id)}) bind it. An id that
     * lacks a declared id property, or holds {@code null} for one, matches no row: those lookups bind SQL {@code NULL} for
     * it, which {@code =} never matches, so {@code null} is returned instead of a condition ({@code eq(name, null)} would
     * render {@code IS NULL}, which does match a nullable key column). Keys the id carries beyond the declared id
     * properties are ignored, as those lookups ignore them.
     *
     * <p>WHY: {@code Filters.idToCond(EntityId)} builds one equality per key the id CONTAINS, so an incomplete id matched
     * every row agreeing on the present components: {@code batchGet}/{@code count(ids)} returned or counted foreign rows
     * and {@code refresh} raised {@code DuplicateResultException}, while the single-id lookups matched nothing.</p>
     *
     * @param entityId the composite id
     * @param idPropNameList the declared id property names of the entity
     * @param entityInfo the bean info of the entity, whose id property types the id values are bound with; {@code null} to
     *        bind them by their runtime class
     * @return the condition, or {@code null} if {@code entityId} matches no row
     * @throws IllegalArgumentException if {@code entityId} is {@code null} or has no keys, or {@code idPropNameList} is
     *                                  {@code null} or empty
     */
    static Condition entityIdToCondition(final EntityId entityId, final List<String> idPropNameList, final BeanInfo entityInfo)
            throws IllegalArgumentException {
        N.checkArgNotNull(entityId, cs.entityId);
        N.checkArgument(!entityId.isEmpty(), "The specified 'entityId' has no keys");
        N.checkArgNotEmpty(idPropNameList, cs.idPropNameList);

        final List<Condition> conditions = new ArrayList<>(idPropNameList.size());

        for (final String idPropName : idPropNameList) {
            final Object idPropValue = entityId.get(idPropName);

            if (idPropValue == null) {
                return null;
            }

            conditions.add(Filters.eq(idPropName, idValue(idPropValue, idPropName, entityInfo)));
        }

        return Filters.and(conditions);
    }

    /**
     * Builds a condition matching any supplied value for one property while preserving SQL
     * {@code NULL} equality semantics. A plain {@code IN (..., NULL)} predicate never matches a
     * {@code null} column, so a {@code null} value is expressed as a separate {@link Filters#isNull(String)} branch.
     *
     * @param propName the property to match
     * @param values the non-empty values to match
     * @param entityInfo the bean info of the entity, whose property type the values are bound with; {@code null} to bind them
     *        by their runtime class
     * @return an {@code IN}, {@code IS NULL}, or combined {@code OR} condition as appropriate
     * @throws IllegalArgumentException if {@code propName} or {@code values} is {@code null} or empty.
     */
    static Condition singlePropValuesToCondition(final String propName, final Collection<?> values, final BeanInfo entityInfo) throws IllegalArgumentException {
        N.checkArgNotEmpty(propName, cs.propName);
        N.checkArgNotEmpty(values, cs.values);

        final PropInfo propInfo = entityInfo == null ? null : entityInfo.getPropInfo(propName);
        final List<Object> nonNullValues = new ArrayList<>(values.size());
        boolean containsNull = false;

        for (final Object key : values) {
            final Object value = matchValue(key, 0);
            if (value == null) {
                containsNull = true;
            } else {
                nonNullValues.add(propInfo == null ? value : TypedParameter.of(value, propInfo));
            }
        }

        if (!containsNull) {
            return Filters.in(propName, nonNullValues);
        } else if (nonNullValues.isEmpty()) {
            return Filters.isNull(propName);
        } else {
            return Filters.in(propName, nonNullValues).or(Filters.isNull(propName));
        }
    }

    /**
     * Appends any missing ID properties in declaration order. Keeping the projection in encounter order also
     * keeps the generated SELECT stable for callers that reuse prepared statements.
     *
     * @param propNamesToRefresh the requested properties, or {@code null} for just the IDs
     * @param idPropNameList the required IDs, or {@code null} for none
     * @return the original projection when complete, otherwise an ordered union
     */
    static Collection<String> getRefreshSelectPropNames(final Collection<String> propNamesToRefresh, final List<String> idPropNameList) {
        if (propNamesToRefresh != null && (N.isEmpty(idPropNameList) || propNamesToRefresh.containsAll(idPropNameList))) {
            return propNamesToRefresh;
        }

        final Set<String> projection = propNamesToRefresh == null ? new LinkedHashSet<>() : new LinkedHashSet<>(propNamesToRefresh);
        if (idPropNameList != null) {
            projection.addAll(idPropNameList);
        }

        return projection;
    }

    /**
     * Builds the property-exclusion set for {@link Beans#mergeInto(Object, Object, boolean, Set)} during {@code upsert} and
     * {@code batchUpsert}. In addition to ID and match properties, Java read-only properties declared on {@code targetClass}
     * (such as computed getters without setters on {@code @Entity} classes) are excluded so {@code mergeInto} with
     * {@code ignoreUnmatchedProperty = false} does not reject them while still rejecting immutable target beans and
     * unmatched subclass properties.
     *
     * @param targetClass the class of the existing entity that receives the changes
     * @param idPropNames ID properties to preserve, or {@code null}
     * @param extraIgnoredPropNames additional properties to preserve, or {@code null}
     * @return a new set containing the excluded property names
     */
    static Set<String> mergeIgnoredPropNames(final Class<?> targetClass, final Collection<String> idPropNames, final Collection<String> extraIgnoredPropNames) {
        final BeanInfo targetBeanInfo = ParserUtil.getBeanInfo(targetClass);
        final Set<String> ignored = N
                .newHashSet((idPropNames == null ? 0 : idPropNames.size()) + (extraIgnoredPropNames == null ? 0 : extraIgnoredPropNames.size()) + 4);

        if (N.notEmpty(idPropNames)) {
            ignored.addAll(idPropNames);
        }

        if (N.notEmpty(extraIgnoredPropNames)) {
            ignored.addAll(extraIgnoredPropNames);
        }

        for (final PropInfo propInfo : targetBeanInfo.propInfoList) {
            if (propInfo.isReadOnlyProperty) {
                ignored.add(propInfo.name);
            }
        }

        return ignored;
    }

    // An unmodifiable view may still have a caller-owned backing list. Only this private
    // snapshot can be reused safely across overloads, batch execution and each property's load or delete task.
    private static final class ArgumentSnapshot<T> extends AbstractList<T> implements RandomAccess {
        private final Object[] elements;

        ArgumentSnapshot(final Collection<T> arguments) {
            elements = arguments.toArray();
        }

        static <T> List<T> copyOf(final Collection<T> arguments) {
            if (arguments.isEmpty()) {
                return List.of();
            }

            return arguments instanceof final ArgumentSnapshot<T> snapshot ? snapshot : new ArgumentSnapshot<>(arguments);
        }

        @Override
        public int size() {
            return elements.length;
        }

        @Override
        @SuppressWarnings("unchecked")
        public T get(final int index) {
            return (T) elements[index];
        }
    }

    // Immutable, already-deduplicated snapshot so repeated snapshotJoinEntityPropNames calls
    // (such as inParallel -> Executor delegation) are O(1) with zero allocation.
    private static final Class<?> IMMUTABLE_SET_12 = Set.of(1).getClass();
    private static final Class<?> IMMUTABLE_SET_N = Set.of(1, 2, 3).getClass();

    private static final class DistinctSet<E> extends java.util.AbstractSet<E> {
        private final Object[] elements;
        private final Set<E> lookup;

        @SuppressWarnings("unchecked")
        DistinctSet(final Collection<E> unique) {
            elements = unique.toArray();
            // Keep small sets array-only; larger sets keep a private HashSet for O(1) contains().
            // Use HashSet rather than Set.copyOf so null elements survive to documented argument validation.
            lookup = elements.length > 8 && unique instanceof Set<?> set ? new HashSet<>((Set<E>) set) : null;
        }

        @Override
        public Iterator<E> iterator() {
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    return index < elements.length;
                }

                @Override
                @SuppressWarnings("unchecked")
                public E next() {
                    if (index >= elements.length) {
                        throw new java.util.NoSuchElementException();
                    }
                    return (E) elements[index++];
                }
            };
        }

        @Override
        public boolean contains(final Object o) {
            if (lookup != null) {
                return lookup.contains(o);
            }
            return super.contains(o);
        }

        @Override
        public int size() {
            return elements.length;
        }
    }

    static <E> Collection<E> distinctSnapshot(final Collection<E> values) {
        if (N.isEmpty(values)) {
            return List.of();
        }
        final Class<?> cls = values.getClass();
        if (values instanceof DistinctSet<E> || cls == IMMUTABLE_SET_12 || cls == IMMUTABLE_SET_N) {
            return values;
        }
        // Limit the shortcut to known value-based sets. An identity set can contain equal names.
        if (cls == HashSet.class || cls == LinkedHashSet.class) {
            return new DistinctSet<>(values);
        }
        if (values.size() > 1) {
            final Set<E> unique = LinkedHashSet.newLinkedHashSet(values.size());
            unique.addAll(values);
            return new DistinctSet<>(unique);
        }
        // A live singleton can shrink to zero or acquire duplicates while copied. Use the captured
        // size for dispatch, without casting a raw element before the other arguments are checked.
        final List<E> copy = snapshotArguments(values);
        if (copy.size() <= 1) {
            return copy;
        }
        final Set<E> unique = LinkedHashSet.newLinkedHashSet(copy.size());
        unique.addAll(copy);
        return new DistinctSet<>(unique);
    }

    /**
     * Captures DAO collection arguments before a routing, validation, cache or executor callback.
     * The snapshot preserves encounter order, duplicate values, and any null elements so that
     * each overload performs its own validation in the usual order.
     *
     * @param <T> the element type
     * @param arguments the requested values, possibly {@code null}
     * @return an unmodifiable shallow snapshot, or {@code null} for a null input
     */
    @Internal
    public static <T> List<T> snapshotArguments(final Collection<T> arguments) {
        return arguments == null ? null : ArgumentSnapshot.copyOf(arguments);
    }

    private static final ThreadLocal<ArrayDeque<ForwardedArgumentObserver>> FORWARDED_ARGUMENT_OBSERVERS = new ThreadLocal<>();

    private static final class ForwardedArgumentObserver {
        final Object proxy;
        final BiConsumer<Object, Boolean> observer;

        ForwardedArgumentObserver(final Object proxy, final BiConsumer<Object, Boolean> observer) {
            this.proxy = proxy;
            this.observer = observer;
        }
    }

    /**
     * Observes the selection a handler finally passes to the next built-in {@code list(Collection, Condition)} call.
     * {@code batchGet} uses this to tell which projection the built-in {@code list} method actually received and
     * whether an applicable {@code afterInvoke} handler can edit its results.
     *
     * @param proxy the DAO proxy the built-in {@code list} call is made on
     * @param observer receives the forwarded selection snapshot after {@code beforeInvoke} handlers have run, along
     *        with whether any applicable {@code afterInvoke} handler will run on the returned rows
     * @return a token to pass to {@link #stopObservingForwardedArgument(Object)}
     */
    @Internal
    public static Object observeForwardedArgument(final Object proxy, final BiConsumer<Object, Boolean> observer) {
        ArrayDeque<ForwardedArgumentObserver> observers = FORWARDED_ARGUMENT_OBSERVERS.get();
        if (observers == null) {
            observers = new ArrayDeque<>(2);
            FORWARDED_ARGUMENT_OBSERVERS.set(observers);
        }
        final ForwardedArgumentObserver entry = new ForwardedArgumentObserver(proxy, observer);
        observers.push(entry);
        return entry;
    }

    /**
     * Claims the pending forwarded-argument observation for the exact DAO proxy and method invocation. Claiming at
     * invocation entry, before {@code beforeInvoke} handlers run, keeps a reentrant/overloaded nested {@code list}
     * call from consuming the observation and lets the handlers of this invocation report into their own token.
     *
     * @param proxy the DAO proxy being invoked
     * @param methodName the fully qualified DAO method name after the dispatcher has matched {@code list(Collection, Condition)}
     * @return the claimed token, or {@code null} if this invocation is not the awaited forwarded {@code list} call
     */
    @Internal
    public static Object claimForwardedArgumentObserver(final Object proxy, final String methodName) {
        if (!methodName.endsWith(".list")) {
            return null;
        }
        final ArrayDeque<ForwardedArgumentObserver> observers = FORWARDED_ARGUMENT_OBSERVERS.get();
        if (observers == null || observers.isEmpty()) {
            return null;
        }
        final ForwardedArgumentObserver entry = observers.peek();
        if (entry.proxy != proxy) {
            return null;
        }
        observers.pop();
        if (observers.isEmpty()) {
            FORWARDED_ARGUMENT_OBSERVERS.remove();
        }
        return entry;
    }

    /**
     * Removes a forwarded-argument observation that was not consumed by a handler dispatch.
     *
     * @param token the value returned by {@link #observeForwardedArgument(Object, BiConsumer)}
     */
    @Internal
    public static void stopObservingForwardedArgument(final Object token) {
        final ArrayDeque<ForwardedArgumentObserver> observers = FORWARDED_ARGUMENT_OBSERVERS.get();
        if (observers == null) {
            return;
        }
        observers.remove(token);
        if (observers.isEmpty()) {
            FORWARDED_ARGUMENT_OBSERVERS.remove();
        }
    }

    /**
     * Reports the selection before the query runs so an observer can capture IDs before a handler edits the result.
     *
     * @param token the claimed observation
     * @param argument the selection passed to the built-in list method
     * @param afterInvoke whether any applicable handler can change the returned rows
     */
    @Internal
    public static void reportForwardedArgument(final Object token, final Object argument, final boolean afterInvoke) {
        if (token instanceof final ForwardedArgumentObserver entry) {
            entry.observer.accept(argument, afterInvoke);
        }
    }

    private static final ClassValue<Boolean> APPLICATION_LIST_OVERRIDE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return resolveApplicationListOverride(type);
        }
    };

    private static boolean resolveApplicationListOverride(final Class<?> type) {
        final Set<Class<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        final ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        if (type.isInterface()) {
            queue.add(type);
        } else {
            Collections.addAll(queue, type.getInterfaces());
        }
        Method winner = null;
        while (!queue.isEmpty()) {
            final Class<?> iface = queue.poll();
            if (!visited.add(iface)) {
                continue;
            }
            Collections.addAll(queue, iface.getInterfaces());
            final Method candidate;
            try {
                candidate = iface.getDeclaredMethod("list", Collection.class, Condition.class);
            } catch (final NoSuchMethodException ignored) {
                continue;
            }
            if (candidate.isSynthetic() || candidate.isBridge()) {
                continue;
            }
            if (winner == null || isMoreSpecificListOverride(candidate, winner)) {
                winner = candidate;
            }
        }
        return winner != null && (winner.isDefault() || winner.isAnnotationPresent(Query.class));
    }

    private static boolean isMoreSpecificListOverride(final Method candidate, final Method existing) {
        final Class<?> candidateDecl = candidate.getDeclaringClass();
        final Class<?> existingDecl = existing.getDeclaringClass();
        if (candidateDecl != existingDecl) {
            if (existingDecl.isAssignableFrom(candidateDecl)) {
                return true;
            }
            if (candidateDecl.isAssignableFrom(existingDecl)) {
                return false;
            }
        }
        if (candidate.isDefault() != existing.isDefault()) {
            return candidate.isDefault();
        }
        final Class<?> candidateRet = candidate.getReturnType();
        final Class<?> existingRet = existing.getReturnType();
        if (candidateRet != existingRet) {
            if (existingRet.isAssignableFrom(candidateRet)) {
                return true;
            }
            if (candidateRet.isAssignableFrom(existingRet)) {
                return false;
            }
        }
        final boolean candidateHasQuery = candidate.isAnnotationPresent(Query.class);
        final boolean existingHasQuery = existing.isAnnotationPresent(Query.class);
        if (candidateHasQuery != existingHasQuery) {
            return candidateHasQuery;
        }
        final boolean candidateBuiltIn = isDaoOperationDeclaringClass(candidateDecl) || isCrudDaoOperationDeclaringClass(candidateDecl)
                || isJoinEntityHelperDeclaringClass(candidateDecl);
        final boolean existingBuiltIn = isDaoOperationDeclaringClass(existingDecl) || isCrudDaoOperationDeclaringClass(existingDecl)
                || isJoinEntityHelperDeclaringClass(existingDecl);
        return candidateBuiltIn && !existingBuiltIn;
    }

    /**
     * Returns whether the DAO interface overrides the two-argument {@code list(Collection, Condition)} method.
     * A default implementation or an explicit {@code @Query} can select different columns from the ones requested.
     * A plain abstract redeclaration still uses the built-in projection.
     *
     * @param dao the DAO proxy
     * @return {@code true} if the application controls the projection of that {@code list} method
     */
    @Internal
    public static boolean hasApplicationListOverride(final Object dao) {
        return APPLICATION_LIST_OVERRIDE.get(dao.getClass());
    }

    /**
     * Keeps the same owners in encounter order through join-key validation, routing and execution.
     * The snapshot is shallow. Callers must keep the entities' join keys stable. It preserves
     * null elements so each overload can still validate property names before checking owners.
     * Check the returned list for emptiness before accessing the first owner. A live view can
     * become empty while it is being copied.
     *
     * @param <T> the owner type
     * @param entities the owners to process, or {@code null} for none
     * @return an unmodifiable list of owners; empty for a {@code null} or empty input
     */
    @Internal
    public static <T> List<T> snapshotJoinOwners(final Collection<T> entities) {
        return entities == null ? List.of() : ArgumentSnapshot.copyOf(entities);
    }

    /**
     * Validates every owner, even when no properties were selected. Returns the first
     * owner, or {@code null} if no owners were supplied or remain at traversal time.
     */
    static <T> T checkEntitiesNotNullAndGetFirst(final Collection<? extends T> entities) {
        if (entities == null) {
            return null;
        }

        final Iterator<? extends T> it = entities.iterator();
        // A live view can lose its last element between isEmpty() and iterator().
        if (!it.hasNext()) {
            return null;
        }

        final T first = it.next();
        N.checkArgNotNull(first, "The first element in the specified collection 'entities' cannot be null");

        while (it.hasNext()) {
            if (it.next() == null) {
                throw new IllegalArgumentException("An element of 'entities' cannot be null");
            }
        }

        return first;
    }

    /** Returns the ID-based read operations of the DAO implementing this join helper. */
    static <T, ID, TD extends DaoBase<T, TD>> CrudReadOps<T, ID, TD> getCrudReadOps(final CrudJoinEntityReadOps<T, ID, TD> dao) {
        return requireReadOps(dao, CrudReadOps.class, UncheckedCrudReadOps.class);
    }

    /** Returns the condition-based read operations of the DAO implementing this join helper. */
    static <T, TD extends DaoBase<T, TD>> ReadOps<T, TD> getReadOps(final JoinEntityBase<T, TD> dao) {
        return requireReadOps(dao, ReadOps.class, UncheckedReadOps.class);
    }

    // The unchecked helpers share the checked defaults, so choose the required capability from the actual
    // DAO. Overload resolution would use the static type of "this" inside a checked default method.
    @SuppressWarnings("unchecked")
    private static <V> V requireReadOps(final JoinEntityBase<?, ?> dao, final Class<? super V> checked, final Class<?> unchecked) {
        final Class<?> operations = dao instanceof UncheckedJoinEntityReadOps<?, ?> ? unchecked : checked;
        if (!operations.isInstance(dao)) {
            throw new UnsupportedOperationException(
                    ClassUtil.getCanonicalClassName(dao.getClass()) + " does not implement " + operations.getSimpleName() + " interface");
        }

        return (V) dao;
    }

    /**
     * Retrieves the join information for an entity class.
     * <p>
     * This method delegates to {@link JoinInfo#getEntityJoinInfo(Class, Class, String)} to retrieve
     * metadata about join relationships for the target entity. The returned map contains property names
     * as keys and their corresponding {@link JoinInfo} objects as values, which describe how to join
     * related entities.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get join info for a User entity with DAO interface
     * Map<String, JoinInfo> joinInfo = DaoUtil.getEntityJoinInfo(
     *     UserDao.class,
     *     User.class,
     *     "users"
     * );
     *
     * // Access join information for specific properties
     * JoinInfo addressJoinInfo = joinInfo.get("address");
     * JoinInfo ordersJoinInfo = joinInfo.get("orders");
     * }</pre>
     *
     * @param targetDaoInterface the DAO interface class for the target entity
     * @param targetEntityClass the entity class to get join information for
     * @param targetTableName the database table name for the entity
     * @return a map of property names to their corresponding {@link JoinInfo} objects
     * @throws IllegalArgumentException if an argument is {@code null} or a join annotation is invalid
     */
    static Map<String, JoinInfo> getEntityJoinInfo(final Class<?> targetDaoInterface, final Class<?> targetEntityClass, final String targetTableName)
            throws IllegalArgumentException {
        return JoinInfo.getEntityJoinInfo(targetDaoInterface, targetEntityClass, targetTableName);
    }

    /**
     * Returns a collection containing the source select property names plus any source property names
     * required by the join-entity property of the specified join entity class, so that the columns
     * needed to load the join entity are always selected.
     *
     * @param dao the join-entity DAO whose join metadata is used.
     * @param sourceSelectPropNames the source property names to select.
     * @param joinEntityClass the join entity class whose required source property names are included.
     * @return {@code sourceSelectPropNames} (possibly unchanged) with the required source join property
     *         names added; {@code null} or empty selections are returned unchanged because they select all default properties.
     * @throws NullPointerException if {@code dao} is {@code null} and {@code sourceSelectPropNames} is not empty
     * @throws IllegalArgumentException if {@code sourceSelectPropNames} is not empty and the join metadata it needs is invalid or
     *                                  {@code joinEntityClass} is {@code null}
     */
    @SuppressWarnings("deprecation")
    static Collection<String> includeSourceJoinPropNames(final JoinEntityBase<?, ?> dao, final Collection<String> sourceSelectPropNames,
            final Class<?> joinEntityClass) throws NullPointerException, IllegalArgumentException {
        if (N.isEmpty(sourceSelectPropNames)) {
            return sourceSelectPropNames;
        }

        final Class<?> targetDaoInterface = dao.targetDaoInterface();
        final Class<?> targetEntityClass = dao.targetEntityClass();
        final String targetTableName = dao.targetTableName();
        final List<String> joinPropNames = JoinInfo.getJoinEntityPropNamesByType(targetDaoInterface, targetEntityClass, targetTableName, joinEntityClass);

        if (joinPropNames.isEmpty()) {
            return sourceSelectPropNames;
        }

        final Map<String, JoinInfo> entityJoinInfo = getEntityJoinInfo(targetDaoInterface, targetEntityClass, targetTableName);
        final BeanInfo sourceBeanInfo = targetEntityClass != null && Beans.isBeanClass(targetEntityClass) ? ParserUtil.getBeanInfo(targetEntityClass) : null;
        List<String> result = null;

        for (final String joinPropName : joinPropNames) {
            result = appendMissingSourceJoinPropNames(sourceSelectPropNames, result, entityJoinInfo.get(joinPropName), sourceBeanInfo);
        }

        return result == null ? sourceSelectPropNames : result;
    }

    /**
     * Returns a collection containing the source select property names plus the source property names
     * required by the join-entity properties of each of the specified join entity classes, so that the
     * columns needed to load those join entities are always selected.
     *
     * @param dao the join-entity DAO whose join metadata is used.
     * @param sourceSelectPropNames the source property names to select.
     * @param joinEntityClasses the join entity classes whose required source property names are included.
     * @return {@code sourceSelectPropNames} (possibly unchanged) with the required source join property
     *         names added; returned unchanged if the selection is {@code null} or empty (all default properties),
     *         or {@code joinEntityClasses} is empty.
     * @throws NullPointerException if {@code dao} is {@code null} while both {@code sourceSelectPropNames} and {@code joinEntityClasses}
     *                              are not empty
     * @throws IllegalArgumentException if both {@code sourceSelectPropNames} and {@code joinEntityClasses} are not empty and the join
     *                                  metadata they need is invalid or {@code joinEntityClasses} contains a {@code null} element
     */
    @SuppressWarnings("deprecation")
    static Collection<String> includeSourceJoinPropNames(final JoinEntityBase<?, ?> dao, final Collection<String> sourceSelectPropNames,
            final Collection<Class<?>> joinEntityClasses) throws NullPointerException, IllegalArgumentException {
        if (N.isEmpty(sourceSelectPropNames) || N.isEmpty(joinEntityClasses)) {
            return sourceSelectPropNames;
        }

        final Class<?> targetDaoInterface = dao.targetDaoInterface();
        final Class<?> targetEntityClass = dao.targetEntityClass();
        final String targetTableName = dao.targetTableName();
        Map<String, JoinInfo> entityJoinInfo = null;
        BeanInfo sourceBeanInfo = null;
        List<String> result = null;

        for (final Class<?> joinEntityClass : joinEntityClasses) {
            final List<String> joinPropNames = JoinInfo.getJoinEntityPropNamesByType(targetDaoInterface, targetEntityClass, targetTableName, joinEntityClass);

            if (!joinPropNames.isEmpty()) {
                if (entityJoinInfo == null) {
                    entityJoinInfo = getEntityJoinInfo(targetDaoInterface, targetEntityClass, targetTableName);
                    sourceBeanInfo = targetEntityClass != null && Beans.isBeanClass(targetEntityClass) ? ParserUtil.getBeanInfo(targetEntityClass) : null;
                }

                for (final String joinPropName : joinPropNames) {
                    result = appendMissingSourceJoinPropNames(sourceSelectPropNames, result, entityJoinInfo.get(joinPropName), sourceBeanInfo);
                }
            }
        }

        return result == null ? sourceSelectPropNames : result;
    }

    /**
     * Returns a collection containing the source select property names plus the source property names
     * required by every join-entity property of the DAO's target entity, so that the columns needed to
     * load any join entity are always selected.
     *
     * @param dao the join-entity DAO whose join metadata is used.
     * @param sourceSelectPropNames the source property names to select.
     * @return {@code sourceSelectPropNames} (possibly unchanged) with all required source join property
     *         names added; {@code null} or empty selections are returned unchanged because they select all default properties.
     * @throws NullPointerException if {@code dao} is {@code null} and {@code sourceSelectPropNames} is not empty
     * @throws IllegalArgumentException if metadata needed for a nonempty source selection is invalid
     */
    @SuppressWarnings("deprecation")
    static Collection<String> includeAllSourceJoinPropNames(final JoinEntityBase<?, ?> dao, final Collection<String> sourceSelectPropNames)
            throws NullPointerException, IllegalArgumentException {
        if (N.isEmpty(sourceSelectPropNames)) {
            return sourceSelectPropNames;
        }

        final Class<?> targetDaoInterface = dao.targetDaoInterface();
        final Class<?> targetEntityClass = dao.targetEntityClass();
        final String targetTableName = dao.targetTableName();
        final Map<String, JoinInfo> entityJoinInfo = getEntityJoinInfo(targetDaoInterface, targetEntityClass, targetTableName);
        final BeanInfo sourceBeanInfo = targetEntityClass != null && Beans.isBeanClass(targetEntityClass) ? ParserUtil.getBeanInfo(targetEntityClass) : null;
        List<String> result = null;

        for (final JoinInfo joinInfo : entityJoinInfo.values()) {
            result = appendMissingSourceJoinPropNames(sourceSelectPropNames, result, joinInfo, sourceBeanInfo);
        }

        return result == null ? sourceSelectPropNames : result;
    }

    private static List<String> appendMissingSourceJoinPropNames(final Collection<String> sourceSelectPropNames, List<String> result, final JoinInfo joinInfo,
            final BeanInfo sourceBeanInfo) {
        for (final String sourcePropName : joinInfo.sourcePropNames()) {
            final Collection<String> current = result == null ? sourceSelectPropNames : result;

            if (!containsSourceProp(sourceBeanInfo, current, sourcePropName)) {
                if (result == null) {
                    result = new ArrayList<>(sourceSelectPropNames);
                }

                result.add(sourcePropName);
            }
        }

        return result;
    }

    // Prefer a bean spelling over another property's column name. Only the column map recognizes some
    // mixed-case spellings of long column names. Use the same lookup when checking keys and rendering SQL.
    static boolean containsSourceProp(final BeanInfo sourceBeanInfo, final Collection<String> selectPropNames, final String sourcePropName) {
        if (selectPropNames.contains(sourcePropName)) {
            return true;
        }

        final PropInfo target = sourceBeanInfo == null ? null : sourceBeanInfo.getPropInfo(sourcePropName);
        return target != null && N.anyMatch(selectPropNames, name -> selectedProperty(sourceBeanInfo, name) == target);
    }

    /**
     * Resolves a selected name to its mapped property, including column spellings recognized by the row mapper.
     * Only a Java identifier is resolved: a nested path ({@code "address.street"}), a quoted name or an expression
     * yields {@code null}.
     *
     * @param bean the entity mapping; must not be {@code null}
     * @param name the selected name; may be {@code null}
     * @return the property or {@code null} for a {@code null}/empty name, an expression or an unmapped name
     */
    @Internal
    public static PropInfo selectedProperty(final BeanInfo bean, final String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }

        final int firstCodePoint = name.codePointAt(0);
        if (!Character.isJavaIdentifierStart(firstCodePoint)) {
            return null;
        }

        for (int i = Character.charCount(firstCodePoint), len = name.length(); i < len;) {
            final int cp = name.codePointAt(i);
            if (!Character.isJavaIdentifierPart(cp)) {
                return null;
            }
            i += Character.charCount(cp);
        }

        final PropInfo property = bean.getPropInfo(name);
        if (property != null) {
            return property;
        }

        final Map<String, String> columns = JdbcUtil.getColumnToPropNameMap(bean.clazz);
        final String exact = columns.get(name);
        final String canonical = exact != null ? exact : columns.get(name.toLowerCase(Locale.ROOT));
        return canonical == null ? null : bean.getPropInfo(canonical);
    }

    /**
     * Retrieves the property names for join entities of a specific type.
     * <p>
     * This method delegates to {@link JoinInfo#getJoinEntityPropNamesByType(Class, Class, String, Class)}
     * to find all properties in the target entity class that represent joins to entities of the specified
     * type. This is useful when you need to identify which properties should be populated when loading
     * related entities of a particular type.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get property names for all Address-type join entities in User
     * List<String> addressPropNames = DaoUtil.getJoinEntityPropNamesByType(
     *     UserDao.class,
     *     User.class,
     *     "users",
     *     Address.class
     * );
     * // Returns: ["homeAddress", "workAddress"] if User has multiple Address properties
     *
     * // Get property names for Order-type join entities
     * List<String> orderPropNames = DaoUtil.getJoinEntityPropNamesByType(
     *     UserDao.class,
     *     User.class,
     *     "users",
     *     Order.class
     * );
     * // Returns: ["orders"] if User has a List<Order> property
     * }</pre>
     *
     * @param targetDaoInterface the DAO interface class for the target entity
     * @param targetEntityClass the entity class to search for join properties
     * @param targetTableName the database table name for the target entity
     * @param joinEntityClass the class of the join entity to find properties for
     * @return a list of property names that represent joins to the specified entity type
     * @throws IllegalArgumentException if an argument is {@code null} or a join annotation is invalid
     */
    static List<String> getJoinEntityPropNamesByType(final Class<?> targetDaoInterface, final Class<?> targetEntityClass, final String targetTableName,
            final Class<?> joinEntityClass) throws IllegalArgumentException {
        return JoinInfo.getJoinEntityPropNamesByType(targetDaoInterface, targetEntityClass, targetTableName, joinEntityClass);
    }

    /**
     * A consumer that converts an exception to {@link UncheckedSQLException} (or another runtime exception) and throws it.
     * <p>
     * Used by {@link #uncheckedComplete(List)}, {@link #uncheckedCompleteSum(List)} and the join tasks of unchecked DAOs to
     * surface failures from completed futures. An {@link InterruptedException} never sets the calling thread's interrupt
     * status here (the failure may come from a worker thread); the callers restore it themselves. An existing {@link UncheckedSQLException} is rethrown as itself, not wrapped
     * again: unchanged when it is the exception passed in; when it is found under carrier wrappers
     * ({@link ExecutionException}, {@link CompletionException}, {@link InvocationTargetException}, {@link UndeclaredThrowableException}),
     * failures suppressed on the dropped wrappers are added to it. A {@link SQLException}, or an exception
     * whose cause is one, is wrapped in an {@code UncheckedSQLException}; an {@link Error} a future's task threw is rethrown
     * as itself; otherwise the exception is converted to a runtime exception via {@link ExceptionUtil#toRuntimeException}.
     * Later collected failures remain suppressed, as do failures suppressed on any wrapper unwrapped to reach the thrown exception.
     * This consumer never returns normally when invoked — it always throws.
     * </p>
     */
    static final Throwables.Consumer<? super Exception, UncheckedSQLException> throwUncheckedSQLException = e -> throwUnchecked(e, false);

    /** Unwraps reflective and asynchronous carriers to a bounded depth, including those used by CompletableFuture. */
    static Throwable unwrapCarrier(final Throwable failure) {
        return unwrapCarrier(failure, true);
    }

    // Reflection can wrap a failure thrown on this thread. A failure from another future belongs to its worker.
    static boolean isLocalInterruption(final Throwable failure) {
        final Throwable local = unwrapCarrier(failure, false);
        return local instanceof InterruptedException || local instanceof UncheckedInterruptedException;
    }

    private static Throwable unwrapCarrier(Throwable failure, final boolean includeAsync) {
        for (int depth = 0; depth < 100; depth++) {
            if (!(failure instanceof InvocationTargetException || failure instanceof UndeclaredThrowableException
                    || includeAsync && (failure instanceof ExecutionException || failure instanceof CompletionException))) {
                break;
            }

            final Throwable cause = failure.getCause();

            if (cause == null || cause == failure) {
                break;
            }

            failure = cause;
        }

        return failure;
    }

    // Use the same identity when collecting duplicates and when rethrowing. A checked DAO can
    // expose a SQL cause through another exception, while a task Error keeps its own identity.
    private static Throwable completionFailure(final Exception carrier, final boolean keepUncheckedSql) {
        final Throwable failure = unwrapCarrier(carrier);

        if (failure instanceof Error || failure instanceof SQLException || keepUncheckedSql && failure instanceof UncheckedSQLException) {
            return failure;
        }

        return failure.getCause() instanceof final SQLException sql ? sql : failure;
    }

    /**
     * Throws {@code e} as {@link UncheckedSQLException} (or another runtime exception), as {@link #throwUncheckedSQLException} does.
     *
     * @param e the failure to throw
     * @param callInterrupt whether an {@link InterruptedException} (unwrapped) interrupts the current thread: {@code true}
     *        for a failure thrown on the current thread, {@code false} for one collected from a future (see
     *        {@link #toRuntimeException(Exception, Throwable, boolean)})
     * @throws UncheckedSQLException always, or another runtime exception or {@code Error}
     */
    private static void throwUnchecked(final Exception e, final boolean callInterrupt) throws UncheckedSQLException {
        final Throwable unwrapped = completionFailure(e, true);

        if (unwrapped instanceof final UncheckedSQLException uncheckedSqlEx) {
            throw unwrapped == e ? uncheckedSqlEx : transferSuppressed(e, uncheckedSqlEx);
        } else if (unwrapped instanceof final SQLException sqlEx) {
            throw new UncheckedSQLException(unwrapped == e ? sqlEx : transferSuppressed(e, sqlEx));
        } else {
            throw toRuntimeException(e, unwrapped, callInterrupt);
        }
    }

    /**
     * A consumer that re-throws an exception as a checked {@link SQLException} when possible, or as a runtime exception otherwise.
     * <p>
     * Used by {@link #complete(List)}, {@link #completeSum(List)} and the join tasks of checked DAOs to surface failures from
     * completed futures; like {@link #throwUncheckedSQLException}, it never sets the interrupt status. If the exception is a {@link SQLException} or has a SQLException as its
     * cause, the SQLException is re-thrown. Suppressed failures collected on an enclosing exception, or on any
     * wrapper unwrapped to reach the SQLException, are transferred to that SQLException. An {@link Error} a future's
     * task threw is rethrown as itself. Otherwise, the exception is converted to a runtime exception via {@link ExceptionUtil#toRuntimeException}.
     * This consumer never returns normally when invoked — it always throws.
     * </p>
     */
    static final Throwables.Consumer<? super Exception, SQLException> throwSQLExceptionAction = e -> {
        final Throwable unwrapped = completionFailure(e, false);

        if (unwrapped instanceof final SQLException sqlEx) {
            throw unwrapped == e ? sqlEx : transferSuppressed(e, sqlEx);
        } else {
            throw toRuntimeException(e, unwrapped, false);
        }
    };

    /**
     * Converts a non-SQL failure, preserving failures suppressed on discarded wrappers.
     *
     * @param e the original exception
     * @param unwrapped the failure after removing reflective and asynchronous wrappers
     * @param callInterrupt whether to restore interruption for a failure on this thread
     * @return the converted failure
     * @throws Error if the task threw an error
     */
    private static RuntimeException toRuntimeException(final Exception e, final Throwable unwrapped, final boolean callInterrupt) throws Error {
        final RuntimeException converted;

        try {
            // A worker's InterruptedException never establishes that this thread was interrupted. Only unwrap
            // reflection proxies when deciding whether the interruption came from the calling thread.
            final boolean localInterrupt = callInterrupt && unwrapped instanceof InterruptedException && unwrapCarrier(e, false) == unwrapped;
            converted = ExceptionUtil.toRuntimeException(unwrapped, localInterrupt, true);
        } catch (final Error error) {
            throw transferSuppressed(e, error);
        }

        // Returned as is, or wrapped as the cause (a checked exception), e keeps its suppressed failures reachable;
        // otherwise those of e and of every wrapper unwrapped below it are moved to converted (see transferSuppressed).
        return converted == e || converted.getCause() == e ? converted : transferSuppressed(e, converted);
    }

    /**
     * Completes all futures in the list and propagates the first failure as an unchecked exception.
     * <p>
     * This method waits for all futures to complete and checks for failures. The wait is not cut short by an interrupt
     * of the calling thread: the interruption is collected as a failure and the interrupt status is restored once every
     * future has completed. SQL-related failures
     * are translated to {@link UncheckedSQLException}; other failures retain their runtime exception
     * semantics, and an {@link Error} thrown by a future's task is rethrown as itself. Later failures are attached as
     * suppressed exceptions to the first failure, except that the first {@code Error} a task threw (or a later
     * {@link VirtualMachineError}, when that {@code Error} is not one) is the failure thrown whichever future it comes from,
     * with the failure collected before it (carrying the ones suppressed on it) and every later failure suppressed on it.
     * The tasks are taken to have run on other threads (see {@link #uncheckedComplete(List, boolean)}).
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Execute multiple async operations and wait for completion
     * List<ContinuableFuture<Void>> futures = new ArrayList<>();
     * futures.add(ContinuableFuture.run(() -> dao.save(entity1)));
     * futures.add(ContinuableFuture.run(() -> dao.save(entity2)));
     * futures.add(ContinuableFuture.run(() -> dao.save(entity3)));
     *
     * // Wait for all operations to complete
     * DaoUtil.uncheckedComplete(futures);
     * // SQL-related failures are reported as UncheckedSQLException
     * }</pre>
     *
     * @param futures the list of futures to complete. Must not be {@code null}.
     * @throws NullPointerException if {@code futures} is {@code null} or a null element is the primary failure
     * @throws UncheckedSQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     */
    static void uncheckedComplete(final List<ContinuableFuture<Void>> futures)
            throws NullPointerException, UncheckedSQLException, UncheckedInterruptedException {
        uncheckedComplete(futures, false);
    }

    /**
     * Completes all futures in the list and propagates the first failure as an unchecked exception, as
     * {@link #uncheckedComplete(List)} does, with the tasks having run on the calling thread when
     * {@code ranOnCallingThread} is {@code true} (for example, submitted to a direct executor such as {@code Runnable::run}).
     * <p>
     * An {@link InterruptedException} a task failed with is then taken to have been thrown on the calling thread: when it is
     * wrapped (thrown as an {@link UncheckedInterruptedException}) or suppressed on another failure, the thread's interrupt
     * status is set, as for a failure the calling thread caught itself. For tasks on other threads ({@code false}), such an
     * exception says nothing about the calling thread, whose interrupt status is left alone.
     * </p>
     *
     * @param futures the list of futures to complete. Must not be {@code null}.
     * @param ranOnCallingThread whether the tasks of {@code futures} ran on the calling thread
     * @throws NullPointerException if {@code futures} is {@code null} or a null element is the primary failure
     * @throws UncheckedSQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     */
    static void uncheckedComplete(final List<ContinuableFuture<Void>> futures, final boolean ranOnCallingThread)
            throws NullPointerException, UncheckedSQLException, UncheckedInterruptedException {
        complete(futures, ranOnCallingThread, null, throwUncheckedSQLException);
    }

    /**
     * Completes all futures in the list, sums their integer results, and propagates the first failure as an unchecked exception.
     * <p>
     * This method waits for all futures to complete, collecting their integer results and summing them. The wait is
     * not cut short by an interrupt of the calling thread: the interruption is collected as a failure and the interrupt
     * status is restored once every future has completed.
     * SQL-related failures are translated to {@link UncheckedSQLException}; other failures retain their
     * runtime exception semantics, and an {@link Error} thrown by a future's task is rethrown as itself. Later failures
     * are attached as suppressed exceptions to the first failure, except that the first {@code Error} a task threw (or a
     * later {@link VirtualMachineError}, when that {@code Error} is not one) is the failure thrown whichever future it comes
     * from, with the failure collected before it (carrying the ones suppressed on it) and every later failure suppressed on it.
     * This is typically used for batch update/insert/delete operations where the return value indicates
     * the number of affected rows.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Execute multiple async update operations and sum affected rows
     * List<ContinuableFuture<Integer>> futures = new ArrayList<>();
     * futures.add(ContinuableFuture.call(() -> dao.update(entity1)));
     * futures.add(ContinuableFuture.call(() -> dao.update(entity2)));
     * futures.add(ContinuableFuture.call(() -> dao.update(entity3)));
     *
     * // Wait for all operations and get total affected rows
     * int totalAffectedRows = DaoUtil.uncheckedCompleteSum(futures);
     * // totalAffectedRows = sum of all affected rows
     * // SQL-related failures are reported as UncheckedSQLException
     * }</pre>
     *
     * @param futures the list of futures returning integer values to complete and sum. Must not be {@code null}.
     * @return the sum of all integer results from the futures
     * @throws NullPointerException if {@code futures} is {@code null}, a null element is the primary failure,
     *         or all tasks succeed and one returns {@code null}
     * @throws UncheckedSQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     * @throws ArithmeticException if no future failed and the sum overflows an {@code int}.
     */
    static int uncheckedCompleteSum(final List<ContinuableFuture<Integer>> futures)
            throws NullPointerException, UncheckedSQLException, UncheckedInterruptedException, ArithmeticException {
        return completeSum(futures, null, throwUncheckedSQLException);
    }

    /**
     * Completes all futures in the list and propagates the first failure.
     * <p>
     * This method waits for all futures to complete and checks for failures. The wait is not cut short by an interrupt
     * of the calling thread: the interruption is collected as a failure and the interrupt status is restored once every
     * future has completed. SQL-related failures
     * are propagated as a checked {@link SQLException}; other failures retain their runtime exception
     * semantics, and an {@link Error} thrown by a future's task is rethrown as itself. Later failures are attached as
     * suppressed exceptions to the first failure, except that the first {@code Error} a task threw (or a later
     * {@link VirtualMachineError}, when that {@code Error} is not one) is the failure thrown whichever future it comes from,
     * with the failure collected before it (carrying the ones suppressed on it) and every later failure suppressed on it.
     * This is the checked exception variant of {@link #uncheckedComplete(List)}.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Execute multiple async operations and wait for completion (checked exception)
     * List<ContinuableFuture<Void>> futures = new ArrayList<>();
     * futures.add(ContinuableFuture.run(() -> dao.save(entity1)));
     * futures.add(ContinuableFuture.run(() -> dao.save(entity2)));
     * futures.add(ContinuableFuture.run(() -> dao.save(entity3)));
     *
     * // Wait for all operations to complete
     * DaoUtil.complete(futures);
     * // SQL-related failures are reported as SQLException
     * }</pre>
     *
     * @param futures the list of futures to complete. Must not be {@code null}.
     * @throws NullPointerException if {@code futures} is {@code null} or a null element is the primary failure
     * @throws SQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     */
    static void complete(final List<ContinuableFuture<Void>> futures) throws NullPointerException, SQLException, UncheckedInterruptedException {
        complete(futures, false);
    }

    /**
     * Completes all futures in the list and propagates the first failure, as {@link #complete(List)} does, with the tasks
     * having run on the calling thread when {@code ranOnCallingThread} is {@code true} (for example, submitted to a direct
     * executor such as {@code Runnable::run}): an {@link InterruptedException} a task failed with then sets the thread's
     * interrupt status when it is wrapped or suppressed (see {@link #uncheckedComplete(List, boolean)}).
     *
     * @param futures the list of futures to complete. Must not be {@code null}.
     * @param ranOnCallingThread whether the tasks of {@code futures} ran on the calling thread
     * @throws NullPointerException if {@code futures} is {@code null} or a null element is the primary failure
     * @throws SQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     */
    static void complete(final List<ContinuableFuture<Void>> futures, final boolean ranOnCallingThread)
            throws NullPointerException, SQLException, UncheckedInterruptedException {
        complete(futures, ranOnCallingThread, null, throwSQLExceptionAction);
    }

    /**
     * Drains load tasks before applying the checked or unchecked DAO's failure policy. When supplied,
     * {@code tasks} also tracks actions that are still running after their futures were cancelled.
     */
    static <E extends Exception> void complete(final List<ContinuableFuture<Void>> futures, final boolean ranOnCallingThread, final JoinTasks<Void> tasks,
            final Throwables.Consumer<? super Exception, E> onFailure) throws E {
        final Exception firstException = awaitAll(futures, null, ranOnCallingThread, tasks);

        if (firstException != null) {
            onFailure.accept(firstException);
        }
    }

    /**
     * Completes all futures in the list, sums their integer results, and propagates the first failure.
     * <p>
     * This method waits for all futures to complete, collecting their integer results and summing them. The wait is
     * not cut short by an interrupt of the calling thread: the interruption is collected as a failure and the interrupt
     * status is restored once every future has completed.
     * SQL-related failures are propagated as a checked {@link SQLException}; other failures retain their
     * runtime exception semantics, and an {@link Error} thrown by a future's task is rethrown as itself. Later failures
     * are attached as suppressed exceptions to the first failure, except that the first {@code Error} a task threw (or a
     * later {@link VirtualMachineError}, when that {@code Error} is not one) is the failure thrown whichever future it comes
     * from, with the failure collected before it (carrying the ones suppressed on it) and every later failure suppressed on it.
     * This is the checked exception variant of {@link #uncheckedCompleteSum(List)}, typically used for batch operations
     * where the return value indicates the total number of affected rows.
     * </p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Execute multiple async update operations and sum affected rows (checked exception)
     * List<ContinuableFuture<Integer>> futures = new ArrayList<>();
     * futures.add(ContinuableFuture.call(() -> dao.update(entity1)));
     * futures.add(ContinuableFuture.call(() -> dao.update(entity2)));
     * futures.add(ContinuableFuture.call(() -> dao.update(entity3)));
     *
     * // Wait for all operations and get total affected rows
     * int totalAffectedRows = DaoUtil.completeSum(futures);
     * // totalAffectedRows = sum of all affected rows
     * // SQL-related failures are reported as SQLException
     * }</pre>
     *
     * @param futures the list of futures returning integer values to complete and sum. Must not be {@code null}.
     * @return the sum of all integer results from the futures
     * @throws NullPointerException if {@code futures} is {@code null}, a null element is the primary failure,
     *         or all tasks succeed and one returns {@code null}
     * @throws SQLException if the first failed future has a SQL-related exception and no task threw an {@code Error}
     * @throws UncheckedInterruptedException if the first collected failure is an interruption while waiting for a future or executing its action,
     *         and no task threw an {@code Error}
     * @throws ArithmeticException if no future failed and the sum overflows an {@code int}.
     */
    static int completeSum(final List<ContinuableFuture<Integer>> futures)
            throws NullPointerException, SQLException, UncheckedInterruptedException, ArithmeticException {
        return completeSum(futures, null, throwSQLExceptionAction);
    }

    /**
     * Drains delete tasks, including cancelled actions tracked by {@code tasks}, and reports task failures
     * through the DAO's failure policy before checking the final row count for overflow.
     */
    static <E extends Exception> int completeSum(final List<ContinuableFuture<Integer>> futures, final JoinTasks<Integer> tasks,
            final Throwables.Consumer<? super Exception, E> onFailure) throws E {
        final UpdateCounts results = new UpdateCounts();
        final Exception firstException = awaitAll(futures, results, false, tasks);

        if (firstException != null) {
            onFailure.accept(firstException);
        }

        return results.total();
    }

    /**
     * Waits for every future to complete and collects the failures: the first one is returned, and later, distinct
     * ones are attached to it as suppressed exceptions (the first one carrying an {@link Error} a task threw is
     * returned instead, see {@link TaskFailures}).
     *
     * <p>A caller interrupted while waiting retries that future so a join task cannot keep modifying
     * entities or deleting rows after completion returns. The first wait interruption is collected in
     * order and the thread's interrupt status is restored after every task finishes. A task's own
     * {@link InterruptedException} or {@link UncheckedInterruptedException} affects the caller's interrupt
     * status only if it ran inline.</p>
     *
     * @param <R> the result type of the futures
     * @param futures the futures to wait for
     * @param results receives the result of each successful future, in order; may be {@code null}
     * @param ranOnCallingThread whether the tasks of {@code futures} ran on the calling thread
     * @param tasks the actions backing these futures, when available, to drain cancelled calls in submission order
     * @return the failure to propagate (the first collected one, or the first one carrying a task's {@code Error}), or
     *         {@code null} if no future failed and the thread was not interrupted
     * @throws NullPointerException if {@code futures} is {@code null}
     */
    private static <R> Exception awaitAll(final List<ContinuableFuture<R>> futures, final Consumer<? super R> results, final boolean ranOnCallingThread,
            final JoinTasks<R> tasks) throws NullPointerException {
        TaskFailures failures = null;
        boolean interrupted = false;
        boolean taskInterruptedCallingThread = false;
        int index = 0;

        try {
            for (final ContinuableFuture<R> future : futures) {
                while (true) {
                    // get() distinguishes a genuinely interrupted wait from a completed task whose
                    // failure was InterruptedException, even if this thread is already interrupted.
                    final R result;
                    try {
                        result = future.get();
                    } catch (final InterruptedException e) {
                        if (tasks != null) {
                            // WHY: coordinate with JoinTasks.closeAndAwait() so at most one wait
                            // InterruptedException is recorded across both waits in encounter order.
                            if (tasks.recordWaitInterruption(e)) {
                                interrupted = true;
                                failures = TaskFailures.collect(failures, e);
                                tasks.markWaitInterruptionReported();
                            }
                        } else if (!interrupted) {
                            interrupted = true;
                            failures = TaskFailures.collect(failures, e);
                        }

                        continue;
                    } catch (final Exception e) {
                        final Exception failure = taskFailure(e);
                        if (ranOnCallingThread && isLocalInterruption(failure)) {
                            taskInterruptedCallingThread = true;
                        }

                        failures = TaskFailures.collect(failures, failure);
                        if (e instanceof CancellationException && tasks != null) {
                            // Cancellation hides a running action's result. Collect it before any later task.
                            // Promoting it after collection could suppress two recurring errors on each other.
                            final Throwable cancelled = tasks.awaitAction(index);
                            final InterruptedException awaitInterrupted = tasks.takeUnreportedWaitInterruption();
                            if (awaitInterrupted != null) {
                                interrupted = true;
                                failures = TaskFailures.collect(failures, awaitInterrupted);
                            }
                            if (cancelled != null) {
                                failures = TaskFailures.collect(failures, cancelled instanceof final Exception ex ? ex : new ExecutionException(cancelled));
                            }
                        }
                        break;
                    }

                    if (results != null) {
                        results.accept(result);
                    }

                    break;
                }
                index++;
            }
        } finally {
            if (interrupted || taskInterruptedCallingThread) {
                Thread.currentThread().interrupt();
            }
        }

        return failures == null ? null : failures.primary;
    }

    // Keep the task's original exception and any cleanup failures on the future's carrier.
    // An Error still needs its carrier until collection has compared all failures.
    private static Exception taskFailure(final Exception reported) {
        if (reported instanceof ExecutionException && reported.getCause() instanceof final Exception cause) {
            return reported.getSuppressed().length == 0 ? cause : transferSuppressed(reported, cause);
        }

        return reported;
    }

    // Accumulate in constant space. Defer invalid results and overflow until every future has completed, so an
    // earlier null or out-of-range subtotal cannot hide a later task failure or leave tasks running.
    private static final class UpdateCounts implements Consumer<Integer> {
        private long sum;
        private boolean missing;

        @Override
        public void accept(final Integer count) {
            if (count == null) {
                missing = true;
            } else {
                sum += count;
            }
        }

        int total() {
            if (missing) {
                throw new NullPointerException("A successful update task returned a null row count");
            }

            return Math.toIntExact(sum);
        }
    }

    /**
     * Accumulates distinct failures in encounter order. A task Error outranks an ordinary failure,
     * and a VirtualMachineError outranks other errors. The first failure of equal priority wins.
     */
    private static final class TaskFailures {
        private Exception primary;
        private Set<Throwable> reported;

        private TaskFailures(final Exception first) {
            primary = first;
        }

        // Allocate neither the accumulator nor its identity index on a successful batch.
        static TaskFailures collect(final TaskFailures previous, final Exception next) {
            if (previous == null) {
                return new TaskFailures(next);
            }

            if (next != previous.primary) {
                previous.add(next);
            }

            return previous;
        }

        private void add(final Exception carrier) {
            final Throwable next = completionFailure(carrier, false);
            final Throwable first = completionFailure(primary, false);

            if (outranks(next, first)) {
                // Keep the earlier failures together under their original primary.
                record(first, first);
                suppressOnce(carrier, next, reportedFailure(primary, first));
                indexSuppressed(carrier);
                if (next != carrier) {
                    indexSuppressed(next);
                }
                primary = carrier;
            } else if (first == next || !record(next, first)) {
                // Suppressing a wrapper of the same failure would create a cycle after unwrapping.
                if (carrier != next) {
                    transferSuppressed(carrier, next);
                }
            } else {
                primary.addSuppressed(reportedFailure(carrier, next));
            }
        }

        // Future.get() creates a new ExecutionException on each call. Keep the stable Error identity
        // when suppressing it, so repeating completion doesn't add a fresh carrier of the same error.
        private static Throwable reportedFailure(final Exception carrier, final Throwable failure) {
            return failure instanceof Error ? transferSuppressed(carrier, failure) : carrier;
        }

        private boolean record(final Throwable failure, final Throwable first) {
            if (reported == null) {
                // Repeated completion of the same failed futures must not grow the original exception.
                // Index once instead of copying its whole suppressed array for every later failure.
                reported = Collections.newSetFromMap(new IdentityHashMap<>(4));
                indexSuppressed(primary);
                // WHY: primary may be a wrapper whose unwrapped failure (first) already carries
                // suppressed exceptions; index them too so later wrapped duplicates are not re-added.
                if (first != primary) {
                    indexSuppressed(first);
                }
            }

            return reported.add(failure);
        }

        private void indexSuppressed(final Throwable throwable) {
            for (final Throwable existing : throwable.getSuppressed()) {
                reported.add(taskFailureIdentity(existing));
            }
        }
    }

    private static boolean outranks(final Throwable next, final Throwable first) {
        return next instanceof Error && (!(first instanceof Error) || next instanceof VirtualMachineError && !(first instanceof VirtualMachineError));
    }

    // An unchecked DAO can report the very same SQLException through several different wrappers.
    // Compare the underlying failures on rejection too, so a wrapper never gets suppressed on its own cause.
    private static Throwable taskFailureIdentity(final Throwable failure) {
        return failure instanceof final Exception ex ? completionFailure(ex, false) : failure;
    }

    private static boolean alreadySuppressedBy(final Throwable target, final Throwable secondary, final Throwable identity) {
        for (final Throwable existing : target.getSuppressed()) {
            if (existing == secondary) {
                return true;
            }
            if (taskFailureIdentity(existing) == identity) {
                if (secondary != identity) {
                    transferSuppressed((Exception) secondary, identity);
                }
                return true;
            }
        }

        return false;
    }

    // Promotions and rejected submissions have no accumulating index of their own.
    private static void suppressOnce(final Throwable primary, final Throwable secondary) {
        suppressOnce(primary, primary, secondary);
    }

    private static void suppressOnce(final Throwable carrier, final Throwable unwrapped, final Throwable secondary) {
        final Throwable failure = taskFailureIdentity(secondary);
        if (alreadySuppressedBy(carrier, secondary, failure)) {
            return;
        }
        // WHY: when promoting a carrier wrapping an Error (carrier != unwrapped), the unwrapped
        // failure may already suppress secondary under a different wrapper; check unwrapped too
        // so cleanup failures on secondary transfer to its identity without duplicating it.
        if (unwrapped != carrier && alreadySuppressedBy(unwrapped, secondary, failure)) {
            return;
        }

        carrier.addSuppressed(secondary);
    }

    /**
     * Copies the suppressed exceptions of {@code source}, and of every wrapper in its cause chain above {@code target}
     * (or above the cause of {@code target}, when {@code target} wraps an exception of that chain), onto {@code target},
     * so failures retained on the wrappers are not lost when {@code target} is thrown in their place. They are copied
     * outermost wrapper first. {@code target} itself and exceptions it already suppresses are skipped, and each failure
     * is copied once. When neither {@code target} nor its cause is found in the (depth-bounded) cause chain of
     * {@code source}, only the suppressed exceptions of {@code source} are copied.
     *
     * @param <E> the type of the target throwable
     * @param source the exception whose suppressed exceptions (and those of its unwrapped wrappers) are transferred.
     * @param target the exception that receives the suppressed exceptions and is returned.
     * @return {@code target} with the suppressed exceptions of {@code source} and of the wrappers added to it.
     */
    private static <E extends Throwable> E transferSuppressed(final Exception source, final E target) {
        // WHY: the unwrapping drops every wrapper between source and the exception thrown (an InvocationTargetException
        // around an UndeclaredThrowableException around the SQLException), not only source; a failure suppressed on an
        // intermediate wrapper (a cleanup failure attached by the task) became unreachable.
        final Throwable targetCause = target.getCause();
        Throwable end = source.getCause();
        int depth = 0;

        while (end != null && end != target && end != targetCause && depth++ < 100) {
            end = end.getCause();
        }

        final boolean endFound = end != null && (end == target || end == targetCause);
        Set<Throwable> copied = null;
        Throwable wrapper = source;

        for (int remaining = endFound ? depth + 1 : 1; remaining > 0 && wrapper != null; remaining--, wrapper = wrapper.getCause()) {
            for (final Throwable suppressed : wrapper.getSuppressed()) {
                if (copied == null) {
                    copied = Collections.newSetFromMap(new IdentityHashMap<>());
                    copied.add(target);
                    Collections.addAll(copied, target.getSuppressed());
                }

                if (copied.add(suppressed)) {
                    target.addSuppressed(suppressed);
                }
            }
        }

        return target;
    }

    /**
     * Collects the failure of a parallel join task that {@code JoinTasks.submit} awaited after the
     * submission of a later task failed, with the rule {@link TaskFailures} applies to the failures
     * of completed tasks: {@code primary} (the submission failure, or a task's {@code Error} collected before) stays primary,
     * unless the task threw an {@link Error} and {@code primary} is none, or a {@link VirtualMachineError} and {@code primary}
     * is not one. That {@code Error} is then propagated as itself (unwrapped from the carrier wrappers
     * {@link #unwrapCarrier(Throwable)} unwraps, whose suppressed failures it takes over), with {@code primary} suppressed on it.
     *
     * @param primary the submission failure or a higher-priority task error
     * @param reported the failure reported by an awaited future or an interruption while waiting
     * @return the failure to propagate, with secondary failures suppressed
     */
    static Throwable collectSubmittedTaskFailure(final Throwable primary, final Throwable reported) {
        // Preserve the failure of cleanup performed by a future even when discarding its carrier.
        final Throwable taskFailure = reported instanceof final ExecutionException ex && ex.getCause() != null ? transferSuppressed(ex, ex.getCause())
                : reported;
        final Throwable carried = taskFailureIdentity(taskFailure);

        final Throwable first = taskFailureIdentity(primary);
        if (carried == first) {
            // The task and its submitter can report one failure in different wrappers. When an
            // Error wins, transfer the submitter's cleanup failures without suppressing its carrier.
            if (carried instanceof Error && primary != carried) {
                transferSuppressed((Exception) primary, carried);
            }

            if (taskFailure != carried && taskFailure != primary) {
                transferSuppressed((Exception) taskFailure, carried);
            }

            return carried instanceof Error ? carried : primary;
        }

        if (outranks(carried, first)) {
            // Only the carrier wrappers, all of them exceptions, are unwrapped.
            final Throwable propagating = carried == taskFailure ? carried : transferSuppressed((Exception) taskFailure, carried);
            suppressOnce(propagating, primary);
            return propagating;
        }

        suppressOnce(primary, first, taskFailure);

        return primary;
    }

    /**
     * Attaches {@code secondary} to {@code primary} unless both references identify the same
     * throwable. This identity check is required because {@link Throwable#addSuppressed(Throwable)}
     * rejects self-suppression and would otherwise replace the failure being preserved.
     * A suppressed interruption from this thread restores its interrupt status.
     *
     * @param primary the failure that will be propagated
     * @param secondary the additional failure to retain
     * @throws NullPointerException if exactly one of {@code primary} and {@code secondary} is {@code null}
     */
    static void addSuppressedIfDifferent(final Throwable primary, final Throwable secondary) throws NullPointerException {
        if (primary != secondary) {
            primary.addSuppressed(secondary);
            // A rollback or an application callback can wrap an interrupt before reporting it.
            if (isLocalInterruption(secondary)) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Ends the transaction scope a DAO operation opened for itself: rolls {@code tran} back unless it was committed, and
     * keeps a failure of the operation primary over a failure of that rollback, unless the rollback failure is a
     * {@link VirtualMachineError} and the operation's failure is not one.
     *
     * @param tran the scope the operation opened, or {@code null} if it opened none (nothing is done then)
     * @param failure the failure the operation is propagating, or {@code null} if it completed normally
     * @throws RuntimeException if the rollback fails and {@code failure} is {@code null}; an {@link Error}, or a checked
     *         exception thrown without being declared (Kotlin, a sneaky throw, e.g. by the driver's rollback), is rethrown
     *         likewise, as itself. A {@code VirtualMachineError} of the rollback is also rethrown when {@code failure} is not
     *         one, with {@code failure} suppressed on it. Otherwise the rollback failure is suppressed on {@code failure}.
     *         A suppressed {@link InterruptedException} or {@link UncheckedInterruptedException} restores the thread's interrupt status.
     */
    static void rollbackIfNotCommitted(final SqlTransaction tran, final Throwable failure) throws RuntimeException {
        if (tran == null) {
            return;
        }

        try {
            tran.rollbackIfNotCommitted();
        } catch (final Throwable rollbackFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            // WHY Throwable: SqlTransaction propagates whatever the connection's rollback throws; an undeclared checked
            // exception escaped a catch of RuntimeException | Error in the operation's finally block and replaced its failure.
            if (failure == null) {
                throw rollbackFailure;
            }

            // WHY: a StackOverflowError or OutOfMemoryError of the rollback was suppressed on the operation's ordinary failure
            // (an SQLException a caller catches and retries); the library's other cleanup paths (the JdbcUtil helpers, the DAO
            // method wrap-up) let a VirtualMachineError win over a failure that is not one.
            if (rollbackFailure instanceof final VirtualMachineError vmError && !(failure instanceof VirtualMachineError)) {
                addSuppressedIfDifferent(vmError, failure);
                throw vmError;
            }

            addSuppressedIfDifferent(failure, rollbackFailure);
        }
    }

    // Connection acquisition already reports runtime failures. Only a checked failure from
    // prepareQuery(String) needs to be recovered when a checked join uses an unchecked child.
    static final class StatementPreparationFailure extends UncheckedSQLException {
        private static final long serialVersionUID = 1L;

        StatementPreparationFailure(final SQLException cause) {
            super(cause);
        }
    }

    /**
     * Prepares a join statement through the selected DAO and preserves the caller's SQL exception contract.
     *
     * @param dao the DAO used to prepare the join statement
     * @param sql the join statement
     * @param checked whether to recover a checked statement failure wrapped by an unchecked DAO
     * @return the prepared query
     * @throws SQLException if the DAO throws it directly or a checked join recovers it from the unchecked DAO
     * @throws UncheckedSQLException if the DAO reports an unchecked SQL failure that should propagate unchanged
     */
    public static PreparedQuery prepareJoinQuery(final DaoBase<?, ?> dao, final String sql, final boolean checked) throws SQLException {
        try {
            return dao.prepareQuery(sql);
        } catch (final StatementPreparationFailure e) {
            if (checked) {
                throw transferSuppressed(e, e.getCause());
            }

            throw e;
        }
    }

    /**
     * Executes a statement-building or metadata action for an unchecked DAO. A SQL failure can be
     * wrapped by Spring or a reflective proxy. When unwrapping it, retain each suppressed failure once.
     *
     * @param <R> the result type of {@code action}
     * @param action the action to execute
     * @return the result of {@code action}
     * @throws NullPointerException if {@code action} is {@code null}
     * @throws UncheckedSQLException if the action fails with a SQL-related exception (an existing
     *         {@code UncheckedSQLException} is rethrown as itself); other runtime failures and errors are propagated, and an
     *         undeclared checked exception is converted to a runtime exception (an {@link InterruptedException} thrown on
     *         this thread to an {@link UncheckedInterruptedException}, restoring the interrupt status)
     */
    public static <R> R uncheckedSql(final Throwables.Supplier<R, SQLException> action) throws NullPointerException, UncheckedSQLException {
        try {
            return action.get();
        } catch (final Exception e) {
            // callInterrupt = true: unlike a future's failure, an InterruptedException here (sneaky, or wrapped in the
            // UndeclaredThrowableException of a DAO proxy) was thrown on this thread; sharing the futures conversion lost
            // its interrupt status.
            throwUnchecked(e, true);
            throw new AssertionError("Unreachable: throwUnchecked always throws");
        }
    }
}
