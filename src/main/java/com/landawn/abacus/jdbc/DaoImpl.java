/*
 * Copyright (c) 2019, Haiyang Li.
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

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.SequencedCollection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoSqlLiterals.LiteralContext;
import com.landawn.abacus.jdbc.Jdbc.BiParametersSetter;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.HandlerFactory;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.DollarQuoteMode;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Handlers;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.SqlSource;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.NonUpdateDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.JsonParser;
import com.landawn.abacus.parser.KryoParser;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.condition.AbstractBetween;
import com.landawn.abacus.query.condition.AbstractIn;
import com.landawn.abacus.query.condition.AbstractInSubQuery;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Cell;
import com.landawn.abacus.query.condition.ComposableCell;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.Array;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Dates;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ExceptionUtil;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Immutable;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Numbers;
import com.landawn.abacus.util.RegExUtil;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Seq;
import com.landawn.abacus.util.Splitter;
import com.landawn.abacus.util.Splitter.MapSplitter;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Suppliers;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.Tuple.Tuple4;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.function.BiConsumer;
import com.landawn.abacus.util.function.BiFunction;
import com.landawn.abacus.util.function.Function;
import com.landawn.abacus.util.function.IntFunction;
import com.landawn.abacus.util.function.LongFunction;
import com.landawn.abacus.util.function.Predicate;
import com.landawn.abacus.util.function.Supplier;
import com.landawn.abacus.util.function.TriFunction;
import com.landawn.abacus.util.stream.BaseStream;
import com.landawn.abacus.util.stream.Stream;

/**
 * Builds and pools the JDBC proxies returned by {@link JdbcUtil#createDao(Class, javax.sql.DataSource)}.
 *
 * <p>At proxy creation, each method is mapped to an invoker for a built-in DAO operation, an interface
 * default method or a custom {@link Query}. Custom queries can supply the operation explicitly through
 * {@link QueryOperation} or let the SQL and method signature determine it. The invoker resolves parameter
 * binding, row mapping and optional transaction, cache, logging and handler behavior once per method.
 * SQL with dynamic fragments is expanded for each invocation.</p>
 *
 * <p>The proxy pool and join metadata caches are shared across threads. Handler nesting and transaction
 * participation are tracked on the invoking thread. A proxy remains usable after eviction from the pool.</p>
 *
 * @see Dao
 * @see CrudDao
 * @see JdbcUtil#createDao(Class, javax.sql.DataSource)
 * @see Query
 * @see Transactional
 * @see CacheResult
 */
@Internal
@SuppressWarnings({ "deprecation", "java:S1192", "resource", "unused" })
final class DaoImpl {

    /**
     * Executes a validated CRUD update or delete. A multi-row operation reuses one statement and one transaction.
     *
     * @param dao the DAO that supplies the transaction's data source
     * @param prepare creates the query after the transaction has started for a multi-row batch
     * @param rows the nonempty collection of entities or identifiers
     * @param batchSize maximum rows per JDBC batch
     * @param setter custom binder for each row, or {@code null} to use the query's named bindings
     * @return the total reported update count
     * @throws SQLException if preparing, binding or executing the statement fails
     * @throws ArithmeticException if the count overflows an {@code int}
     */
    private static int executeNamedBatchUpdate(final DaoBase<?, ?> dao, final Throwables.Supplier<NamedQuery, SQLException> prepare, final Collection<?> rows,
            final int batchSize, final Jdbc.BiParametersSetter<NamedQuery, Object> setter) throws SQLException {
        if (rows.size() == 1) {
            final NamedQuery query = prepare.get();
            return Numbers
                    .toIntExact(sumUpdateCounts((setter == null ? query.addBatchParameters(rows) : query.addBatchParameters(rows, setter)).batchUpdate()));
        }

        return inBatchTransaction(dao, () -> JdbcFailures.useAndClose(prepare.get().closeAfterExecution(false), query -> {
            final Seq<?, SQLException> parameters = Seq.of(rows);
            final long total = parameters.split(batchSize)
                    .sumLong(chunk -> sumUpdateCounts(
                            (setter == null ? query.addBatchParameters(chunk) : query.addBatchParameters(chunk, setter)).batchUpdate()));
            // Narrow before committing so a count overflow rolls back every chunk.
            return Numbers.toIntExact(total);
        }));
    }

    private static void executeNamedBatchSave(final DaoBase<?, ?> dao, final Throwables.Supplier<NamedQuery, SQLException> prepare,
            final Collection<?> entities, final int batchSize) throws SQLException {
        if (entities.size() == 1) {
            prepare.get().addBatchParameters(entities).batchUpdate();
            return;
        }

        inBatchTransaction(dao, () -> JdbcFailures.useAndClose(prepare.get().closeAfterExecution(false), query -> {
            // A save has no count to return, so don't sum or narrow the driver's update counts.
            Stream.of(entities).split(batchSize).forEach(chunk -> query.addBatchParameters(chunk).batchUpdate());
            return null;
        }));
    }

    // Even one JDBC batch can contain several writes. Enlist them together, including in a caller's Spring transaction.
    // Close reusable queries before committing, retaining an execution failure if a driver repeats it on close.
    private static <T> T inBatchTransaction(final DaoBase<?, ?> dao, final Throwables.Supplier<T, SQLException> operation) throws SQLException {
        final javax.sql.DataSource source = dao.dataSource();
        return DaoUtil.withPinnedDataSource(dao, source, () -> runBatchTransaction(source, operation));
    }

    private static <T, E extends Throwable> T withPinnedDataSourceIfPresent(final DaoBase<?, ?> dao, final javax.sql.DataSource source,
            final Throwables.Supplier<T, E> operation) throws E {
        return source == null || DaoUtil.pinnedDataSource(dao) == source ? operation.get() : DaoUtil.withPinnedDataSource(dao, source, operation);
    }

    /**
     * Bypass result caching for all nested reads inside a refresh, an upsert decision or a joined read.
     * Only the outermost call binds and removes the flag.
     */
    private static final ThreadLocal<Boolean> cacheBypassed_TL = new ThreadLocal<>();

    @SuppressWarnings("rawtypes")
    private static Object withoutCachedReads(final DaoBase proxy, final Object[] args, final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body)
            throws Throwable {
        if (cacheBypassed_TL.get() != null) {
            return body.apply(proxy, args);
        }
        cacheBypassed_TL.set(Boolean.TRUE);
        try {
            return body.apply(proxy, args);
        } finally {
            cacheBypassed_TL.remove();
        }
    }

    /**
     * Shared JSON serialization configuration for {@link Dataset} values in JSON cache copies, preserving column types
     * across round trips (e.g., preventing {@code BIGINT} values from deserializing back as {@code Integer}).
     */
    private static final com.landawn.abacus.parser.JsonSerConfig DATASET_JSON_SER_CONFIG = com.landawn.abacus.parser.JsonSerConfig.create()
            .setWriteColumnType(true);

    /**
     * Caches the mapped (non-transient, non-joined) column property names per entity class for write-target validation.
     * Matches {@code DaoUtil.mappedProperty} so {@code @Transient} and {@code @JoinedBy} properties are rejected up front
     * while mapped {@code @ReadOnly}/{@code @NonUpdatable} columns remain accepted when explicitly requested.
     */
    private static final ClassValue<Set<String>> MAPPED_COLUMNS = new ClassValue<>() {
        @Override
        protected Set<String> computeValue(final Class<?> type) {
            return Set.copyOf(JdbcUtil.getSelectPropNames(type));
        }
    };

    private static <T> T runBatchTransaction(final javax.sql.DataSource source, final Throwables.Supplier<T, SQLException> operation) throws SQLException {
        final SqlTransaction tran = JdbcUtil.beginTransaction(source);
        Throwable failure = null;

        try {
            final T result = operation.get();
            tran.commit();
            return result;
        } catch (final Throwable e) { //NOSONAR
            failure = e;
            throw e;
        } finally {
            JdbcUtil.rollbackAfterTransactionCommand(tran, failure);
        }
    }

    // Preserve write order across changes of INSERT shape. A run can span several full chunks, so finish
    // its key pairing even when the last chunk was already flushed at the batch-size boundary.
    private static void executeMixedBatch(final Collection<?> entities, final int batchSize, final Predicate<Object> hasDefaultId,
            final Throwables.Supplier<NamedQuery, SQLException> withoutId, final Throwables.Supplier<NamedQuery, SQLException> withId,
            final Throwables.BiConsumer<NamedQuery, List<Object>, SQLException> writeChunk, final Runnable finishRun) throws SQLException {
        JdbcFailures.useAndClose(withoutId.get().closeAfterExecution(false),
                withoutIdQuery -> JdbcFailures.useAndClose(withId.get().closeAfterExecution(false), withIdQuery -> {
                    final List<Object> chunk = new ArrayList<>(Math.min(batchSize, entities.size()));
                    NamedQuery current = null;

                    for (final Object entity : entities) {
                        final NamedQuery next = hasDefaultId.test(entity) ? withoutIdQuery : withIdQuery;
                        if (current != null && current != next) {
                            if (!chunk.isEmpty()) {
                                writeChunk.accept(current, chunk);
                                chunk.clear();
                            }
                            if (finishRun != null) {
                                finishRun.run();
                            }
                        }

                        current = next;
                        chunk.add(entity);
                        if (chunk.size() == batchSize) {
                            writeChunk.accept(current, chunk);
                            chunk.clear();
                        }
                    }

                    if (!chunk.isEmpty()) {
                        writeChunk.accept(current, chunk);
                    }
                    if (finishRun != null) {
                        finishRun.run();
                    }
                    return null;
                }));
    }

    private static long executeUpdateChunk(final AbstractQuery<?, ?> query, final Collection<?> rows,
            final Jdbc.BiParametersSetter<? super AbstractQuery<?, ?>, Object> singleParameterSetter, final boolean large) throws SQLException {
        if (singleParameterSetter == null) {
            query.addBatchParameters(rows);
        } else {
            query.addBatchParameters(rows, singleParameterSetter);
        }

        return large ? sumUpdateCounts(query.largeBatchUpdate()) : sumUpdateCounts(query.batchUpdate());
    }

    /**
     * Prevents instantiation; this is a utility class with only static members.
     */
    private DaoImpl() {
        // utility class - prevent instantiation.
    }

    /** Literal {@code "1"} used as the selected column in generated exists queries. */
    private static final String _1 = "1";

    /** Shared JSON parser used to serialize/deserialize cached query results when JSON cache serialization applies. */
    private static final JsonParser jsonParser = ParserFactory.createJsonParser();

    /**
     * Lazily explains why Kryo is unavailable. The probe runs on the first KRYO failure rather than
     * during class initialization, so a classloader or runtime that rejects the probe can only affect a KRYO caller,
     * never DAO creation or the JSON/NONE cache paths.
     */
    private static final class KryoUnavailability {
        static final String REASON = describeKryoUnavailability();
    }

    /**
     * Marks whether the current thread is already executing inside a DAO method invocation, so nested DAO calls
     * can be distinguished from outermost ones (e.g. for {@code @Handler} invocation semantics).
     */
    static final ThreadLocal<Boolean> isInDaoMethod_TL = new ThreadLocal<>();

    // Active only while an opted-in cached invocation executes; explicit method policies still apply.
    private static final ThreadLocal<Boolean> suppressInheritedResultCaching_TL = new ThreadLocal<>();

    /**
     * Default maximum number of DAO proxies kept in {@link #daoPool}.
     */
    static final int DEFAULT_DAO_POOL_CAPACITY = 4096;

    /**
     * Maximum number of DAO proxies kept in {@link #daoPool}; only tests change it. Read under the
     * {@link #daoPoolQueue} monitor.
     */
    private static int daoPoolCapacity = DEFAULT_DAO_POOL_CAPACITY;

    /**
     * Process-wide cache of created DAO proxies keyed by {@link DaoCacheKey}; repeated creation requests with the
     * same configuration return the same proxy instance while it stays cached. The cache holds at most
     * {@link #daoPoolCapacity} proxies, so that DAOs created for short-lived data sources (or other per-call
     * configuration objects) cannot accumulate: hits are lock-free and mark the entry as recently used, and a full
     * cache gives each recently used entry one second chance before evicting in insertion order (the policy of
     * JoinInfo's bounded metadata cache). An evicted proxy keeps working for whoever holds it; see
     * {@link #releaseEvictedDao(PooledDao)} for what its eviction releases. Every change is made under the
     * {@link #daoPoolQueue} monitor.
     */
    private static final Map<DaoCacheKey, PooledDao> daoPool = new ConcurrentHashMap<>();

    /**
     * Insertion order of the entries of {@link #daoPool}. Its monitor guards this queue and every change to
     * {@code daoPool}, so both always hold the same entries.
     */
    private static final ArrayDeque<PooledDao> daoPoolQueue = new ArrayDeque<>();

    /**
     * Whether a registering thread has taken responsibility for the capacity warning, guarded by the {@link #daoPoolQueue} monitor.
     */
    private static boolean daoPoolCapacityWarned;

    /**
     * Supplies distinct tokens for DAO proxies, routed data sources, JDBC binding types and enum constants in result-cache keys.
     */
    private static final AtomicLong daoIdSequence = new AtomicLong();

    /**
     * Stable identity tokens for objects that must not be kept alive by the cache. Two application-defined data
     * sources or converters may compare equal yet select different rows. Looking up a known object avoids the registration lock
     * and allocates no weak reference. Only a newly seen object is registered under this object's monitor.
     *
     * @param <T> the objects sharing this namespace
     */
    static final class CacheIdentityTokens<T> {
        private final String prefix;
        private final WeakIdentityConcurrentMap<String> ids = new WeakIdentityConcurrentMap<>();

        CacheIdentityTokens(final String prefix) {
            this.prefix = prefix;
        }

        /**
         * Returns a token unique to this instance, registering it on first use.
         *
         * @param target the non-null object to identify
         * @return the token, stable while the object is live
         */
        String get(final T target) {
            final String id = ids.get(Objects.requireNonNull(target, "target"));

            return id != null ? id : register(target);
        }

        private synchronized String register(final T target) {
            String id = ids.get(target);

            if (id == null) {
                // Never recycle tokens. Entries can outlive their sources in an application-owned cache.
                id = prefix + "/" + daoIdSequence.incrementAndGet();
                ids.put(target, id);
            }

            return id;
        }

        /**
         * Returns the number of registered tokens, including those of collected objects not yet expunged.
         *
         * @return the number of entries
         */
        int size() {
            return ids.size();
        }
    }

    /**
     * An entry of {@link #daoPool}: a registered DAO proxy and what its creation allocated or registered for it, so
     * that its eviction can release them without calling the proxy.
     */
    @SuppressWarnings("rawtypes")
    private static final class PooledDao {
        final DaoCacheKey key;
        final DaoBase dao;
        final Class<?> daoInterface;
        final Class<?> entityClass;
        /** The cache {@code createDao} created for the proxy (it is released with the proxy), or {@code null}. */
        final Jdbc.DaoCache createdCache;
        final Logger daoLogger;
        /**
         * Whether the DAO interface overrides {@code dataSource()}: determined once, as join-DAO resolution checks it for every
         * candidate on every scan (see {@code isDataSourceOverridden}).
         */
        final boolean dataSourceOverridden;
        final boolean targetEntityClassOverridden;
        // Set by pool hits and cleared by eviction scans; a lost update only changes which entry is evicted.
        volatile boolean recentlyUsed;

        PooledDao(final DaoCacheKey key, final DaoBase dao, final Class<?> daoInterface, final Class<?> entityClass, final Jdbc.DaoCache createdCache,
                final Logger daoLogger, final boolean dataSourceOverridden, final boolean targetEntityClassOverridden) {
            this.key = key;
            this.dao = dao;
            this.daoInterface = daoInterface;
            this.entityClass = entityClass;
            this.createdCache = createdCache;
            this.daoLogger = daoLogger;
            this.dataSourceOverridden = dataSourceOverridden;
            this.targetEntityClassOverridden = targetEntityClassOverridden;
        }
    }

    /**
     * Closes the caches that {@code createDao} created for evicted proxies once those proxies are unreachable. Created
     * on the first such eviction only.
     */
    private static final class EvictedDaoCacheCleaner {
        static final java.lang.ref.Cleaner CLEANER = java.lang.ref.Cleaner.create();
    }

    /**
     * Collision-safe key for the process-wide DAO proxy pool. Dependencies deliberately use
     * reference identity: two distinct data sources, mappers, caches, or executors must never
     * share a proxy merely because their identity hash codes collide.
     */
    private static final class DaoCacheKey {
        /** The DAO interface the proxy implements; compared by reference identity. */
        private final Class<?> daoInterface;
        /** The target table name override, or {@code null} when the table name is derived from the entity class. */
        private final String targetTableName;
        /** The data source backing the DAO; compared by reference identity. */
        private final Object dataSource;
        /** An explicitly supplied DSL (by identity) or the value of a custom dialect passed to the dialect overload. */
        private final Object dslKey;
        /** A dialect's optional application callback, compared by identity like the other supplied dependencies. */
        private final Object parameterHandler;
        /** The SQL mapper holding pre-defined SQL statements, or {@code null}; compared by reference identity. */
        private final Object sqlMapper;
        /** The DAO cache, or {@code null}; compared by reference identity. */
        private final Object daoCache;
        /** The executor for asynchronous operations, or {@code null}; compared by reference identity. */
        private final Object executor;

        private final int hash;

        DaoCacheKey(final Class<?> daoInterface, final String targetTableName, final Object dataSource, final Object dslKey, final Object sqlMapper,
                final Object daoCache, final Object executor) {
            this.daoInterface = daoInterface;
            this.targetTableName = targetTableName;
            this.dataSource = dataSource;
            // SqlDialect.equals/hashCode delegate to its named-parameter handler. Never run that application
            // code under the pool lock. A failure during publication can strand a new cache and join metadata.
            if (dslKey instanceof final SqlDialect dialect && dialect.namedParameterHandler() != null) {
                this.dslKey = dialect.toBuilder().namedParameterHandler(null).build();
                parameterHandler = dialect.namedParameterHandler();
            } else {
                this.dslKey = dslKey;
                parameterHandler = null;
            }
            this.sqlMapper = sqlMapper;
            this.daoCache = daoCache;
            this.executor = executor;

            int result = System.identityHashCode(daoInterface);
            result = 31 * result + Objects.hashCode(targetTableName);
            result = 31 * result + System.identityHashCode(dataSource);
            result = 31 * result + (this.dslKey instanceof SqlDialect ? this.dslKey.hashCode() : System.identityHashCode(this.dslKey));
            result = 31 * result + System.identityHashCode(parameterHandler);
            result = 31 * result + System.identityHashCode(sqlMapper);
            result = 31 * result + System.identityHashCode(daoCache);
            hash = 31 * result + System.identityHashCode(executor);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }

            if (!(obj instanceof DaoCacheKey other)) {
                return false;
            }

            return daoInterface == other.daoInterface && Objects.equals(targetTableName, other.targetTableName) && dataSource == other.dataSource
                    && sqlMapper == other.sqlMapper && daoCache == other.daoCache && executor == other.executor && parameterHandler == other.parameterHandler
                    && (dslKey == other.dslKey || dslKey instanceof SqlDialect && dslKey.equals(other.dslKey));
        }
    }

    /** Identity key for the caches used while resolving DAOs for joined entities. */
    static final class JoinEntityDaoCacheKey {
        private final Object entityClass;
        private final Object dataSource;
        private final boolean forDelete;
        private final int hash;

        JoinEntityDaoCacheKey(final Class<?> entityClass, final javax.sql.DataSource dataSource, final boolean forDelete) {
            this(entityClass, dataSource, forDelete,
                    31 * (31 * System.identityHashCode(entityClass) + System.identityHashCode(dataSource)) + Boolean.hashCode(forDelete));
        }

        private JoinEntityDaoCacheKey(final Object entityClass, final Object dataSource, final boolean forDelete, final int hash) {
            this.entityClass = entityClass;
            this.dataSource = dataSource;
            this.forDelete = forDelete;
            this.hash = hash;
        }

        // The positive cache retains a fixed DAO anyway. Only misses need weak targets. Either
        // a routed pool or a joined class may belong to an application that is later unloaded.
        JoinEntityDaoCacheKey weakCopy() {
            return new JoinEntityDaoCacheKey(weakTarget(entityClass), weakTarget(dataSource), forDelete, hash);
        }

        private static Object weakTarget(final Object target) {
            return target == null || target instanceof WeakTarget ? target : new WeakTarget(target);
        }

        // A DataSource can itself extend WeakReference. Unwrap only the references created here.
        private static final class WeakTarget extends java.lang.ref.WeakReference<Object> {
            WeakTarget(final Object target) {
                super(target);
            }
        }

        private static boolean sameTarget(final Object left, final Object right) {
            if (left == right) {
                return true;
            }

            final Object target = left instanceof final WeakTarget first ? first.get() : left;
            // A cleared reference cannot match another cleared reference or a null data source.
            return target != null && target == (right instanceof final WeakTarget second ? second.get() : right);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            return this == obj || obj instanceof final JoinEntityDaoCacheKey other && hash == other.hash && forDelete == other.forDelete
                    && sameTarget(entityClass, other.entityClass) && sameTarget(dataSource, other.dataSource);
        }
    }

    /**
     * Resolves an abstract method's SQL and applies any execution settings from a mapped statement.
     * A single token in {@link Query#value()} can name an entry just like {@link Query#id()}.
     */
    static QueryInfo resolveQuery(final Query query, final SqlMapper sqlMapper) {
        // Annotation accessors clone array-valued elements on every read.
        final String[] values = query.value();
        final String[] ids = query.id();
        int queryTimeout = query.queryTimeoutSeconds();
        int fetchSize = query.fetchSize();
        int batchSize = query.batchSize();
        String sql = N.notEmpty(values) ? Strings.trim(values[0]) : null;

        if (N.notEmpty(values) == N.notEmpty(ids)) {
            throw new IllegalArgumentException("Sql script and id both are empty or both are not empty: " + Strings.concat(sql, ", ", ids));
        }

        if (N.anyMatch(ids, it -> !RegExUtil.JAVA_IDENTIFIER_MATCHER.matcher(it).matches())) {
            throw new IllegalArgumentException("Invalid query identifiers. Query IDs don't match Java identifier specification: "
                    + Stream.of(ids).filter(it -> !RegExUtil.JAVA_IDENTIFIER_MATCHER.matcher(it).matches()).toList());
        }

        final String id = N.notEmpty(ids) ? ids[0] : (Strings.isEmpty(sql) || Strings.containsWhitespace(sql) ? null : sql);
        final ParsedSql parsedSql = sqlMapper == null || id == null ? null : sqlMapper.get(id);

        if (parsedSql != null || N.notEmpty(ids)) {
            if (parsedSql == null || Strings.isEmpty(parsedSql.parameterizedSql())) {
                throw new IllegalArgumentException("No predefined SQL found by id: " + id);
            }

            sql = mappedSql(parsedSql);

            final Map<String, String> attrs = sqlMapper.attributes(id);

            if (N.notEmpty(attrs)) {
                final String timeoutVal = attrs.get(SqlMapper.TIMEOUT);
                if (timeoutVal != null) {
                    queryTimeout = Numbers.toInt(timeoutVal);
                }

                final String fetchSizeVal = attrs.get(SqlMapper.FETCH_SIZE);
                if (fetchSizeVal != null) {
                    fetchSize = Numbers.toInt(fetchSizeVal);
                }

                final String batchSizeVal = attrs.get(SqlMapper.BATCH_SIZE);
                if (batchSizeVal != null) {
                    batchSize = Numbers.toInt(batchSizeVal);
                }
            }
        }

        // A CTE or parenthesized SELECT can also return a number. Parse before choosing the execution path.
        final String trimmedSql = normalizeQuerySql(sql);
        final boolean isSelect = SqlParser.isSelectQuery(trimmedSql);
        final boolean isInsert = SqlParser.isInsertQuery(trimmedSql);

        // Pass the original SQL to QueryInfo, which strips one trailing semicolon itself.
        return new QueryInfo(sql, parsedSql, queryTimeout, fetchSize, query.batch(), batchSize, query.op(), query.collectionAsSingleParameter(),
                query.injectCurrentTimeParameters(), isSelect, isInsert, query.procedure(), query.fragmentsContainNamedParameters());
    }

    /**
     * Trims leading and trailing whitespace and strips at most one trailing semicolon, trimming again afterwards. The
     * semicolon ending a procedural block (see {@link #isProceduralBlock(String)}) is kept.
     */
    private static String normalizeQuerySql(final String sql) {
        if (sql == null) {
            return null;
        }

        final String trimmed = Strings.trim(sql);

        if (!trimmed.endsWith(";")) {
            return trimmed;
        }

        final String withoutSemicolon = Strings.trim(trimmed.substring(0, trimmed.length() - 1));

        // WHY: the ';' after the END of a PL/SQL block is part of the block, not a statement separator: Oracle rejects an
        // anonymous block sent as "BEGIN p(?); END" (PLS-00103).
        return isProceduralBlock(withoutSemicolon) ? trimmed : withoutSemicolon;
    }

    /**
     * Returns the SQL of a {@link SqlMapper} entry to execute: its parameterized form, or, for a procedural block ending
     * with a semicolon, the original text normalized as inline {@code @Query} SQL is (see {@link #normalizeQuerySql(String)}).
     *
     * <p>WHY: {@link ParsedSql#parameterizedSql()} strips every trailing semicolon, also the one ending a block, and
     * converts no parameters in a block (its first keyword is no data operation), so the original text differs from it
     * only by its trailing semicolons. The block is tested after normalization, which strips at most one semicolon:
     * {@code "BEGIN p(?); END;;"} runs as {@code "BEGIN p(?); END;"}, as inline; tested on the text before only its last
     * semicolon, it was no block and ran as {@code "BEGIN p(?); END"} (PLS-00103).</p>
     */
    private static String mappedSql(final ParsedSql parsedSql) {
        final String normalized = normalizeQuerySql(parsedSql.originalSql());

        return normalized.endsWith(";") && isProceduralBlock(Strings.trim(normalized.substring(0, normalized.length() - 1))) ? normalized
                : parsedSql.parameterizedSql();
    }

    /**
     * Tells whether {@code sql} (the text before its trailing semicolon) is a procedural block: its first keyword,
     * after whitespace, comments and any Oracle block labels ({@code <<outer>>}), is {@code BEGIN} or {@code DECLARE},
     * and it ends with the word {@code END}, optionally followed by one block label ({@code END my_block}). A PostgreSQL
     * {@code BEGIN} or {@code BEGIN TRANSACTION} is not a block.
     *
     * <p>A stored-program definition ({@code CREATE [OR REPLACE] PROCEDURE/FUNCTION/PACKAGE/TRIGGER ... END;}) is
     * deliberately no block: such definitions end differently per database (a PostgreSQL body ends with
     * {@code $$ LANGUAGE ...}, a MySQL one may be a single statement), and a semicolon kept after one is not accepted
     * uniformly by every driver, so it loses its semicolon as other SQL does (see {@code Query#value()}).</p>
     *
     * <p>The semicolon of a block is kept on every database, and none is added: a block for a driver that rejects the
     * final semicolon is written without it.</p>
     */
    private static boolean isProceduralBlock(final String sql) {
        final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);

        if (!cursor.next()) {
            return false;
        }

        // WHY: an Oracle block may be labelled ("<<outer>> BEGIN ... END outer"); the tokenizer yields "<<", the label
        // and ">>" as separate tokens. No SQL statement starts with "<<", so the labels cannot hide another statement.
        while ("<<".equals(cursor.token())) {
            if (!cursor.next() || !isBlockLabel(cursor.token()) || !cursor.next() || !">>".equals(cursor.token()) || !cursor.next()) {
                return false;
            }
        }

        if (!("BEGIN".equalsIgnoreCase(cursor.token()) || "DECLARE".equalsIgnoreCase(cursor.token()))) {
            return false;
        }

        String last = null;
        String beforeLast = null;

        while (cursor.next()) {
            beforeLast = last;
            last = cursor.token();
        }

        return "END".equalsIgnoreCase(last) || ("END".equalsIgnoreCase(beforeLast) && isBlockLabel(last));
    }

    /** Tells whether {@code token} may be a block label after {@code END}: a plain or double-quoted identifier. */
    private static boolean isBlockLabel(final String token) {
        final char first = token.charAt(0);

        return first == '"' || first == '_' || Character.isLetter(first);
    }

    /**
     * Final primitive optional types whose instances hold only a primitive value and a presence flag,
     * making them deeply immutable regardless of presence.
     */
    private static final Set<Class<?>> PRIMITIVE_OPTIONAL_TYPES = Set.of(u.OptionalBoolean.class, u.OptionalChar.class, u.OptionalByte.class,
            u.OptionalShort.class, u.OptionalInt.class, u.OptionalLong.class, u.OptionalFloat.class, u.OptionalDouble.class, java.util.OptionalInt.class,
            java.util.OptionalLong.class, java.util.OptionalDouble.class);

    /**
     * Supported single-value holder types (the {@code u.Optional}/{@code u.Nullable} family and the
     * {@code java.util.Optional} family) recognized by {@link #isSingleReturnType(Class)}.
     */
    private static final Set<Class<?>> OPTIONAL_VALUE_HOLDER_TYPES = Set.of(u.Nullable.class, u.Optional.class, u.OptionalBoolean.class, u.OptionalChar.class,
            u.OptionalByte.class, u.OptionalShort.class, u.OptionalInt.class, u.OptionalLong.class, u.OptionalFloat.class, u.OptionalDouble.class,
            java.util.Optional.class, java.util.OptionalInt.class, java.util.OptionalLong.class, java.util.OptionalDouble.class);

    /**
     * Returns the arguments to serialize for a result-cache key. A typed parameter's conversion is transient.
     * A condition rendered as text can also lose distinctions such as an enum's identity or a date's fractional
     * seconds. Supply those details to the key serializer only. Handlers and custom caches receive the original
     * arguments. If a typed value has no reliable representation, the invocation bypasses the cache.
     *
     * @param args the non-null invocation arguments
     * @return the original arguments or a snapshot with a binding discriminator, or {@code null} to skip caching
     */
    static Object[] cacheKeyArguments(final Object[] args) {
        final boolean json = !ParserFactory.isKryoParserAvailable();
        final List<Object> jsonArgs = json && args.length > 0 ? new ArrayList<>(args.length + 1) : null;
        CacheKeyBindings bindings = null;

        for (int i = 0; i < args.length; i++) {
            // Rendering a reader or binary stream for a key can consume it before JDBC binds it.
            if (isCacheResource(args[i])) {
                return null;
            }
            if (json || args[i] instanceof Condition || args[i] instanceof DaoUtil.TypedParameter) {
                if (bindings == null) {
                    bindings = new CacheKeyBindings(json);
                }

                bindings.argument = i;
                bindings.position = 0;
                if (!bindings.collect(args[i], 0, jsonArgs)) {
                    return null;
                }
            }
        }

        if (bindings == null || bindings.signature == null) {
            return args;
        }

        if (jsonArgs != null) {
            jsonArgs.add(bindings.signature.toString());
            return jsonArgs.toArray();
        }

        final Object[] keyArgs = Arrays.copyOf(args, args.length + 1, Object[].class);
        keyArgs[args.length] = bindings.signature.toString();
        return keyArgs;
    }

    /** A caller can consume, close, free or dereference these values. A JDBC {@link java.sql.Ref} can even be updated in place. */
    private static boolean isCacheResource(final Object value) {
        return value instanceof java.io.InputStream || value instanceof java.io.Reader || value instanceof java.sql.Statement || value instanceof Connection
                || value instanceof java.sql.Ref || JdbcUtil.isResultHandle(value);
    }

    /** Supplements the argument serializer without invoking custom converters or reading application bean properties. */
    private static final class CacheKeyBindings {
        private static final int MAX_NESTING = 16;
        private static final int MAX_VALUES = 65_536;
        private static final CacheIdentityTokens<Object> identities = new CacheIdentityTokens<>("");

        // A composite ID bean can contain two timestamps within the same millisecond. JSON writes their
        // properties identically. Inspect only declared property types, once per class, so key discovery
        // never has to call application getters twice or recursively walk an arbitrary object graph.
        private static final ClassValue<Boolean> safeJsonBeanKeys = new ClassValue<>() {
            @Override
            protected Boolean computeValue(final Class<?> type) {
                // WHY: Non-bean types (e.g., Pair/Tuple/Holder/AtomicReference or arbitrary POJOs without bean
                // metadata) cannot be verified by declared property inspection and may carry lossy or mutable state.
                if (!N.typeOf(type).isBean()) {
                    return false;
                }

                // An ignored field or a rounded number can still be a bound parameter. Equal JSON
                // in that case does not mean equal JDBC inputs, even for an all-scalar ID bean.
                final BeanInfo beanInfo;
                try {
                    beanInfo = ParserUtil.getBeanInfo(type);
                } catch (final IllegalArgumentException | UnsupportedOperationException e) {
                    // WHY: Beans declaring unmappable or polymorphic property types (e.g., raw Enum or Enum<?>)
                    // cannot be introspected by ParserUtil.getBeanInfo; mark them unsafe for JSON cache keys
                    // rather than crashing key collection.
                    return false;
                }
                final JsonXmlConfig config = beanInfo.getAnnotation(JsonXmlConfig.class);
                if (config != null && (config.ignoredFields().length != 0 || !config.numberFormat().isEmpty() || !config.dateFormat().isEmpty())) {
                    return false;
                }

                for (final PropInfo property : beanInfo.propInfoList) {
                    if (!isSimpleScalar(property.clazz) || property.isTransient || hasLossyJsonMapping(property)
                            || (Enum.class.isAssignableFrom(property.clazz) && !isSafeJsonEnumProperty(property.clazz))) {
                        return false;
                    }
                }

                return true;
            }
        };

        private static boolean isSafeJsonEnumProperty(final Class<?> enumType) {
            // WHY: Reject polymorphic Enum.class (distinct enum types with same constant name collide in JSON),
            // enums with @JsonXmlConfig, and enums/constants overriding Enum.toString() (distinct constants may
            // serialize identically).
            if (!enumType.isEnum() || enumType.isAnnotationPresent(JsonXmlConfig.class)) {
                return false;
            }

            try {
                if (enumType.getMethod("toString").getDeclaringClass() != Enum.class) {
                    return false;
                }

                final Object[] constants = enumType.getEnumConstants();
                if (constants != null) {
                    for (final Object constant : constants) {
                        if (constant.getClass() != enumType && constant.getClass().getMethod("toString").getDeclaringClass() != Enum.class) {
                            return false;
                        }
                    }
                }
            } catch (final NoSuchMethodException | SecurityException e) {
                return false;
            }

            return true;
        }

        private static boolean hasLossyJsonMapping(final PropInfo property) {
            final JsonXmlField field = property.getAnnotation(JsonXmlField.class);
            if (field != null && (field.ignore() || field.direction() == JsonXmlField.Direction.DESERIALIZE_ONLY || field.isJsonRawValue()
                    || !field.numberFormat().isEmpty() || !field.dateFormat().isEmpty() || !field.type().isEmpty())) {
                return true;
            }

            // The parser also honors optional Jackson and Fastjson annotations. Keep those
            // libraries optional and leave their custom inclusion and format rules to the parser.
            return property.annotations.keySet().stream().anyMatch(annotation -> switch (annotation.getName()) {
                case "com.fasterxml.jackson.annotation.JsonIgnore", "com.fasterxml.jackson.annotation.JsonFormat", "com.fasterxml.jackson.annotation.JsonRawValue", "com.alibaba.fastjson2.annotation.JSONField" -> true;
                default -> false;
            });
        }

        private final boolean json;
        private StringBuilder signature;
        private Class<?> previousJsonType;
        private int jsonPosition;
        private int argument;
        private int position;
        private int remaining = MAX_VALUES;

        CacheKeyBindings(final boolean json) {
            this.json = json;
            signature = json ? new StringBuilder() : null;
        }

        // JSON loses the type of a number, the component class of an array, and the original type of
        // a map key. Record changes in runtime type in traversal order. A list of thousands of Long
        // IDs only needs a token for the list and one for its elements. Tokens retain classes weakly.
        private void recordJsonType(final Object value) {
            if (json) {
                final Class<?> type = value == null ? void.class : value.getClass();
                if (type != previousJsonType) {
                    signature.append('j').append(jsonPosition).append(identities.get(type)).append(';');
                    previousJsonType = type;
                }
                jsonPosition++;
            }
        }

        private boolean collect(final Object value, final int depth) {
            return collect(value, depth, null);
        }

        // Capture the JSON value in the same traversal as its type and binding information. A second
        // iterator can reorder a collection or map, pairing the recorded types with the wrong values.
        // Kryo and the operands of a rendered condition only need the binding signature.
        private boolean collect(final Object value, final int depth, final List<Object> jsonValues) {
            // JSON also loses timestamps in ordinary ID lists and maps, before a nested query can see its
            // typed predicate. Bound the traversal so a cyclic or unbounded argument bypasses caching.
            if (depth > MAX_NESTING || remaining-- == 0) {
                return false;
            }

            // A collection used as one bound operand is rendered again by Condition.toString() and later by JDBC.
            // Its order can change between traversals. Bypass JSON caching before touching it. IN lists still
            // visit their individual operands, and ordinary container arguments are snapshotted below.
            if (json && jsonValues == null) {
                if (value instanceof Collection || value instanceof Map || value instanceof EntityId) {
                    return false;
                }
                // A non-finite SQL literal cannot be rendered portably. Bypass the cache before
                // Condition.toString() throws and logs a warning on every lookup.
                final Object operand = value instanceof final DaoUtil.TypedParameter typed ? typed.value() : value;
                if ((operand instanceof final Double d && !Double.isFinite(d)) || (operand instanceof final Float f && !Float.isFinite(f))) {
                    return false;
                }
            }

            if (value instanceof final Condition condition) {
                recordJsonType(condition);
                if (!collectCondition(condition, depth)) {
                    return false;
                }
                if (jsonValues != null) {
                    // Bean serialization omits parts of conditions such as Criteria predicates and limits.
                    jsonValues.add(condition.toString());
                }
            } else if (value instanceof Collection || value instanceof Object[]) {
                recordJsonType(value);
                final Collection<?> items = value instanceof final Collection<?> collection ? collection : Arrays.asList((Object[]) value);
                final List<Object> elements = jsonValues == null ? null : new ArrayList<>();
                if (!collectChildren(items, depth, elements)) {
                    return false;
                }
                if (jsonValues != null) {
                    jsonValues.add(elements);
                }
            } else if (value instanceof Map || value instanceof EntityId) {
                recordJsonType(value);
                final Set<? extends Map.Entry<?, ?>> entries = value instanceof final Map<?, ?> map ? map.entrySet() : ((EntityId) value).entrySet();
                final List<List<Object>> pairs = jsonValues == null ? null : new ArrayList<>();
                for (final Map.Entry<?, ?> entry : entries) {
                    // Distinct keys can render as the same string. Keep each key paired with its own value.
                    final List<Object> pair = jsonValues == null ? null : new ArrayList<>(2);
                    if (!collect(entry.getKey(), depth + 1, pair) || !collect(entry.getValue(), depth + 1, pair)) {
                        return false;
                    }
                    if (pairs != null) {
                        pairs.add(pair);
                    }
                }
                if (jsonValues != null) {
                    jsonValues.add(value instanceof final EntityId entityId ? new Object[] { entityId.entityName(), pairs } : pairs);
                }
            } else {
                final Object held = heldValue(value);
                if (held != null) {
                    recordJsonType(value);
                    return collect(held, depth + 1, jsonValues);
                }
                if (json && isValueHolder(value)) {
                    // JSON writes null for both states. Include the end position as well because
                    // nested wrappers of the same class share a single type token.
                    recordJsonType(value);
                    final boolean presentNull = value instanceof final u.Nullable<?> nullable && nullable.isPresent();
                    signature.append(presentNull ? 'p' : 'h').append(jsonPosition).append(';');
                    if (jsonValues != null) {
                        jsonValues.add(null);
                    }
                } else if (!add(value)) {
                    return false;
                } else if (jsonValues != null) {
                    jsonValues.add(jsonScalar(value));
                }
            }

            return true;
        }

        private static Object jsonScalar(final Object parameter) {
            final Object value = parameter instanceof final DaoUtil.TypedParameter typed ? typed.value() : parameter;
            // The signature already captures enum identity and temporal precision. Avoid resolving
            // application enums (including constant-specific subclasses) in the global type cache.
            if (value instanceof final Enum<?> constant) {
                return constant.name();
            } else if (value instanceof final java.util.Date date) {
                return date.getTime();
            }
            return isExactlyCopiedJsonDateTime(value) ? value.toString() : value;
        }

        // Binary membership lists and AbstractIn tuple rows are copied by the condition. Only that
        // structural level is safe to traverse again. Each operand still passes the normal guards.
        private boolean collectInOperands(final Collection<?> operands, final int depth) {
            if (depth > MAX_NESTING || remaining-- == 0) {
                return false;
            }
            recordJsonType(operands);
            return collectChildren(operands, depth, null);
        }

        private boolean collectCondition(final Condition condition, final int depth) {
            // Walk the library's nodes directly. Calling parameters() on a junction would also
            // call application conditions, possibly consuming state before the DAO sees it.
            if (!DaoConditions.isBuiltIn(condition)) {
                return !json;
            }

            if (condition instanceof final Binary binary) {
                final Object operand = binary.propValue();
                if (json && DaoConditions.isMembership(binary) && operand instanceof final Collection<?> values) {
                    return collectInOperands(values, depth + 1);
                }
                return collect(operand, depth + 1);
            } else if (condition instanceof final AbstractBetween range) {
                return collect(range.minValue(), depth + 1) && collect(range.maxValue(), depth + 1);
            } else if (condition instanceof final SubQuery query) {
                // A raw subquery renders only its SQL template. Recording just the types of
                // omitted bindings would still conflate, for example, two different long IDs.
                return query.rawSql() == null ? collect(query.condition(), depth + 1) : !json || query.parameters().isEmpty();
            } else if (condition instanceof final AbstractInSubQuery in) {
                return collect(in.subQuery(), depth + 1);
            } else if (condition instanceof final Cell cell) {
                // Limit extends Clause extends Cell (wrapping a SqlExpression, or null for the no-arg ctor), so it is handled here.
                return collect(cell.condition(), depth + 1);
            } else if (condition instanceof final ComposableCell cell) {
                return collect(cell.condition(), depth + 1);
            } else if (condition instanceof final Join join) {
                return collect(join.condition(), depth + 1);
            }

            if (condition instanceof final AbstractIn in) {
                if (json && in.usesRowValueConstructor()) {
                    for (final Object row : in.values()) {
                        if (!(row instanceof final Collection<?> values) || !collectInOperands(values, depth + 1)) {
                            return false;
                        }
                    }
                    return true;
                }
                return collectChildren(in.values(), depth, null);
            } else if (condition instanceof final Junction junction) {
                return collectChildren(junction.conditions(), depth, null);
            } else if (condition instanceof final Criteria criteria) {
                return collectChildren(criteria.conditions(), depth, null);
            }

            return !json || condition instanceof SqlExpression;
        }

        private boolean collectChildren(final Collection<?> children, final int depth, final List<Object> jsonValues) {
            for (final Object child : children) {
                if (!collect(child, depth + 1, jsonValues)) {
                    return false;
                }
            }

            return true;
        }

        private boolean add(final Object parameter) {
            final int index = position++;
            final DaoUtil.TypedParameter typed = parameter instanceof final DaoUtil.TypedParameter p ? p : null;
            final Object value = typed == null ? parameter : typed.value();
            if (typed == null) {
                // Raw conditions and JSON containers may hold a caller-owned stream without a TypedParameter.
                if (isCacheResource(value)) {
                    return false;
                }
                recordJsonType(value);
                if (!json || value == null) {
                    return true;
                }
                if (!(value instanceof Enum || value instanceof java.util.Date || isExactlyCopiedJsonDateTime(value))) {
                    return isSimpleScalar(value.getClass()) || safeJsonBeanKeys.get(value.getClass());
                }
            }

            // A stream, arbitrary object or object array can have a lossy string form or hold non-serialized
            // state. Let the database bind it as usual, without guessing whether a cached conversion matches.
            if (value != null && !isSupportedValue(value)) {
                return false;
            }

            if (signature == null) {
                signature = new StringBuilder();
            }
            signature.append(argument).append('.').append(index);

            if (typed != null) {
                // Terminate a run of identical enclosing holders at its actual depth. The binding
                // index alone counts operands and cannot distinguish Optional<T> from Optional<Optional<T>>.
                recordJsonType(typed);
                signature.append('t').append(identities.get(typed.bindingType()));
            }

            if (json && value != null) {
                // Enum.toString() may return the same label for different constants. Identity also distinguishes
                // constants and conversions loaded by different application class loaders.
                if (value instanceof Enum) {
                    signature.append('e').append(identities.get(value));
                } else {
                    signature.append('v').append(identities.get(value.getClass()));
                    if (value instanceof final java.util.Date date) {
                        signature.append(':').append(date.getTime());
                        if (date instanceof final java.sql.Timestamp timestamp) {
                            signature.append(':').append(timestamp.getNanos());
                        }
                    } else if (isExactlyCopiedJsonDateTime(value)) {
                        // JDK time types retain their nanos, offset and zone in their ISO representation.
                        signature.append(':').append(value);
                    }
                }
            }

            signature.append(';');
            return true;
        }

        private static boolean isSupportedValue(final Object value) {
            final Class<?> type = value.getClass();
            return isSimpleScalar(type) || type == java.util.Date.class || type == java.sql.Date.class || type == java.sql.Time.class
                    || type == java.sql.Timestamp.class || isExactlyCopiedJsonDateTime(value) && type.getPackageName().equals("java.time");
        }

        private static boolean isSimpleScalar(final Class<?> type) {
            return type.isPrimitive() || type == String.class || type == Long.class || type == Integer.class || type == Short.class || type == Byte.class
                    || type == Boolean.class || type == Character.class || type == Double.class || type == Float.class || type == java.math.BigInteger.class
                    || type == java.math.BigDecimal.class || type == java.util.UUID.class || Enum.class.isAssignableFrom(type)
                    || type.isArray() && type.componentType().isPrimitive();
        }
    }

    /**
     * Returns whether {@code value} is guaranteed deeply immutable and safe to return from a result cache without
     * copying. Uses an explicit allowlist rather than {@code value instanceof Immutable} because {@link Immutable}
     * implementations (such as {@code ImmutableEntry}, {@code ImmutableArray}, or user-defined types) may wrap
     * mutable elements or state.
     */
    private static boolean isImmutableCacheValue(final Object value) {
        if (value == null) {
            return true;
        }

        if (value instanceof final u.Optional<?> opt) {
            return opt.isEmpty();
        } else if (value instanceof final u.Nullable<?> nullable) {
            return nullable.orElseNull() == null;
        } else if (value instanceof final java.util.Optional<?> opt) {
            return opt.isEmpty();
        } else if (value instanceof Enum<?>) {
            return true;
        }

        final Class<?> cls = value.getClass();

        return cls == String.class || cls == Boolean.class || cls == Byte.class || cls == Short.class || cls == Integer.class || cls == Long.class
                || cls == Float.class || cls == Double.class || cls == Character.class || cls == java.math.BigInteger.class || cls == java.math.BigDecimal.class
                || cls == java.util.UUID.class || PRIMITIVE_OPTIONAL_TYPES.contains(cls);
    }

    /** Live queries and single-use sequences cannot be cached or outlive an invocation-owned transaction. */
    private static boolean isSingleUseResultType(final Class<?> type) {
        return Iterator.class.isAssignableFrom(type) || BaseStream.class.isAssignableFrom(type) || java.util.stream.BaseStream.class.isAssignableFrom(type)
                || Seq.class.isAssignableFrom(type) || AbstractQuery.class.isAssignableFrom(type);
    }

    private static boolean isValueHolder(final Object value) {
        return value instanceof u.Optional<?> || value instanceof u.Nullable<?> || value instanceof java.util.Optional<?>;
    }

    /** Peeks through a single-value wrapper without traversing or consuming a lazy sequence. */
    private static Object heldValue(final Object value) {
        return value instanceof final u.Optional<?> optional ? optional.orElseNull()
                : value instanceof final u.Nullable<?> nullable ? nullable.orElseNull()
                        : value instanceof final java.util.Optional<?> optional ? optional.orElse(null) : null;
    }

    /** An optional containing a stream or query has the same lifetime as its contents. */
    private static Object singleUseResult(final Object result) {
        for (Object value = result; value != null; value = heldValue(value)) {
            if (isSingleUseResultType(value.getClass())) {
                return value;
            }
        }

        return null;
    }

    // CallableQuery puts OUT parameters last, after zero to three extracted results.
    private static Jdbc.OutParamResult procedureOutputs(final Object result) {
        final Object outputs = result instanceof final Tuple2<?, ?> pair ? pair._2
                : result instanceof final Tuple3<?, ?, ?> triple ? triple._3 : result instanceof final Tuple4<?, ?, ?, ?> quad ? quad._4 : result;
        return outputs instanceof final Jdbc.OutParamResult parameters ? parameters : null;
    }

    private static Object unwrapHolder(Object value) {
        while (isValueHolder(value)) {
            value = heldValue(value);
        }
        return value;
    }

    // Output definitions and keys are immutable. Copy only the values that can change, keeping
    // index keys as integers and preserving nulls. A scalar-only result can be shared intact.
    private static Jdbc.OutParamResult copyProcedureOutputs(final Jdbc.OutParamResult outputs, final Function<Object, Object> copyValue) {
        Map<Object, Object> copy = null;
        final Map<Object, Object> values = outputs.getOutParamValues();
        for (final Map.Entry<Object, Object> entry : values.entrySet()) {
            final Object value = entry.getValue();
            if (!isImmutableCacheValue(value)) {
                if (copy == null) {
                    copy = new LinkedHashMap<>(values);
                }
                copy.put(entry.getKey(), copyValue.apply(value));
            }
        }
        return copy == null ? outputs : Jdbc.OutParamResult.fromSnapshot(outputs.getOutParams(), copy);
    }

    // A JDBC column may itself contain a vendor collection. Only inspect cells when the
    // generated method built the row container. A default method can return borrowed rows.
    private static ResultShape queryResultShape(final QueryInfo query, final Class<?> returnType, final Method method,
            final Map<TypeVariable<?>, Type> bindings) {
        if (query == null || !isExecutedAsQuery(query, returnType)) {
            return ResultShape.OTHER;
        }

        // Count just the containers built by the query. For example, listAll returning
        // List<List<Object>> stops at the second list, even if getObject returns a list.
        final QueryOperation op = query.queryOperation;
        final boolean tuple = Tuple2.class.isAssignableFrom(returnType);
        if (op == QueryOperation.queryAll) {
            return ResultShape.ROWS; // one dataset per result set
        }
        if (op == QueryOperation.listAll) {
            final Class<?> type = tuple ? getFirstReturnEleEleEleType(method, bindings) : getFirstReturnEleEleType(method, bindings);
            return ResultShape.isRowContainer(type) ? ResultShape.RESULT_SETS : ResultShape.ROWS;
        }
        if (tuple || Collection.class.isAssignableFrom(returnType)) {
            final Class<?> type = tuple ? getFirstReturnEleEleType(method, bindings) : getFirstReturnEleType(method, bindings);
            return ResultShape.isRowContainer(type) && (tuple || isListQuery(method, bindings, returnType, op, method.getName())) ? ResultShape.ROWS
                    : ResultShape.CELLS;
        }
        if (returnType == u.Optional.class && (isFindFirst(method, op) || isFindOnlyOne(method, op))) {
            return ResultShape.isRowContainer(getFirstReturnEleType(method, bindings)) ? ResultShape.CELLS : ResultShape.COLUMN;
        }
        return Dataset.class.isAssignableFrom(returnType) || ResultShape.isRowContainer(returnType) ? ResultShape.CELLS : ResultShape.COLUMN;
    }

    // Even a detached input can be read only once. Let its caller own it without imposing
    // the transaction-lifetime restrictions of a live query on a detached result.
    private static boolean isCacheableResult(final Object result, final ResultShape resultKind, final CacheResult sizeLimits) {
        final Object value = unwrapHolder(result);
        if (value == null) {
            return true;
        }
        if (isSingleUseResultType(value.getClass()) || isCacheResource(value)) {
            return false;
        }

        // Only the DAO cache has size bounds. Reject large results before scanning their cells.
        if (sizeLimits != null) {
            final int size = cacheResultSize(result);
            if (size >= 0 && (size < sizeLimits.minSize() || size > sizeLimits.maxSize())) {
                return false;
            }
        }

        final Jdbc.OutParamResult outputs = procedureOutputs(value);
        if (outputs == null) {
            return switch (resultKind) {
                case OTHER -> true;
                case COLUMN -> !isOpaqueColumn(value);
                default -> !visitQueryCells(value, resultKind, DaoImpl::isUncacheableCell);
            };
        }

        // A later cache hit would hand out a handle the first caller may already have freed.
        for (final Object output : outputs.getOutParamValues().values()) {
            if (containsQueryResource(output)) {
                return false;
            }
        }

        // A procedure can return result sets both as REF_CURSOR outputs and before the
        // output parameters in a tuple. Check both before either copier sees a driver handle.
        return switch (value) {
            case Tuple2<?, ?> pair -> resultKind.hasRows() ? !visitQueryCells(pair._1, resultKind, DaoImpl::isUncacheableCell)
                    : !containsQueryResource(pair._1);
            case Tuple3<?, ?, ?> triple -> !containsQueryResource(triple._1) && !containsQueryResource(triple._2);
            case Tuple4<?, ?, ?, ?> quad -> !containsQueryResource(quad._1) && !containsQueryResource(quad._2) && !containsQueryResource(quad._3);
            default -> true;
        };
    }

    private static boolean containsQueryResource(final Object value) {
        // A default method can combine arbitrary result sets with OUT parameters.
        return visitQueryCells(value, ResultShape.RESULT_SETS, DaoImpl::isUncacheableCell);
    }

    private static boolean isUncacheableCell(final Object cell) {
        final Object value = unwrapHolder(cell);
        return isCacheResource(value) || isOpaqueColumn(value);
    }

    // A single driver value can itself be a collection containing a live handle. Avoid
    // both caching that handle and walking a vendor container we don't own.
    private static boolean isOpaqueColumn(final Object value) {
        return value instanceof Collection<?> || value instanceof Map<?, ?> || value instanceof Object[] || value instanceof Dataset
                || value instanceof Holder<?>;
    }

    // Cache checks stop at the first match. Handler cleanup needs every original handle.
    private static boolean visitQueryCells(final Object value, final ResultShape kind, final Predicate<Object> match) {
        try {
            return visitContents(value, kind, match);
        } catch (final Throwable failure) { // NOSONAR - a custom row can fail during iteration
            if (!(match instanceof final CapturedHandles handles)) {
                throw failure;
            }
            handles.recover(value, kind, failure);
            return false; // Continue with the remaining rows.
        }
    }

    private static boolean visitContents(final Object value, final ResultShape kind, final Predicate<Object> match) {
        if (value instanceof final Dataset cursor) {
            for (int i = 0, count = cursor.columnNames().size(); i < count; i++) {
                if (matchesCell(cursor.getColumn(i), match)) {
                    return true;
                }
            }
            return false;
        }

        if (value instanceof final Collection<?> rows) {
            if (kind == ResultShape.CELLS) {
                return matchesCell(rows, match);
            }
            final ResultShape elementKind = kind.elementShape();
            for (final Object row : rows) {
                if (visitQueryCells(row, elementKind, match)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof final Object[] row) {
            for (final Object cell : row) {
                if (match.test(cell)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof final Map<?, ?> row) {
            return matchesCell(row.values(), match);
        }
        return match.test(value);
    }

    private static boolean matchesCell(final Collection<?> cells, final Predicate<Object> match) {
        for (final Object cell : cells) {
            if (match.test(cell)) {
                return true;
            }
        }
        return false;
    }

    /** Bind the SQL builder's immutable parameter list, including typed property values. */
    private static final Jdbc.BiParametersSetter<AbstractQuery<?, ?>, ImmutableList<?>> collParamsSetter = (pq, params) -> {
        if (params.size() == 1) {
            // A single input has no aliases. Delegate directly to the same type and holder conversions.
            final Object param = params.get(0);
            if (param instanceof final DaoUtil.TypedParameter typed) {
                typed.setTo(pq.stmt, 1);
            } else {
                pq.setObject(1, param);
            }
        } else if (!params.isEmpty()) {
            bindConditionParameters(new PositionalBindings(pq, 1), params);
        }
    };

    // A WHERE value can share the same input as a SET value. Finish the whole row together,
    // even if this list is empty and all pending inputs came from SET.
    private static void bindConditionParameters(final PositionalBindings bindings, final ImmutableList<?> params) throws SQLException {
        for (int i = 0, size = params.size(); i < size; i++) {
            final Object param = params.get(i);
            if (param instanceof final DaoUtil.TypedParameter typedParameter) {
                bindings.add(typedParameter.value(), typedParameter.bindingType());
            } else {
                bindings.add(param);
            }
        }
        bindings.finish();
    }

    /** Binds a bean or map argument to a named query via {@link NamedQuery#setParameters(Object)}. */
    private static final Jdbc.BiParametersSetter<NamedQuery, Object> objParamsSetter = NamedQuery::setParameters; // NOSONAR

    /**
     * Method-name prefixes identifying single-result (non-list) queries when the declared {@link QueryOperation}
     * is {@code DEFAULT}.
     */
    private static final Set<String> singleQueryPrefix = N.toSet("get", "findFirst", "findOne", "findOnlyOne", "selectFirst", "selectOne", "selectOnlyOne",
            "exist", "notExist", "has", "is");

    private static final MethodType DEFAULT_METHOD_HANDLE_TYPE = MethodType.methodType(Object.class, Object.class, Object[].class);

    private static final MethodHandle INVOKE_DEFAULT_HANDLE = initInvokeDefaultHandle();

    private static MethodHandle initInvokeDefaultHandle() {
        try {
            return MethodHandles.lookup()
                    .findStatic(InvocationHandler.class, "invokeDefault", MethodType.methodType(Object.class, Object.class, Method.class, Object[].class))
                    .asFixedArity();
        } catch (final NoSuchMethodException | IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Creates a {@link MethodHandle} of type {@code (Object, Object[]) -> Object} for invoking a default interface
     * method on a DAO proxy.
     *
     * <p>Tries {@link MethodHandles#privateLookupIn(Class, MethodHandles.Lookup)} with {@code unreflectSpecial} first
     * (fast direct dispatch on open/unnamed modules), falling back to {@link InvocationHandler#invokeDefault} for
     * interfaces in restricted JPMS modules.</p>
     *
     * @param method the {@link Method} object representing the default interface method
     * @return a {@link MethodHandle} adapted to {@code (Object proxy, Object[] args) -> Object}
     * @throws UnsupportedOperationException if no usable handle can be constructed
     */
    private static MethodHandle createMethodHandle(final Method method) throws UnsupportedOperationException {
        final Class<?> declaringClass = method.getDeclaringClass();

        try {
            return MethodHandles.privateLookupIn(declaringClass, MethodHandles.lookup())
                    .unreflectSpecial(method, declaringClass)
                    .asFixedArity()
                    .asSpreader(Object[].class, method.getParameterCount())
                    .asType(DEFAULT_METHOD_HANDLE_TYPE);
        } catch (final IllegalAccessException e) {
            // WHY: For default methods in non-opened JPMS modules where privateLookupIn is denied,
            // InvocationHandler.invokeDefault is the supported JDK 16+ proxy default-method entry point.
            return MethodHandles.insertArguments(INVOKE_DEFAULT_HANDLE, 1, method);
        } catch (final Exception e) {
            throw new UnsupportedOperationException(e);
        }
    }

    /**
     * Returns a DSL that renders parameterized SQL: {@code dsl} itself if its policy is already
     * {@link SqlPolicy#PARAMETERIZED_SQL}, otherwise a copy rebuilt with that policy.
     *
     * @param dsl the source DSL; must not be {@code null}
     * @return a DSL whose SQL policy is {@link SqlPolicy#PARAMETERIZED_SQL}
     */
    private static Dsl parameterizedDsl(final Dsl dsl) {
        if (dsl.sqlDialect().sqlPolicy() == SqlPolicy.PARAMETERIZED_SQL) {
            return dsl;
        }

        return dslWithPolicy(dsl, SqlPolicy.PARAMETERIZED_SQL);
    }

    /**
     * Returns a DSL that renders named-parameter SQL: {@code dsl} itself if its policy is already
     * {@link SqlPolicy#NAMED_SQL}, otherwise a copy rebuilt with that policy.
     *
     * @param dsl the source DSL; must not be {@code null}
     * @return a DSL whose SQL policy is {@link SqlPolicy#NAMED_SQL}
     */
    private static Dsl namedDsl(final Dsl dsl) {
        if (dsl.sqlDialect().sqlPolicy() == SqlPolicy.NAMED_SQL) {
            return dsl;
        }

        return dslWithPolicy(dsl, SqlPolicy.NAMED_SQL);
    }

    /**
     * Returns a DSL rendering with the given SQL policy while preserving all other dialect customizations of
     * {@code dsl}.
     *
     * @param dsl the source DSL; must not be {@code null}
     * @param sqlPolicy the SQL rendering policy to apply
     * @return a DSL with the requested policy
     */
    private static Dsl dslWithPolicy(final Dsl dsl, final SqlPolicy sqlPolicy) {
        // Preserve all dialect customizations (including the named-parameter handler and tokenizer configuration)
        // when only the rendering policy needs to change.
        return Dsl.forDialect(dsl.sqlDialect().toBuilder().sqlPolicy(sqlPolicy).build());
    }

    /**
     * Returns whether {@code returnType} is one an update-count execution can produce ({@code void}, {@code Void},
     * {@code int}, {@code long}, {@code boolean} or their wrappers).
     *
     * @param returnType the return type of the DAO method
     * @return {@code true} if a {@link QueryOperation#DEFAULT} statement with this return type that is neither a
     *         {@code SELECT} nor an {@code INSERT} (a procedure call included) is executed as an update
     */
    private static boolean isUpdateReturnType(final Class<?> returnType) {
        return returnType.equals(int.class) || returnType.equals(long.class) || returnType.equals(boolean.class) || returnType.equals(void.class)
                || returnType.equals(Void.class) || returnType.equals(Integer.class) || returnType.equals(Long.class) || returnType.equals(Boolean.class);
    }

    /**
     * Returns whether a custom {@code @Query} method is executed as a query (reading result sets) rather than as an
     * update: a SELECT, or a procedure whose operation is not {@code update}/{@code largeUpdate} and is not
     * {@link QueryOperation#DEFAULT} with an update-count return type. Shared by the method dispatch and the
     * thread-local DAO cache classification so the two cannot disagree.
     *
     * @param queryInfo the parsed {@code @Query} information
     * @param returnType the return type of the DAO method
     * @return {@code true} if the method is executed as a query
     */
    private static boolean isExecutedAsQuery(final QueryInfo queryInfo, final Class<?> returnType) {
        final QueryOperation queryOperation = queryInfo.queryOperation;

        return queryInfo.isSelect || (queryInfo.isProcedure && !(queryOperation == QueryOperation.update || queryOperation == QueryOperation.largeUpdate)
                && (queryOperation != QueryOperation.DEFAULT || !isUpdateReturnType(returnType)));
    }

    /**
     * Determines whether the specified method should be dispatched as a list-style (multi-row) query, based on its
     * return type, its declared {@link QueryOperation}, the presence of {@code @MappedByKey}/{@code @MergedById} annotations,
     * and (for {@link QueryOperation#DEFAULT}) the method's name prefix.
     *
     * <p>The decision rules are:</p>
     * <ul>
     *   <li>Methods annotated with {@link MappedByKey @MappedByKey}: always treated as list queries.</li>
     *   <li>{@link QueryOperation#list} or {@link QueryOperation#listAll}: treated as a list query, but only if the return type is a
     *       {@link Collection} type ({@code Collection} itself included). A {@code Tuple2} return type (a stored procedure with
     *       out parameters) is treated as non-list; any other non-{@code Collection} return type raises an
     *       {@link UnsupportedOperationException}.</li>
     *   <li>Any explicit {@code QueryOperation} other than {@link QueryOperation#DEFAULT}: not a list query.</li>
     *   <li>{@link QueryOperation#DEFAULT}: only a return type that is a {@code Collection} subtype can be a list query; for any
     *       other return type the result is non-list. When the return type is a {@code Collection} subtype, the
     *       following rules are applied in order:
     *       <ol>
     *         <li>if the method is annotated with {@link MergedById @MergedById}, the result is a list;</li>
     *         <li>otherwise, if the last parameter is a parameterized {@code RowMapper}/{@code BiRowMapper}, the
     *             decision is based on comparing its element type with the return element type: it is non-list when
     *             the mapper produces the whole return type, otherwise it is a list when the return element type is
     *             assignable from the mapper element type (defaulting to a list when either element type cannot be
     *             resolved to a concrete class);</li>
     *         <li>otherwise, if the last parameter is a {@code ResultExtractor}/{@code BiResultExtractor}, the result
     *             is non-list;</li>
     *         <li>otherwise, the result is a list unless the method name starts with one of the single-result prefixes
     *             (e.g., {@code get}, {@code findFirst}, {@code findOne}, {@code findOnlyOne}, {@code selectFirst},
     *             {@code selectOne}, {@code selectOnlyOne}, {@code exist}, {@code notExist}, {@code has}, {@code is}).</li>
     *       </ol>
     *   </li>
     * </ul>
     *
     * @param method the DAO method to inspect
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy, used to resolve
     *        the element types of the generic return type and of a trailing row-mapper parameter
     * @param returnType the (effective) return type of the method
     * @param queryOperation the operation type declared for the method ({@link QueryOperation#DEFAULT} when not explicitly specified)
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @return {@code true} if the method should be dispatched as a list query, {@code false} otherwise
     * @throws UnsupportedOperationException if {@code QueryOperation} is {@link QueryOperation#list} or {@link QueryOperation#listAll} but the return
     *         type is neither a {@link Collection} type nor one of the supported exemptions
     *         ({@code Map} via {@link MappedByKey}, {@code Tuple2} for procedures with out parameters)
     */
    private static boolean isListQuery(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings, final Class<?> returnType,
            final QueryOperation queryOperation, final String fullClassMethodName) throws UnsupportedOperationException {
        final String methodName = method.getName();
        final Class<?>[] paramTypes = method.getParameterTypes();
        final int paramLen = paramTypes.length;

        // Checked before the list-QueryOperation Collection requirement: @MappedByKey methods return a Map built
        // from the listed rows and explicitly support QueryOperation.list.
        if (method.getAnnotation(MappedByKey.class) != null) {
            return true;
        }

        if (queryOperation == QueryOperation.list || queryOperation == QueryOperation.listAll) {
            // Tuple2<..., OutParamResult> returns are legal for procedures with list OPs; they are handled
            // by the dedicated procedure dispatch, not the plain list dispatch.
            if (Tuple2.class.isAssignableFrom(returnType)) {
                return false;
            }

            // WHY a raw Collection is accepted: it is served as a List, as with QueryOperation.DEFAULT (and as Iterable is).
            // Rejecting it failed DAO creation for 'op = list', also for @MergedById methods whose validation accepts it.
            if (!(Collection.class.isAssignableFrom(returnType))) {
                throw new UnsupportedOperationException("The result type of list QueryOperation must be sub type of Collection, can't be: " + returnType
                        + " in method: " + fullClassMethodName);
            }

            return true;
        } else if (queryOperation != QueryOperation.DEFAULT) {
            return false;
        }

        if (Collection.class.isAssignableFrom(returnType)) {
            if (method.getAnnotation(MergedById.class) != null) {
                return true;
            }

            // Check if return type is generic List type.
            if (resolveBoundType(method.getGenericReturnType(), daoTypeBindings) instanceof final ParameterizedType parameterizedReturnType) {
                final java.lang.reflect.Type returnTypeArg = resolveBoundType(parameterizedReturnType.getActualTypeArguments()[0], daoTypeBindings);
                final Class<?> paramClassInReturnType = returnTypeArg instanceof Class ? (Class<?>) returnTypeArg
                        : (returnTypeArg instanceof ParameterizedType ? (Class<?>) ((ParameterizedType) returnTypeArg).getRawType() : null);

                if (paramLen > 0
                        && (Jdbc.RowMapper.class.isAssignableFrom(paramTypes[paramLen - 1])
                                || Jdbc.BiRowMapper.class.isAssignableFrom(paramTypes[paramLen - 1]))
                        && method.getGenericParameterTypes()[paramLen - 1] instanceof final ParameterizedType rowMapperType) {

                    final java.lang.reflect.Type mapperTypeArg = resolveBoundType(rowMapperType.getActualTypeArguments()[0], daoTypeBindings);
                    final Class<?> paramClassInRowMapper = mapperTypeArg instanceof Class ? (Class<?>) mapperTypeArg
                            : (mapperTypeArg instanceof ParameterizedType ? (Class<?>) ((ParameterizedType) mapperTypeArg).getRawType() : null);

                    if (parameterizedReturnType.equals(mapperTypeArg)) {
                        // The mapper returns the method's whole return type, not one element of it.
                        return false;
                    } else if (paramClassInReturnType != null && paramClassInRowMapper != null) {
                        return paramClassInReturnType.isAssignableFrom(paramClassInRowMapper);
                    } else {
                        // Element types can't be resolved to concrete classes; default to treating it as a list query.
                        return true;
                    }
                }
            }

            if (paramLen > 0 && (Jdbc.ResultExtractor.class.isAssignableFrom(paramTypes[paramLen - 1])
                    || Jdbc.BiResultExtractor.class.isAssignableFrom(paramTypes[paramLen - 1]))) {
                return false;
            }

            return singleQueryPrefix.stream()
                    .noneMatch(
                            it -> methodName.startsWith(it) && (methodName.length() == it.length() || Character.isUpperCase(methodName.charAt(it.length()))));
        } else {
            return false;
        }
    }

    /**
     * Determines whether the method should be dispatched as an exists query (a boolean row-existence check). It is
     * an exists query when {@link QueryOperation#exists} is declared (which requires a {@code boolean}/{@code Boolean}
     * return type), or, for {@link QueryOperation#DEFAULT}, when the method returns {@code boolean}/{@code Boolean},
     * its name starts with {@code exists}/{@code exist}/{@code notExists}/{@code notExist} followed by an upper-case
     * letter or nothing, and it has no trailing row-mapper or result-extractor parameter.
     *
     * <p>The return type is judged by {@code returnType} instead of the declared one: for a method declared on a
     * generic DAO interface, the return type with the DAO's type variables resolved (e.g. {@code Boolean} for a
     * declared {@code R} bound to {@code Boolean}).</p>
     *
     * @param method the DAO method to inspect (its name and parameter types are used)
     * @param returnType the effective return type of the method
     * @param queryOperation the operation type declared for the method
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @return {@code true} if the method should be dispatched as an exists query
     * @throws UnsupportedOperationException if {@link QueryOperation#exists} is declared but {@code returnType} is not
     *         {@code boolean} or {@code Boolean}
     */
    private static boolean isExistsQuery(final Method method, final Class<?> returnType, final QueryOperation queryOperation, final String fullClassMethodName)
            throws UnsupportedOperationException {
        final String methodName = method.getName();
        final Class<?>[] paramTypes = method.getParameterTypes();
        final int paramLen = paramTypes.length;

        final boolean isBooleanReturnType = boolean.class.equals(returnType) || Boolean.class.equals(returnType);

        if (queryOperation == QueryOperation.exists) {
            if (!isBooleanReturnType) {
                throw new UnsupportedOperationException(
                        "The result type of exists QueryOperation must be boolean or Boolean, can't be: " + returnType + " in method: " + fullClassMethodName);
            }

            return true;
        } else if (queryOperation != QueryOperation.DEFAULT) {
            return false;
        }

        if (paramLen > 0 //
                && (Jdbc.ResultExtractor.class.isAssignableFrom(paramTypes[paramLen - 1]) //
                        || Jdbc.BiResultExtractor.class.isAssignableFrom(paramTypes[paramLen - 1]) //
                        || Jdbc.RowMapper.class.isAssignableFrom(paramTypes[paramLen - 1]) //
                        || Jdbc.BiRowMapper.class.isAssignableFrom(paramTypes[paramLen - 1]))) {
            return false;
        }

        return isBooleanReturnType && ((methodName.startsWith("exists") && (methodName.length() == 6 || Character.isUpperCase(methodName.charAt(6))))
                || (methodName.startsWith("exist") && (methodName.length() == 5 || Character.isUpperCase(methodName.charAt(5))))
                || isNotExistsMethodName(methodName));
    }

    /**
     * Returns {@code true} if the method name starts with {@code notExists} or {@code notExist}, followed by an
     * upper-case letter or nothing.
     *
     * @param methodName the DAO method name to test
     * @return {@code true} if the name denotes a not-exists query
     */
    private static boolean isNotExistsMethodName(final String methodName) {
        return (methodName.startsWith("notExists") && (methodName.length() == 9 || Character.isUpperCase(methodName.charAt(9))))
                || (methodName.startsWith("notExist") && (methodName.length() == 8 || Character.isUpperCase(methodName.charAt(8))));
    }

    /**
     * Returns {@code true} if the method should be dispatched with find-first semantics (at most the first row is
     * read): either explicitly via {@link QueryOperation#findFirst}, or, for {@link QueryOperation#DEFAULT}, whenever
     * the method name does not start with {@code findOnlyOne}/{@code selectOnlyOne} (at-most-one-row semantics) or
     * {@code queryForSingle}/{@code queryForUnique} (single-value semantics).
     *
     * @param method the DAO method to inspect
     * @param queryOperation the operation type declared for the method
     * @return {@code true} if the method is a find-first query
     */
    private static boolean isFindFirst(final Method method, final QueryOperation queryOperation) {
        if (queryOperation == QueryOperation.findFirst) {
            return true;
        }

        return queryOperation == QueryOperation.DEFAULT && !(method.getName().startsWith("findOnlyOne") || method.getName().startsWith("selectOnlyOne")
                || method.getName().startsWith("queryForSingle") || method.getName().startsWith("queryForUnique"));
    }

    /**
     * Returns {@code true} if the method must enforce at-most-one-row semantics: either explicitly via
     * {@link QueryOperation#findOnlyOne}, or, for {@link QueryOperation#DEFAULT}, when the method name starts with
     * {@code findOnlyOne} or {@code selectOnlyOne}.
     *
     * @param method the DAO method to inspect
     * @param queryOperation the operation type declared for the method
     * @return {@code true} if the method is a find-only-one query
     */
    private static boolean isFindOnlyOne(final Method method, final QueryOperation queryOperation) {
        if (queryOperation == QueryOperation.findOnlyOne) {
            return true;
        }

        // Both "OnlyOne" prefixes from singleQueryPrefix promise at-most-one-row semantics.
        return queryOperation == QueryOperation.DEFAULT && (method.getName().startsWith("findOnlyOne") || method.getName().startsWith("selectOnlyOne"));
    }

    /**
     * Returns {@code true} if the method must enforce unique-result semantics (at most one row, failing on
     * duplicates): either explicitly via {@link QueryOperation#queryForUnique}, or, for
     * {@link QueryOperation#DEFAULT}, when the method name starts with {@code queryForUnique}.
     *
     * @param method the DAO method to inspect
     * @param queryOperation the operation type declared for the method
     * @return {@code true} if the method is a query-for-unique query
     */
    private static boolean isQueryForUnique(final Method method, final QueryOperation queryOperation) {
        if (queryOperation == QueryOperation.queryForUnique) {
            return true;
        }

        return queryOperation == QueryOperation.DEFAULT && method.getName().startsWith("queryForUnique");
    }

    /**
     * Tests for a primitive, a primitive wrapper or one of the optional/nullable types in {@link #OPTIONAL_VALUE_HOLDER_TYPES}.
     *
     * @param returnType the return type to test
     * @return {@code true} if the return type is a single-value type
     */
    private static boolean isSingleReturnType(final Class<?> returnType) {
        return OPTIONAL_VALUE_HOLDER_TYPES.contains(returnType) || ClassUtil.isPrimitiveType(ClassUtil.unwrap(returnType));
    }

    /**
     * Builds the execution function for a single-value (non-list) return type. The returned function executes the
     * prepared query and converts the result to {@code returnType}: the matching {@code queryForXxx} variant or a
     * uniqueness-checking row mapper for primitive optionals, and {@code queryForSingleValue}/{@code queryForUniqueValue} (falling back to the
     * type's default value when no row is found) for plain scalar types, honoring the uniqueness contract of
     * find-only-one/query-for-unique methods.
     *
     * <p>This method itself performs no query and throws nothing; for a find-only-one/query-for-unique method the
     * returned function throws {@link DuplicateResultException} when the query matches more than one row, and
     * {@link SQLException} when the query fails.</p>
     *
     * @param <T> the value type used to resolve the primitive default for an empty result
     * @param returnType the single-value return type of the DAO method; for a find-only-one/query-for-unique method,
     *                  primitive optionals enforce uniqueness while retaining their existing SQL
     *                  {@code NULL}-to-primitive-default semantics
     * @param method the DAO method, used to determine uniqueness semantics
     * @param queryOperation the operation type declared for the method
     * @return a function executing a prepared query and returning the single result value
     */
    private static <T> Throwables.BiFunction<AbstractQuery<?, ?>, Object[], Object, SQLException> createSingleQueryFunction(final Class<T> returnType,
            final Method method, final QueryOperation queryOperation) {
        final boolean unique = isQueryForUnique(method, queryOperation) || isFindOnlyOne(method, queryOperation);

        if (u.OptionalBoolean.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalBoolean>) rs -> u.OptionalBoolean.of(rs.getBoolean(1)))
                    .orElse(u.OptionalBoolean.empty()) : (preparedQuery, args) -> preparedQuery.queryForBoolean();
        } else if (u.OptionalChar.class.isAssignableFrom(returnType)) {
            if (unique) {
                final com.landawn.abacus.type.Type<Character> charType = N.typeOf(char.class);
                return (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalChar>) rs -> u.OptionalChar.of(charType.get(rs, 1)))
                        .orElse(u.OptionalChar.empty());
            }
            return (preparedQuery, args) -> preparedQuery.queryForChar();
        } else if (u.OptionalByte.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalByte>) rs -> u.OptionalByte.of(rs.getByte(1)))
                    .orElse(u.OptionalByte.empty()) : (preparedQuery, args) -> preparedQuery.queryForByte();
        } else if (u.OptionalShort.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalShort>) rs -> u.OptionalShort.of(rs.getShort(1)))
                    .orElse(u.OptionalShort.empty()) : (preparedQuery, args) -> preparedQuery.queryForShort();
        } else if (u.OptionalInt.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalInt>) rs -> u.OptionalInt.of(rs.getInt(1)))
                    .orElse(u.OptionalInt.empty()) : (preparedQuery, args) -> preparedQuery.queryForInt();
        } else if (u.OptionalLong.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalLong>) rs -> u.OptionalLong.of(rs.getLong(1)))
                    .orElse(u.OptionalLong.empty()) : (preparedQuery, args) -> preparedQuery.queryForLong();
        } else if (u.OptionalFloat.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalFloat>) rs -> u.OptionalFloat.of(rs.getFloat(1)))
                    .orElse(u.OptionalFloat.empty()) : (preparedQuery, args) -> preparedQuery.queryForFloat();
        } else if (u.OptionalDouble.class.isAssignableFrom(returnType)) {
            return unique ? (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<u.OptionalDouble>) rs -> u.OptionalDouble.of(rs.getDouble(1)))
                    .orElse(u.OptionalDouble.empty()) : (preparedQuery, args) -> preparedQuery.queryForDouble();
        } else {
            // u.Optional/u.Nullable returns never reach here: the sole caller handles them (with the
            // element type, not the wrapper class) before falling back to this function.

            // Bare scalar returns must still honor the uniqueness contract of findOnlyOne/queryForUnique
            // (DuplicateResultException on more than one row) instead of silently reading the first row.
            if (unique) {
                return (preparedQuery, args) -> preparedQuery.queryForUniqueValue(returnType).orElse(N.defaultValueOf(returnType));
            }

            return (preparedQuery, args) -> preparedQuery.queryForSingleValue(returnType).orElse(N.defaultValueOf(returnType));
        }
    }

    /**
     * Validates the DAO method's return type against its declared {@link QueryOperation} and builds the function
     * that executes the prepared query and maps the result accordingly (list, single value, map keyed by id,
     * procedure result sets with out parameters, stream, etc.). Incompatible return-type/operation combinations are
     * rejected eagerly here, at proxy-creation time, rather than at first invocation.
     * For an optional result annotated with {@code @MergedById}, find-only-one and query-for-unique
     * semantics are checked after rows have been merged: several rows with the same entity ID
     * represent one result, while multiple distinct merged entities cause {@link DuplicateResultException}.
     *
     * @param entityClass the entity class of the DAO
     * @param method the DAO method to build the query function for
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy, used to resolve
     *        the method's return type and its generic element types
     * @param mappedByKey the property name from {@code @MappedByKey}, or {@code null}
     * @param mergedByIds the id property names from {@code @MergedById}, or {@code null}
     * @param prefixFieldMap the column-prefix-to-field mapping used for result mapping, or {@code null}
     * @param fetchColumnByEntityClass {@code true} to read {@code Dataset} columns with the entity class's property types
     * @param hasRowMapperOrExtractor {@code true} if the method declares a row-mapper or result-extractor parameter
     *        (always {@code false} at present: {@code createDao} rejects such parameters on {@code @Query} methods)
     * @param hasRowFilter {@code true} if the method declares a row-filter parameter (always {@code false} at present,
     *        since a row filter requires a row-mapper parameter)
     * @param queryOperation the operation type declared for the method
     * @param isProcedure {@code true} if the SQL is a stored procedure call
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @return a function executing a prepared query and returning the mapped result
     * @throws UnsupportedOperationException if the return type is not supported by the declared
     *         {@link QueryOperation}, if a {@code Tuple2} return type is declared on a non-procedure query, or a
     *         required generic element type cannot be resolved
     * @throws IllegalArgumentException if {@code mappedByKey} does not identify a property of the result entity class
     */
    private static Throwables.BiFunction<AbstractQuery<?, ?>, Object[], Object, SQLException> createQueryFunctionByMethod(final Class<?> entityClass,
            final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings, final String mappedByKey, final List<String> mergedByIds,
            final Map<String, String> prefixFieldMap, final boolean fetchColumnByEntityClass, final boolean hasRowMapperOrExtractor, final boolean hasRowFilter,
            final QueryOperation queryOperation, final boolean isProcedure, final String fullClassMethodName)
            throws UnsupportedOperationException, IllegalArgumentException {
        final Class<?>[] paramTypes = method.getParameterTypes();
        final Class<?> declaredReturn = effectiveMethodReturnType(method, daoTypeBindings);
        final Class<?> returnType = resolveQueryReturnType(declaredReturn);
        final Class<?> firstReturnEleType = getFirstReturnEleType(method, daoTypeBindings);

        final int paramLen = paramTypes.length;
        final Class<?> lastParamType = paramLen == 0 ? null : paramTypes[paramLen - 1];
        final boolean isListQuery = isListQuery(method, daoTypeBindings, returnType, queryOperation, fullClassMethodName);
        final boolean isExists = isExistsQuery(method, declaredReturn, queryOperation, fullClassMethodName);

        // A Tuple2 return type for QueryOperation.query is only handled on the procedure path (result
        // sets + OUT parameters); accepting it for a plain query would silently fall through to the
        // single-value dispatch and fail obscurely at execution instead of here at proxy creation.
        if ((queryOperation == QueryOperation.stream && !Stream.class.isAssignableFrom(returnType)) || (queryOperation == QueryOperation.query
                && !(Dataset.class.isAssignableFrom(returnType) || (Tuple2.class.isAssignableFrom(returnType) && isProcedure) || (lastParamType != null
                        && (Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType) || Jdbc.BiResultExtractor.class.isAssignableFrom(lastParamType)))))) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        // The same applies to every other operation (list, DEFAULT, ...): Tuple2 results are only produced on the
        // procedure path, so on a plain query the method would fall through to the single-value dispatch.
        if (Tuple2.class.isAssignableFrom(returnType) && !isProcedure) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is only supported by @Query methods with procedure=true, not supported by the specified queryOperation: " + queryOperation);
        }

        if ((queryOperation == QueryOperation.findFirst || queryOperation == QueryOperation.findOnlyOne) && Nullable.class.isAssignableFrom(returnType)) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        if ((queryOperation == QueryOperation.executeAndGetOutParameters && !returnType.isAssignableFrom(Jdbc.OutParamResult.class)) || (Stream.class
                .isAssignableFrom(returnType)
                && !(queryOperation == QueryOperation.stream || queryOperation == QueryOperation.streamAll || queryOperation == QueryOperation.DEFAULT))) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        if (Dataset.class.isAssignableFrom(returnType) && !(queryOperation == QueryOperation.query || queryOperation == QueryOperation.DEFAULT)) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        // java.util.Optional/OptionalInt/OptionalLong/OptionalDouble return types are rejected unconditionally
        // at proxy creation before this factory is invoked, so of the Optional family only the u.* optionals/Nullable can appear here.
        if (u.Optional.class.isAssignableFrom(returnType) && !(queryOperation == QueryOperation.findFirst || queryOperation == QueryOperation.findOnlyOne
                || queryOperation == QueryOperation.queryForSingle || queryOperation == QueryOperation.queryForUnique
                || queryOperation == QueryOperation.DEFAULT)) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        if (Nullable.class.isAssignableFrom(returnType) && !(queryOperation == QueryOperation.queryForSingle || queryOperation == QueryOperation.queryForUnique
                || queryOperation == QueryOperation.DEFAULT)) {
            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                    + " is not supported by the specified queryOperation: " + queryOperation);
        }

        if (isProcedure) {
            final Class<?> secondReturnEleType = getSecondReturnEleType(method, daoTypeBindings);
            final Class<?> firstReturnEleEleType = getFirstReturnEleEleType(method, daoTypeBindings);
            if (Tuple2.class.isAssignableFrom(returnType)
                    && (secondReturnEleType == null || !secondReturnEleType.isAssignableFrom(Jdbc.OutParamResult.class))) {
                throw new UnsupportedOperationException("The second type argument of the procedure return type in method: " + fullClassMethodName
                        + " must be Jdbc.OutParamResult (or a supertype). It can't be: "
                        + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
            }

            // WHY: When op is DEFAULT and the declared return type is Jdbc.OutParamResult, infer
            // executeAndGetOutParameters() so callers do not have to specify op explicitly.
            if (queryOperation == QueryOperation.executeAndGetOutParameters
                    || (queryOperation == QueryOperation.DEFAULT && Jdbc.OutParamResult.class.equals(returnType))) {
                return (preparedQuery, args) -> ((CallableQuery) preparedQuery).executeAndGetOutParameters();
            } else if (queryOperation == QueryOperation.listAll) {
                if (Tuple2.class.isAssignableFrom(returnType)) {
                    if (firstReturnEleType == null || !firstReturnEleType.isAssignableFrom(List.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (firstReturnEleEleType == null || !firstReturnEleEleType.isAssignableFrom(List.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (hasRowMapperOrExtractor) {
                        if (lastParamType != null && Jdbc.RowMapper.class.isAssignableFrom(lastParamType)) {
                            if (hasRowFilter) {
                                return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                        .listAllResultSetsAndGetOutParameters((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1]);
                            } else {
                                return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                        .listAllResultSetsAndGetOutParameters((Jdbc.RowMapper<?>) args[paramLen - 1]);
                            }
                        } else if (Jdbc.BiRowMapper.class.isAssignableFrom(lastParamType)) {
                            if (hasRowFilter) {
                                return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                        .listAllResultSetsAndGetOutParameters((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                            } else {
                                return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                        .listAllResultSetsAndGetOutParameters((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                            }
                        } else {
                            throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }
                    } else {
                        final Class<?> firstReturnEleEleEleType = getFirstReturnEleEleEleType(method, daoTypeBindings);
                        if (firstReturnEleEleEleType == null) {
                            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }

                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAllResultSetsAndGetOutParameters(firstReturnEleEleEleType);
                    }
                } else {
                    // WHY: listAllResultSets returns an ArrayList, so any Collection supertype accepting ArrayList
                    // (e.g. Collection, List) is valid while incompatible collections like Set/Queue are rejected.
                    if (!Collection.class.isAssignableFrom(returnType) || !returnType.isAssignableFrom(ArrayList.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (firstReturnEleType == null || !firstReturnEleType.isAssignableFrom(List.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (hasRowMapperOrExtractor) {
                        if (lastParamType != null && Jdbc.RowMapper.class.isAssignableFrom(lastParamType)) {
                            if (hasRowFilter) {
                                return (preparedQuery, args) -> preparedQuery.listAllResultSets((Jdbc.RowFilter) args[paramLen - 2],
                                        (Jdbc.RowMapper<?>) args[paramLen - 1]);
                            } else {
                                return (preparedQuery, args) -> preparedQuery.listAllResultSets((Jdbc.RowMapper<?>) args[paramLen - 1]);
                            }
                        } else if (Jdbc.BiRowMapper.class.isAssignableFrom(lastParamType)) {
                            if (hasRowFilter) {
                                return (preparedQuery, args) -> preparedQuery.listAllResultSets((Jdbc.BiRowFilter) args[paramLen - 2],
                                        (Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                            } else {
                                return (preparedQuery, args) -> preparedQuery.listAllResultSets((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                            }
                        } else {
                            throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }
                    } else {
                        if (firstReturnEleEleType == null) {
                            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }

                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAllResultSets(firstReturnEleEleType);
                    }
                }
            } else if (queryOperation == QueryOperation.queryAll) {
                if (Tuple2.class.isAssignableFrom(returnType)) {
                    if (firstReturnEleType == null || !firstReturnEleType.isAssignableFrom(List.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (hasRowMapperOrExtractor) {
                        if (lastParamType != null && Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType)) {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                    .queryAllResultSetsAndGetOutParameters((Jdbc.ResultExtractor<?>) args[paramLen - 1]);
                        } else if (Jdbc.BiResultExtractor.class.isAssignableFrom(lastParamType)) {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                    .queryAllResultSetsAndGetOutParameters((Jdbc.BiResultExtractor<?>) args[paramLen - 1]);
                        } else {
                            throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }
                    } else {
                        // WHY isAssignableFrom(RowDataset.class): queryAllResultSetsAndGetOutParameters produces
                        // RowDataset instances, so the declared element type must accept RowDataset (e.g., Dataset,
                        // RowDataset, Cloneable, or Object) rather than the inverted Dataset.class.isAssignableFrom check.
                        if (firstReturnEleEleType == null || !firstReturnEleEleType.isAssignableFrom(com.landawn.abacus.util.RowDataset.class)) {
                            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }

                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).queryAllResultSetsAndGetOutParameters();
                    }

                } else {
                    // WHY: queryAllResultSets returns an ArrayList, so any Collection supertype accepting ArrayList
                    // (e.g. Collection, List) is valid while incompatible collections like Set/Queue are rejected.
                    if (!Collection.class.isAssignableFrom(returnType) || !returnType.isAssignableFrom(ArrayList.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (hasRowMapperOrExtractor) {
                        if (lastParamType != null && Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType)) {
                            return (preparedQuery, args) -> preparedQuery.queryAllResultSets((Jdbc.ResultExtractor<?>) args[paramLen - 1]);
                        } else if (Jdbc.BiResultExtractor.class.isAssignableFrom(lastParamType)) {
                            return (preparedQuery, args) -> preparedQuery.queryAllResultSets((Jdbc.BiResultExtractor<?>) args[paramLen - 1]);
                        } else {
                            throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }
                    } else {
                        // WHY isAssignableFrom(RowDataset.class): queryAllResultSets produces RowDataset instances,
                        // so the declared element type must accept RowDataset (e.g., Dataset, RowDataset, Cloneable, Object).
                        if (firstReturnEleType == null || !firstReturnEleType.isAssignableFrom(com.landawn.abacus.util.RowDataset.class)) {
                            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }

                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).queryAllResultSets();
                    }
                }
            } else if (queryOperation == QueryOperation.streamAll) {
                if (!Stream.class.isAssignableFrom(returnType)) {
                    throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                            + " is not supported by the specified queryOperation: " + queryOperation);
                }

                if (hasRowMapperOrExtractor) {
                    if (lastParamType != null && Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType)) {
                        return (preparedQuery, args) -> preparedQuery.streamAllResultSets((Jdbc.ResultExtractor<?>) args[paramLen - 1]);
                    } else if (Jdbc.BiResultExtractor.class.isAssignableFrom(lastParamType)) {
                        return (preparedQuery, args) -> preparedQuery.streamAllResultSets((Jdbc.BiResultExtractor<?>) args[paramLen - 1]);
                    } else {
                        throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }
                } else {
                    // WHY isAssignableFrom(RowDataset.class): streamAllResultSets yields RowDataset instances,
                    // so the declared element type must accept RowDataset (e.g., Dataset, RowDataset, Cloneable, Object).
                    if (firstReturnEleType == null || !firstReturnEleType.isAssignableFrom(com.landawn.abacus.util.RowDataset.class)) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    return (preparedQuery, args) -> ((CallableQuery) preparedQuery).streamAllResultSets();
                }
            }

            if (Tuple2.class.isAssignableFrom(returnType)
                    && (queryOperation == QueryOperation.list || queryOperation == QueryOperation.query || queryOperation == QueryOperation.DEFAULT)) {
                if (hasRowMapperOrExtractor) {
                    if (lastParamType != null && Jdbc.RowMapper.class.isAssignableFrom(lastParamType)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAndGetOutParameters((Jdbc.RowFilter) args[paramLen - 2],
                                    (Jdbc.RowMapper<?>) args[paramLen - 1]);
                        } else {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAndGetOutParameters((Jdbc.RowMapper<?>) args[paramLen - 1]);
                        }
                    } else if (Jdbc.BiRowMapper.class.isAssignableFrom(lastParamType)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAndGetOutParameters((Jdbc.BiRowFilter) args[paramLen - 2],
                                    (Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        } else {
                            return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAndGetOutParameters((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        }
                    } else if (Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType)) {
                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).queryAndGetOutParameters((Jdbc.ResultExtractor<?>) args[paramLen - 1]);
                    } else if (Jdbc.BiResultExtractor.class.isAssignableFrom(lastParamType)) {
                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery)
                                .queryAndGetOutParameters((Jdbc.BiResultExtractor<?>) args[paramLen - 1]);
                    } else {
                        throw new UnsupportedOperationException("The last parameter type: " + lastParamType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }
                } else {
                    if (firstReturnEleType == null) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                + " is not supported by the specified queryOperation: " + queryOperation);
                    }

                    if (Dataset.class.isAssignableFrom(firstReturnEleType)) {
                        // WHY: QueryOperation.list produces a List (not a Dataset) in Tuple2._1, and
                        // queryAndGetOutParameters produces a RowDataset so the target type must accept RowDataset.
                        if (queryOperation == QueryOperation.list || !firstReturnEleType.isAssignableFrom(com.landawn.abacus.util.RowDataset.class)) {
                            throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                                    + " is not supported by the specified queryOperation: " + queryOperation);
                        }

                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).queryAndGetOutParameters();
                    }

                    // WHY: Without a ResultExtractor, QueryOperation.query produces a RowDataset in Tuple2._1 when the
                    // declared type accepts one (Object, Cloneable). A List-typed first element (Tuple2<List<T>, OutParamResult>)
                    // is still served by listAndGetOutParameters below, as in 4.10.0; rejecting it failed DAO creation.
                    if (queryOperation == QueryOperation.query && firstReturnEleType.isAssignableFrom(com.landawn.abacus.util.RowDataset.class)) {
                        return (preparedQuery, args) -> ((CallableQuery) preparedQuery).queryAndGetOutParameters();
                    }

                    if (firstReturnEleEleType == null || !firstReturnEleType.isAssignableFrom(List.class)) {
                        throw new UnsupportedOperationException(
                                "The return type: " + returnType + " of method: " + fullClassMethodName + " is not supported by the specified queryOperation: "
                                        + queryOperation + ". The first Tuple2 type argument must accept a List result");
                    }

                    return (preparedQuery, args) -> ((CallableQuery) preparedQuery).listAndGetOutParameters(firstReturnEleEleType);
                }
            }

            // Only the branches above produce a Tuple2 (results + OUT parameters). With findFirst/findOnlyOne/queryForSingle/
            // queryForUnique the method fell through to the single-value dispatch, which converts the first column of the
            // first row to a Tuple2 and fails obscurely at execution instead of here at proxy creation.
            if (Tuple2.class.isAssignableFrom(returnType)) {
                throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + fullClassMethodName
                        + " is not supported by the specified queryOperation: " + queryOperation);
            }
        }

        // Not reachable at present: createDao rejects RowMapper/BiRowMapper/ResultExtractor parameters on custom query methods
        // ("not enabled at present"). Kept consistent with the automatic-mapping branches (e.g. Immutable* collection returns).
        if (hasRowMapperOrExtractor) {
            if (Strings.isNotEmpty(mappedByKey) || N.notEmpty(mergedByIds) || N.notEmpty(prefixFieldMap)) {
                throw new UnsupportedOperationException(
                        "RowMapper/ResultExtractor is not supported by method annotated with @MappedByKey/@MergedById/@PrefixFieldMapping: "
                                + fullClassMethodName);
            }

            if (!(queryOperation == QueryOperation.findFirst || queryOperation == QueryOperation.findOnlyOne || queryOperation == QueryOperation.list
                    || queryOperation == QueryOperation.listAll || queryOperation == QueryOperation.query || queryOperation == QueryOperation.queryAll
                    || queryOperation == QueryOperation.stream || queryOperation == QueryOperation.streamAll || queryOperation == QueryOperation.DEFAULT)) {
                throw new UnsupportedOperationException(
                        "RowMapper/ResultExtractor is not supported by queryOperation: " + queryOperation + " in method: " + fullClassMethodName);
            }

            if (hasRowFilter && !(queryOperation == QueryOperation.findFirst || queryOperation == QueryOperation.findOnlyOne
                    || queryOperation == QueryOperation.list || queryOperation == QueryOperation.listAll || queryOperation == QueryOperation.stream
                    || queryOperation == QueryOperation.DEFAULT)) {
                throw new UnsupportedOperationException(
                        "RowFilter is not supported by queryOperation: " + queryOperation + " in method: " + fullClassMethodName);
            }

            if (lastParamType != null && Jdbc.RowMapper.class.isAssignableFrom(lastParamType)) {
                if (isListQuery) {
                    if (returnType.equals(List.class)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery.list((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1]);
                        } else {
                            return (preparedQuery, args) -> preparedQuery.list((Jdbc.RowMapper<?>) args[paramLen - 1]);
                        }
                    } else {
                        final Supplier<Collection<Object>> collectionSupplier = lazyCollectionSupplier(returnType.asSubclass(Collection.class));

                        if (hasRowFilter) {
                            return (preparedQuery, args) -> toDeclaredCollectionType(
                                    preparedQuery.<Object> stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1])
                                            .toCollection(collectionSupplier),
                                    returnType);
                        } else {
                            return (preparedQuery, args) -> toDeclaredCollectionType(
                                    preparedQuery.<Object> stream((Jdbc.RowMapper<?>) args[paramLen - 1]).toCollection(collectionSupplier), returnType);
                        }
                    }
                } else if (u.Optional.class.isAssignableFrom(returnType)) {
                    if (isFindOnlyOne(method, queryOperation)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery.stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .onlyOne();
                        } else {
                            return (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.RowMapper<?>) args[paramLen - 1]);
                        }
                    } else {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery.stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .first();
                        } else {
                            return (preparedQuery, args) -> preparedQuery.findFirst((Jdbc.RowMapper<?>) args[paramLen - 1]);
                        }
                    }
                } else if (Stream.class.isAssignableFrom(returnType)) {
                    if (hasRowFilter) {
                        return (preparedQuery, args) -> preparedQuery.stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1]);
                    } else {
                        return (preparedQuery, args) -> preparedQuery.stream((Jdbc.RowMapper<?>) args[paramLen - 1]);
                    }
                } else {
                    if (Nullable.class.isAssignableFrom(returnType)) {
                        throw new UnsupportedOperationException(
                                "The return type of method: " + method.getName() + " can't be: " + returnType + " when RowMapper/BiRowMapper is specified");
                    }

                    if (isFindOnlyOne(method, queryOperation)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery
                                    .<Object> stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .onlyOne()
                                    .orElse(N.defaultValueOf(returnType));
                        } else {
                            return (preparedQuery, args) -> preparedQuery.<Object> findOnlyOne((Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .orElse(N.defaultValueOf(returnType));
                        }
                    } else {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery
                                    .<Object> stream((Jdbc.RowFilter) args[paramLen - 2], (Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .first()
                                    .orElse(N.defaultValueOf(returnType));
                        } else {
                            return (preparedQuery, args) -> preparedQuery.<Object> findFirst((Jdbc.RowMapper<?>) args[paramLen - 1])
                                    .orElse(N.defaultValueOf(returnType));
                        }
                    }
                }
            } else if (Jdbc.BiRowMapper.class.isAssignableFrom(lastParamType)) {
                if (isListQuery) {
                    if (returnType.equals(List.class)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery.list((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        } else {
                            return (preparedQuery, args) -> preparedQuery.list((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        }
                    } else {
                        final Supplier<Collection<Object>> collectionSupplier = lazyCollectionSupplier(returnType.asSubclass(Collection.class));

                        if (hasRowFilter) {
                            return (preparedQuery, args) -> toDeclaredCollectionType(
                                    preparedQuery.<Object> stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1])
                                            .toCollection(collectionSupplier),
                                    returnType);
                        } else {
                            return (preparedQuery, args) -> toDeclaredCollectionType(
                                    preparedQuery.<Object> stream((Jdbc.BiRowMapper<?>) args[paramLen - 1]).toCollection(collectionSupplier), returnType);
                        }
                    }
                } else if (u.Optional.class.isAssignableFrom(returnType)) {
                    if (isFindOnlyOne(method, queryOperation)) {
                        if (hasRowFilter) {
                            return (preparedQuery,
                                    args) -> preparedQuery.stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1]).onlyOne();
                        } else {
                            return (preparedQuery, args) -> preparedQuery.findOnlyOne((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        }
                    } else {
                        if (hasRowFilter) {
                            return (preparedQuery,
                                    args) -> preparedQuery.stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1]).first();
                        } else {
                            return (preparedQuery, args) -> preparedQuery.findFirst((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                        }
                    }
                } else if (Stream.class.isAssignableFrom(returnType)) {
                    if (hasRowFilter) {
                        return (preparedQuery, args) -> preparedQuery.stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                    } else {
                        return (preparedQuery, args) -> preparedQuery.stream((Jdbc.BiRowMapper<?>) args[paramLen - 1]);
                    }
                } else {
                    if (Nullable.class.isAssignableFrom(returnType)) {
                        throw new UnsupportedOperationException(
                                "The return type of method: " + method.getName() + " can't be: " + returnType + " when RowMapper/BiRowMapper is specified");
                    }

                    if (isFindOnlyOne(method, queryOperation)) {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery
                                    .<Object> stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1])
                                    .onlyOne()
                                    .orElse(N.defaultValueOf(returnType));
                        } else {
                            return (preparedQuery, args) -> preparedQuery.<Object> findOnlyOne((Jdbc.BiRowMapper<?>) args[paramLen - 1])
                                    .orElse(N.defaultValueOf(returnType));
                        }
                    } else {
                        if (hasRowFilter) {
                            return (preparedQuery, args) -> preparedQuery
                                    .<Object> stream((Jdbc.BiRowFilter) args[paramLen - 2], (Jdbc.BiRowMapper<?>) args[paramLen - 1])
                                    .first()
                                    .orElse(N.defaultValueOf(returnType));
                        } else {
                            return (preparedQuery, args) -> preparedQuery.<Object> findFirst((Jdbc.BiRowMapper<?>) args[paramLen - 1])
                                    .orElse(N.defaultValueOf(returnType));
                        }
                    }
                }
            } else {
                if (!(queryOperation == QueryOperation.query || queryOperation == QueryOperation.DEFAULT)) {
                    throw new UnsupportedOperationException(
                            "ResultExtractor/BiResultExtractor is not supported by queryOperation: " + queryOperation + " in method: " + fullClassMethodName);
                }

                if (method.getGenericParameterTypes()[paramLen - 1] instanceof ParameterizedType) {
                    final java.lang.reflect.Type resultExtractorReturnType = ((ParameterizedType) method.getGenericParameterTypes()[paramLen - 1])
                            .getActualTypeArguments()[0];
                    final Class<?> resultExtractorReturnClass = resultExtractorReturnType instanceof Class ? (Class<?>) resultExtractorReturnType
                            : (resultExtractorReturnType instanceof ParameterizedType ? (Class<?>) ((ParameterizedType) resultExtractorReturnType).getRawType()
                                    : null);

                    if (resultExtractorReturnClass != null && !ClassUtil.wrap(returnType).isAssignableFrom(ClassUtil.wrap(resultExtractorReturnClass))) {
                        throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + method.getName()
                                + " is not assignable from the return type of ResultExtractor: " + resultExtractorReturnClass);
                    }
                }

                if (Jdbc.ResultExtractor.class.isAssignableFrom(lastParamType)) {
                    return (preparedQuery, args) -> preparedQuery.query((Jdbc.ResultExtractor<?>) args[paramLen - 1]);
                } else {
                    return (preparedQuery, args) -> preparedQuery.query((Jdbc.BiResultExtractor<?>) args[paramLen - 1]);
                }
            }
        } else if (Strings.isNotEmpty(mappedByKey)) {
            // The declared map value type may be a supertype of the entity (documented). Mapping into it loses the
            // entity's own properties and fails outright for an abstract/interface supertype, so map the entity and let
            // its instances satisfy the declared type.
            final Class<?> targetEntityClass = entityClass;
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(targetEntityClass);
            final PropInfo propInfo = entityInfo.getPropInfo(mappedByKey);
            if (propInfo == null) {
                throw new IllegalArgumentException("No property found with name: " + mappedByKey + " in class: " + targetEntityClass);
            }
            final Function<Object, Object> keyExtractor = propInfo::getPropValue;
            final List<String> mergedByKey = N.isEmpty(mergedByIds) ? N.asList(mappedByKey) : mergedByIds;
            final Supplier<Map<Object, Object>> mapSupplier = lazyMapSupplier(method.getAnnotation(MappedByKey.class).mapClass());
            final Jdbc.ResultExtractor<Dataset> datasetExtractor = Jdbc.ResultExtractor.toDataset(targetEntityClass, prefixFieldMap);

            return (preparedQuery, args) -> {
                final Dataset dataset = preparedQuery.query(datasetExtractor);
                final List<Object> entities = dataset.toMergedEntities(mergedByKey, dataset.columnNames(), prefixFieldMap, targetEntityClass);

                return Stream.of(entities).toMap(keyExtractor, Fn.identity(), mapSupplier);
            };
        } else if (N.notEmpty(mergedByIds)) {
            if (Collection.class.isAssignableFrom(returnType) || u.Optional.class.isAssignableFrom(returnType)) {
                // As for @MappedByKey: the declared element type may be a supertype, but only the entity is instantiable.
                final Class<?> targetEntityClass = entityClass;
                final boolean isCollection = Collection.class.isAssignableFrom(returnType);
                // Created whenever the return type is a Collection (it is lazy, resolved on first use): the copy below is taken whenever
                // the merged list's class is not assignable to the return type, which does not depend on ArrayList being assignable.
                final Supplier<Collection<Object>> collectionSupplier = isCollection ? lazyCollectionSupplier(returnType.asSubclass(Collection.class)) : null;
                final Jdbc.ResultExtractor<Dataset> datasetExtractor = Jdbc.ResultExtractor.toDataset(targetEntityClass, prefixFieldMap);

                return (preparedQuery, args) -> {
                    final Dataset dataset = preparedQuery.query(datasetExtractor);
                    final List<Object> mergedEntities = dataset.toMergedEntities(mergedByIds, dataset.columnNames(), prefixFieldMap, targetEntityClass);

                    if (isCollection) {
                        if (returnType.isAssignableFrom(mergedEntities.getClass())) {
                            return mergedEntities;
                        } else {
                            final Collection<Object> c = collectionSupplier.get();
                            c.addAll(mergedEntities);

                            return toDeclaredCollectionType(c, returnType);
                        }
                    } else {
                        if ((isFindOnlyOne(method, queryOperation) || isQueryForUnique(method, queryOperation)) && N.size(mergedEntities) > 1) {
                            throw new DuplicateResultException("More than one record found by the query defined or generated in method: " + method.getName());
                        }

                        return N.isEmpty(mergedEntities) ? Optional.empty() : Optional.of(N.firstOrNullIfEmpty(mergedEntities));
                    }
                };
            } else {
                throw new UnsupportedOperationException("The return type: " + returnType + " of method: " + method.getName()
                        + " is not supported by method annotated with @MergedById. Supported return types are Optional/List/Collection/Iterable");
            }
        } else if (isExists) {
            if (queryOperation == QueryOperation.DEFAULT && isNotExistsMethodName(method.getName())) {
                return (preparedQuery, args) -> preparedQuery.notExists();
            } else {
                return (preparedQuery, args) -> preparedQuery.exists();
            }
        } else if (isListQuery) {
            checkReturnEleTypeResolved(firstReturnEleType, returnType, fullClassMethodName);

            if (returnType.equals(List.class) || returnType.equals(Collection.class) || returnType.equals(ArrayList.class)) {
                return (preparedQuery, args) -> preparedQuery.list(BiRowMapper.to(firstReturnEleType, prefixFieldMap));
            } else {
                final Supplier<Collection<Object>> collectionSupplier = lazyCollectionSupplier(returnType.asSubclass(Collection.class));

                return (preparedQuery, args) -> toDeclaredCollectionType(
                        preparedQuery.query(Jdbc.collectionCollector(BiRowMapper.to(firstReturnEleType, prefixFieldMap), collectionSupplier.get())),
                        returnType);
            }
        } else if (Dataset.class.isAssignableFrom(returnType)) {
            if (fetchColumnByEntityClass) {
                final Jdbc.ResultExtractor<Dataset> datasetExtractor = Jdbc.ResultExtractor.toDataset(entityClass, prefixFieldMap);
                return (preparedQuery, args) -> preparedQuery.query(datasetExtractor);
            } else {
                return (preparedQuery, args) -> preparedQuery.query();
            }
        } else if (Stream.class.isAssignableFrom(returnType)) {
            checkReturnEleTypeResolved(firstReturnEleType, returnType, fullClassMethodName);

            return (preparedQuery, args) -> preparedQuery.stream(BiRowMapper.to(firstReturnEleType, prefixFieldMap));
        } else if (u.Optional.class.isAssignableFrom(returnType) || Nullable.class.isAssignableFrom(returnType)) {
            checkReturnEleTypeResolved(firstReturnEleType, returnType, fullClassMethodName);

            if (Nullable.class.isAssignableFrom(returnType)) {
                // Honor the uniqueness contract of findOnlyOne/selectOnlyOne method names (and queryForUnique)
                // for Nullable returns too, like every other single-result branch does, instead of silently
                // reading the first row.
                if (isQueryForUnique(method, queryOperation) || isFindOnlyOne(method, queryOperation)) {
                    return (preparedQuery, args) -> preparedQuery.queryForUniqueValue(firstReturnEleType);
                } else {
                    return (preparedQuery, args) -> preparedQuery.queryForSingleValue(firstReturnEleType);
                }
            } else {
                if (isFindFirst(method, queryOperation)) {
                    return (preparedQuery, args) -> preparedQuery.findFirst(BiRowMapper.to(firstReturnEleType, prefixFieldMap));
                } else if (isFindOnlyOne(method, queryOperation)) {
                    return (preparedQuery, args) -> preparedQuery.findOnlyOne(BiRowMapper.to(firstReturnEleType, prefixFieldMap));
                } else if (isQueryForUnique(method, queryOperation)) {
                    return (preparedQuery, args) -> preparedQuery.queryForUniqueNonNull(firstReturnEleType);
                } else {
                    return (preparedQuery, args) -> preparedQuery.queryForSingleNonNull(firstReturnEleType);
                }
            }
        } else {
            if (isFindOrListTargetClass(returnType)) {
                // Honor the uniqueness contract of queryForUnique (explicit op or method-name prefix) for
                // bean/Map/List/array returns too, not just findOnlyOne: both promise DuplicateResultException
                // when more than one row is found, rather than silently reading the first row.
                if (isFindOnlyOne(method, queryOperation) || isQueryForUnique(method, queryOperation)) {
                    return (preparedQuery, args) -> preparedQuery.findOnlyOne(Jdbc.BiRowMapper.to(returnType, prefixFieldMap)).orElseNull();
                } else {
                    return (preparedQuery, args) -> preparedQuery.findFirst(Jdbc.BiRowMapper.to(returnType, prefixFieldMap)).orElseNull();
                }
            } else if (void.class.equals(returnType) || Void.class.equals(returnType)) {
                // A void SELECT runs only for its side effect (e.g. SELECT ... FOR UPDATE, SELECT pg_advisory_xact_lock(?)).
                // Reading it as a single value converted the first column to void and failed every call. Its rows are read to
                // the end rather than only executed: a driver fetching through a cursor (e.g. PostgreSQL with a fetch size in a
                // transaction) runs the query, and locks its rows, only as far as they are fetched. The uniqueness contract of
                // findOnlyOne/queryForUnique is honored as by every other single-result dispatch.
                final boolean unique = isFindOnlyOne(method, queryOperation) || isQueryForUnique(method, queryOperation);

                return (preparedQuery, args) -> {
                    final long rowCount = executeAndReadAllRows(preparedQuery);

                    if (unique && rowCount > 1) {
                        throw new DuplicateResultException("More than one record found by the query defined or generated in method: " + method.getName());
                    }

                    return null;
                };
            } else {
                return createSingleQueryFunction(returnType, method, queryOperation);
            }
        }
    }

    /**
     * Executes the prepared query and, if its first result is a result set, reads that result set to the end,
     * discarding the rows. A statement that returns no result set (e.g. {@code SELECT ... INTO} a table) is only
     * executed. The query is closed afterwards unless {@code closeAfterExecution(false)} was set.
     *
     * @param preparedQuery the prepared query to execute
     * @return the number of rows read, or {@code 0} if the first result is not a result set
     * @throws SQLException if executing the statement or reading its result set fails
     */
    private static long executeAndReadAllRows(final AbstractQuery<?, ?> preparedQuery) throws SQLException {
        return preparedQuery.executeThenApply((stmt, isResultSet) -> {
            if (!isResultSet) {
                return 0L;
            }

            // Cursor drivers can repeat a fetch failure while closing the same result set.
            return JdbcFailures.useAndClose(stmt.getResultSet(), rs -> {
                long rowCount = 0;
                while (rs.next()) {
                    rowCount++;
                }
                return rowCount;
            });
        });
    }

    /**
     * Checks that the field name of every {@code prefix=fieldName} entry of a method's {@code @PrefixFieldMapping} names a
     * property of the class the rows are mapped into.
     *
     * <p>WHY: the field name was never checked. A typo or a nested path ({@code "c=billing.city"}, which the 4.10.0 Javadoc
     * gave as an example and which never worked) resolves to no property, so the entry was dropped: a
     * {@code @MergedById}/{@code @MappedByKey} method returned its entities without the nested object and without any
     * exception, and a method mapping each row failed at its first call, on the column carrying the prefix.</p>
     *
     * <p>The field name is looked up as the mappers look it up (leniently, see {@code BeanInfo.getPropInfo}). A method
     * mapping each row, or reading a {@code Dataset} through the entity class, applies the entries to the properties of
     * {@code targetClass} only (to the leading segment of a column label); the merge of a
     * {@code @MergedById}/{@code @MappedByKey} method applies them at every nesting level, so with
     * {@code includeNestedBeans} the field name may also name a property of a bean nested in {@code targetClass}.
     * Non-bean target types on row-mapped methods are already rejected eagerly at DAO initialization; the
     * {@code targetClass == null || !Beans.isBeanClass(targetClass)} guard remains defensive (for example, when a
     * DAO's {@code entityClass} is not a bean class on a {@code Dataset}-returning method).</p>
     *
     * @param prefixFieldMap the parsed, non-empty prefix-to-field-name mapping
     * @param targetClass the class the method's rows are mapped into, or {@code null} if unknown
     * @param includeNestedBeans whether a property of a bean (or of the bean elements of a collection) nested in
     *        {@code targetClass} is accepted too
     * @param fullClassMethodName the fully qualified class and method name, used for the error message
     * @throws IllegalArgumentException if a field name resolves to no such property
     */
    private static void checkPrefixFieldNames(final Map<String, String> prefixFieldMap, final Class<?> targetClass, final boolean includeNestedBeans,
            final String fullClassMethodName) throws IllegalArgumentException {
        if (targetClass == null || !Beans.isBeanClass(targetClass)) {
            return;
        }

        for (final Map.Entry<String, String> entry : prefixFieldMap.entrySet()) {
            final String fieldName = entry.getValue();

            if (fieldName == null || !isPropOfBean(targetClass, fieldName, includeNestedBeans)) {
                throw new IllegalArgumentException("The field name of the entry: \"" + entry.getKey() + "=" + fieldName
                        + "\" configured by @PrefixFieldMapping on method: " + fullClassMethodName + " is not a property of class: "
                        + ClassUtil.getCanonicalClassName(targetClass) + (includeNestedBeans ? " (or of a bean nested in it)" : "")
                        + ". It must name a direct property: a nested path belongs in the column alias after the prefix");
            }
        }
    }

    /**
     * Returns whether {@code propName} resolves to a property of {@code beanClass} or, with {@code includeNestedBeans}, of
     * a bean class reachable from it through bean-typed properties and collections of beans (the nesting levels a merge
     * into {@code beanClass} descends into).
     *
     * @param beanClass the root bean class
     * @param propName the property name to resolve
     * @param includeNestedBeans whether the nested bean classes are searched too
     * @return {@code true} if a searched bean class has such a property
     */
    private static boolean isPropOfBean(final Class<?> beanClass, final String propName, final boolean includeNestedBeans) {
        if (ParserUtil.getBeanInfo(beanClass).getPropInfo(propName) != null) {
            return true;
        } else if (!includeNestedBeans) {
            return false;
        }

        final Set<Class<?>> visitedClasses = new HashSet<>();
        final ArrayDeque<Class<?>> pendingClasses = new ArrayDeque<>();
        visitedClasses.add(beanClass);
        pendingClasses.add(beanClass);

        while (!pendingClasses.isEmpty()) {
            for (final PropInfo propInfo : ParserUtil.getBeanInfo(pendingClasses.poll()).propInfoList) {
                final com.landawn.abacus.type.Type<?> propBeanType = propInfo.type.isCollection() ? propInfo.type.elementType() : propInfo.type;

                if (propBeanType == null || !propBeanType.isBean() || !visitedClasses.add(propBeanType.javaType())) {
                    continue;
                }

                if (ParserUtil.getBeanInfo(propBeanType.javaType()).getPropInfo(propName) != null) {
                    return true;
                }

                pendingClasses.add(propBeanType.javaType());
            }
        }

        return false;
    }

    // Fails DAO creation instead of every invocation when a raw or wildcard generic return type (e.g.
    // List, Stream, Nullable<?>) leaves the element type unresolved.
    /**
     * Ensures the element type of a generic return type was resolved.
     *
     * @param firstReturnEleType the resolved first element type, or {@code null} if unresolvable
     * @param returnType the method's return type, used for the error message
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @throws UnsupportedOperationException if {@code firstReturnEleType} is {@code null}
     */
    private static void checkReturnEleTypeResolved(final Class<?> firstReturnEleType, final Class<?> returnType, final String fullClassMethodName)
            throws UnsupportedOperationException {
        if (firstReturnEleType == null) {
            throw new UnsupportedOperationException("The element type of the return type: " + returnType + " in method: " + fullClassMethodName
                    + " can't be resolved. Raw or wildcard generic return types are not supported");
        }
    }

    /**
     * Returns {@code true} if query result rows can be materialized into the given class directly: a bean or record
     * class, or a {@code Map}, {@code List}, or {@code Object[]} type.
     *
     * @param cls the candidate target class
     * @return {@code true} if the class is a supported find/list result target
     */
    private static boolean isFindOrListTargetClass(final Class<?> cls) {
        return Beans.isBeanClass(cls) || Map.class.isAssignableFrom(cls) || List.class.isAssignableFrom(cls) || Object[].class.isAssignableFrom(cls)
                || Beans.isRecordClass(cls);
    }

    /**
     * Adapts a collection created by {@link Suppliers#ofCollection(Class)} (or {@code N.newCollection(Class)}) for
     * the declared return type to an instance of that type.
     *
     * <p>For an {@code Immutable*} type those factories create the plain mutable JDK counterpart (e.g. an
     * {@code ArrayList} for {@code ImmutableList}), meant to be filled and then wrapped; returned unwrapped, the
     * proxy would fail every call with {@link ClassCastException}.</p>
     *
     * @param c the filled collection
     * @param returnType the declared collection return type of the DAO method
     * @return {@code c} itself if it is already an instance of {@code returnType}, otherwise its matching
     *         {@code Immutable*} wrapper (or {@code c} unchanged if there is none)
     */
    private static Collection<?> toDeclaredCollectionType(final Collection<?> c, final Class<?> returnType) {
        if (returnType.isInstance(c)) {
            return c;
        } else if (ImmutableList.class.isAssignableFrom(returnType) && c instanceof final List<?> list) {
            return ImmutableList.wrap(list);
        } else if (com.landawn.abacus.util.ImmutableNavigableSet.class.isAssignableFrom(returnType) && c instanceof final java.util.NavigableSet<?> set) {
            return com.landawn.abacus.util.ImmutableNavigableSet.wrap(set);
        } else if (com.landawn.abacus.util.ImmutableSortedSet.class.isAssignableFrom(returnType) && c instanceof final java.util.SortedSet<?> set) {
            return com.landawn.abacus.util.ImmutableSortedSet.wrap(set);
        } else if (ImmutableSet.class.isAssignableFrom(returnType) && c instanceof final Set<?> set) {
            return ImmutableSet.wrap(set);
        } else {
            return c;
        }
    }

    /**
     * Maps the declared return type of a custom query method to the type whose instance is returned for it: a
     * {@code List} for {@code Iterable} or another interface that an {@code ArrayList} implements but no collection
     * factory instantiates (e.g. {@code SequencedCollection}), a {@code LinkedHashSet} for {@code SequencedSet}, and an
     * {@code ImmutableList} for the abstract {@code ImmutableCollection}. Without it such a method fell through to the
     * single-value dispatch, or failed every call creating the result collection. Any other type is returned unchanged.
     *
     * @param declaredReturnType the declared return type of the method
     * @return the type of the returned instance
     */
    private static Class<?> resolveQueryReturnType(final Class<?> declaredReturnType) {
        if (com.landawn.abacus.util.ImmutableCollection.class.equals(declaredReturnType)) {
            return ImmutableList.class;
        } else if (java.util.SequencedSet.class.equals(declaredReturnType)) {
            // WHY: no collection factory instantiates the interface (Suppliers.ofCollection rejects it as abstract), so
            // DAO creation accepted the method and every call failed after the query had run. LinkedHashSet keeps the row order.
            return java.util.LinkedHashSet.class;
        } else if (declaredReturnType.isInterface() && Iterable.class.isAssignableFrom(declaredReturnType)
                && declaredReturnType.isAssignableFrom(ArrayList.class)
                && !(Collection.class.equals(declaredReturnType) || List.class.equals(declaredReturnType))) {
            return List.class;
        }

        return declaredReturnType;
    }

    private static Class<?> effectiveMethodReturnType(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        final Type genericType = method.getGenericReturnType();
        if (!daoTypeBindings.isEmpty() && (genericType instanceof TypeVariable<?> || genericType instanceof GenericArrayType)) {
            final Class<?> resolved = rawClassOfBoundType(genericType, daoTypeBindings);

            if (resolved != null) {
                return resolved;
            }
        }

        return method.getReturnType();
    }

    /**
     * Returns the method's parameter types with each parameter declared by a type variable of a parameterized DAO super-interface
     * or an array of that type (e.g. {@code T} or {@code T[]}) resolved through {@code daoTypeBindings}.
     * Any other parameter, or one whose variable is unbound, keeps its erasure.
     *
     * @param method the DAO method
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the effective parameter types (the erased array itself when nothing is resolved)
     */
    private static Class<?>[] effectiveMethodParameterTypes(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        // Reflection returns a private copy. Substitute resolved parameter types directly into it.
        final Class<?>[] result = method.getParameterTypes();
        if (daoTypeBindings.isEmpty() || result.length == 0) {
            return result;
        }

        final Type[] genericTypes = method.getGenericParameterTypes();
        // getGenericParameterTypes() may omit synthetic/implicit parameters. Map positions only when the lengths agree.
        if (genericTypes.length != result.length) {
            return result;
        }

        for (int i = 0; i < genericTypes.length; i++) {
            if (genericTypes[i] instanceof TypeVariable<?> || genericTypes[i] instanceof GenericArrayType) {
                final Class<?> resolved = rawClassOfBoundType(genericTypes[i], daoTypeBindings);
                if (resolved != null && result[i].isAssignableFrom(resolved)) {
                    result[i] = resolved;
                }
            }
        }
        return result;
    }

    private static Class<?> rawClassOfBoundType(final Type type, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        if (type == null) {
            return null;
        }

        final Type resolved = resolveBoundType(type, daoTypeBindings);

        if (resolved instanceof final Class<?> cls) {
            return cls;
        } else if (resolved instanceof final ParameterizedType pt && pt.getRawType() instanceof final Class<?> rawCls) {
            return rawCls;
        } else if (resolved instanceof final GenericArrayType array) {
            // The runtime component of T[] for T = Map<String, Long> is Map.class. Deep resolution
            // retains its type arguments for serialization, but a JDBC row needs the raw array class.
            final Class<?> component = rawClassOfBoundType(array.getGenericComponentType(), daoTypeBindings);
            return component == null ? null : component.arrayType();
        }

        return null;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static Supplier<Collection<Object>> lazyCollectionSupplier(final Class<? extends Collection> returnType) {
        // Resolve on first invocation rather than at proxy creation so an uninstantiable Collection subtype on an
        // unused method does not reject createDao, and an invocation failure still runs inside the query cleanup block.
        final AtomicReference<Supplier<? extends Collection<Object>>> ref = new AtomicReference<>();

        return () -> {
            Supplier<? extends Collection<Object>> supplier = ref.get();

            if (supplier == null) {
                supplier = Suppliers.ofCollection(returnType);
                ref.compareAndSet(null, supplier);
            }

            return supplier.get();
        };
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static Supplier<Map<Object, Object>> lazyMapSupplier(final Class<? extends Map> returnType) {
        final AtomicReference<Supplier<? extends Map<Object, Object>>> ref = new AtomicReference<>();

        return () -> {
            Supplier<? extends Map<Object, Object>> supplier = ref.get();

            if (supplier == null) {
                supplier = Suppliers.ofMap(returnType);
                ref.compareAndSet(null, supplier);
            }

            return supplier.get();
        };
    }

    // A ParameterizedType may copy its argument array on every access. Fetch it once per level.
    private static Type typeArgument(final Type type, final int index, final Map<TypeVariable<?>, Type> bindings) {
        if (resolveBoundType(type, bindings) instanceof final ParameterizedType parameterized) {
            final Type[] arguments = parameterized.getActualTypeArguments();
            return index < arguments.length ? arguments[index] : null;
        }
        return null;
    }

    /**
     * Resolves the raw class of the first type argument of the method's generic return type (e.g. {@code User} in
     * {@code List<User>} or the key type in {@code Map<K, V>}), applying {@code daoTypeBindings} when the method is
     * inherited from a parameterized super-interface.
     *
     * @param method the method whose generic return type is inspected
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the raw class of the first type argument, or {@code null} if the return type is not parameterized or
     *         the argument cannot be resolved to a class
     */
    private static Class<?> getFirstReturnEleType(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        return rawClassOfBoundType(typeArgument(method.getGenericReturnType(), 0, daoTypeBindings), daoTypeBindings);
    }

    /**
     * Resolves the raw class of the second type argument of the method's generic return type (e.g. the value type in
     * {@code Map<K, V>} or the second element of a {@code Tuple2}).
     *
     * @param method the method whose generic return type is inspected
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the raw class of the second type argument, or {@code null} if there is no second type argument or it
     *         cannot be resolved to a class
     */
    private static Class<?> getSecondReturnEleType(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        return rawClassOfBoundType(typeArgument(method.getGenericReturnType(), 1, daoTypeBindings), daoTypeBindings);
    }

    /**
     * Resolves the raw class two generic levels into the method's return type: the first type argument of the first
     * type argument (e.g. {@code User} in {@code List<List<User>>}).
     *
     * @param method the method whose generic return type is inspected
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the raw class at the second nesting level, or {@code null} if the return type is not parameterized two
     *         levels deep or the type cannot be resolved to a class
     */
    private static Class<?> getFirstReturnEleEleType(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        final Type first = typeArgument(method.getGenericReturnType(), 0, daoTypeBindings);
        return rawClassOfBoundType(typeArgument(first, 0, daoTypeBindings), daoTypeBindings);
    }

    /**
     * Resolves the raw class three generic levels into the method's return type: the first type argument of the
     * first type argument of the first type argument (e.g. {@code User} in {@code List<List<List<User>>>}).
     *
     * @param method the method whose generic return type is inspected
     * @param daoTypeBindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the raw class at the third nesting level, or {@code null} if the return type is not parameterized three
     *         levels deep or the type cannot be resolved to a class
     */
    private static Class<?> getFirstReturnEleEleEleType(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
        final Type first = typeArgument(method.getGenericReturnType(), 0, daoTypeBindings);
        final Type second = typeArgument(first, 0, daoTypeBindings);
        return rawClassOfBoundType(typeArgument(second, 0, daoTypeBindings), daoTypeBindings);
    }

    /**
     * Binds the statement arguments of an annotated method. Static names are checked when the proxy is built.
     * Fragment-supplied names are resolved after expansion. Stored procedures may leave OUT markers unbound.
     * When enabled, the system-time aliases share one clock reading per execution or batch row.
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @param paramTypes the method's resolved parameter types
     * @param parameters argument roles in statement order
     * @return the setter for one invocation, or {@code null} if there are no parameters to bind here
     * @throws UnsupportedOperationException if the arguments cannot supply the query's parameters, a procedure mixes
     *         named and positional inputs, or an explicit name would be overwritten by automatic time binding
     */
    private static Jdbc.BiParametersSetter<AbstractQuery<?, ?>, Object[]> createParametersSetter(final QueryInfo queryInfo, final String fullClassMethodName,
            final Class<?>[] paramTypes, final QueryParameters parameters) {
        if (queryInfo.isBatch) {
            // Batches bind each row at addBatch, including system-time parameters.
            return null;
        }

        if (queryInfo.isNamedQuery && !queryInfo.isProcedure) {
            return namedParametersSetter(queryInfo, fullClassMethodName, paramTypes, parameters);
        }

        final int[] indexes = parameters.indexes;
        if (indexes.length == 0) {
            // A procedure call can have OUT parameters only.
            return null;
        }
        if (queryInfo.isProcedure && N.anyMatch(parameters.names, Objects::nonNull)) {
            return procedureParametersSetter(queryInfo, fullClassMethodName, indexes, parameters.names);
        }

        final boolean[] bindLists = parameters.bindLists;
        if (indexes.length == 1) {
            final int index = indexes[0];
            final Class<?> type = paramTypes[index];

            if (bindLists[0]) {
                return (query, args) -> {
                    final PositionalBindings bindings = new PositionalBindings(query, 1);
                    bindings.addList(args[index]);
                    bindings.finish();
                };
            }
            if (queryInfo.isSingleParameter) {
                return (query, args) -> query.setObject(1, args[index]);
            }
            if (queryInfo.isProcedure && Map.class.isAssignableFrom(type)) {
                return (query, args) -> ((CallableQuery) query).setMapParameters((Map<?, ?>) args[index]);
            }
            if (Collection.class.isAssignableFrom(type)) {
                return (query, args) -> query.setParameters((Collection<?>) args[index]);
            }
            if (Object[].class.isAssignableFrom(type)) {
                return (query, args) -> query.setParameters((Object[]) args[index]);
            }
            return (query, args) -> query.setObject(1, args[index]);
        }

        if (parameters.fragments.length == 0) {
            return AbstractQuery::setParameters;
        }

        // The method index skips text fragments. The JDBC index also accounts for empty or expanded lists.
        return (query, args) -> {
            final PositionalBindings bindings = new PositionalBindings(query, 1);
            for (int i = 0; i < indexes.length; i++) {
                if (bindLists[i]) {
                    bindings.addList(args[indexes[i]]);
                } else {
                    bindings.add(args[indexes[i]]);
                }
            }
            bindings.finish();
        };
    }

    /** Named procedure inputs use the driver's named setters, even with positional SQL markers. */
    private static BiParametersSetter<AbstractQuery<?, ?>, Object[]> procedureParametersSetter(final QueryInfo queryInfo, final String methodName,
            final int[] indexes, final String[] names) {
        if (N.anyMatch(names, Objects::isNull)) {
            throw new UnsupportedOperationException("In method: " + methodName + ", either all procedure parameters must be bound with @Bind or none");
        }

        // Two IN arguments with the same name would overwrite each other. OUT markers can be left unbound.
        final Set<String> uniqueNames = HashSet.newHashSet(names.length);
        for (int i = 0; i < names.length; i++) {
            if (Strings.isBlank(names[i])) {
                throw new UnsupportedOperationException("In method: " + methodName + ", parameters[" + indexes[i]
                        + "]: @Bind on a procedure parameter must specify a non-empty name when named binding is used");
            }
            if (!uniqueNames.add(names[i])) {
                throw new UnsupportedOperationException(
                        "In method: " + methodName + ", multiple method parameters are bound to the same named parameter: " + names[i]);
            }
        }

        if (queryInfo.isNamedQuery && queryInfo.autoSetSysTimeParam) {
            checkNoReservedSysTimeBinding(uniqueNames, methodName);
        }

        return (query, args) -> ((CallableQuery) query).bindArguments(args, indexes, names);
    }

    /** Resolves explicit names or the supported single-argument forms for a non-procedure named query. */
    private static BiParametersSetter<AbstractQuery<?, ?>, Object[]> namedParametersSetter(final QueryInfo queryInfo, final String methodName,
            final Class<?>[] paramTypes, final QueryParameters parameters) {
        final int[] indexes = parameters.indexes;
        final String[] names = parameters.names;
        final boolean dynamic = queryInfo.fragmentsContainNamedParameters && parameters.fragments.length > 0;

        if (names.length == 1 && names[0] == null) {
            final int index = indexes[0];
            final Class<?> type = paramTypes[index];

            if (queryInfo.isSingleParameter) {
                if (dynamic) {
                    return new FragmentSingleParameterSetter(queryInfo, index, methodName);
                }

                // Bind by name so repeated markers and a leading system-time parameter work correctly.
                final List<String> sqlNames = queryInfo.parsedSql.namedParameters();
                final String name = singleNonSystemParameterName(queryInfo, sqlNames);
                if (name == null) {
                    throw new UnsupportedOperationException(singleParameterMismatchMessage(queryInfo, sqlNames, methodName));
                }
                return (query, args) -> ((NamedQuery) query).setObject(name, args[index]);
            }

            if (Beans.isBeanClass(type) || Beans.isRecordClass(type)) {
                return (query, args) -> ((NamedQuery) query).setParameters(args[index]);
            }
            if (Map.class.isAssignableFrom(type)) {
                return (query, args) -> ((NamedQuery) query).setMapParameters((Map<?, ?>) args[index]);
            }
            if (EntityId.class.isAssignableFrom(type)) {
                return (query, args) -> ((NamedQuery) query).setParameters((EntityId) args[index]);
            }

            throw new UnsupportedOperationException("In method: " + methodName
                    + ", parameters for named query have to be bound with names through annotation @Bind, or Map/Entity with getter/setter methods. Can not be: "
                    + ClassUtil.getSimpleClassName(type));
        }

        for (int i = 0; i < names.length; i++) {
            if (names[i] == null) {
                final int index = indexes[i];
                throw new UnsupportedOperationException("In method: " + methodName + ", parameters[" + index + "]: "
                        + ClassUtil.getSimpleClassName(paramTypes[index]) + " is not bound with parameter named through annotation @Bind");
            }
        }

        final Set<String> bound = validateNamedParameterBindings(queryInfo, names, methodName);
        if (dynamic) {
            return new FragmentNamedParametersSetter(queryInfo, methodName, indexes, names, bound);
        }
        if (names.length == 0) {
            return null;
        }
        if (names.length == 1) {
            final int index = indexes[0];
            final String name = names[0];
            return (query, args) -> ((NamedQuery) query).setObject(name, args[index]);
        }
        return (query, args) -> ((NamedQuery) query).bindArguments(args, indexes, names);
    }

    /**
     * Builds the setter that binds one element of the batch collection of a {@code collectionAsSingleParameter} batch
     * method as one value. Positional SQL and procedure calls bind it at index 1. Named (non-procedure) SQL binds it by
     * the name of its only named parameter, ignoring the reserved system-time parameters when they are auto-set (the
     * add-batch action of {@code prepareQuery} binds those for each row). That name is resolved here from the static SQL;
     * when fragments may add named parameters (and the method has fragment parameters) it is only known per invocation,
     * so {@code null} is returned and each batch call binds by the name {@link #expandSingleBatchParameterSql} resolves
     * (and checks) on its expanded SQL.
     *
     * <p>WHY by name: binding at index 1 put each row's value on the first named marker, so with a leading
     * {@code :now} the value was overwritten by the injected time and the real parameter stayed unbound, and a
     * repeated parameter ({@code WHERE a = :x OR b = :x}) got the value only at its first occurrence. The non-batch
     * path of {@link #createParametersSetter} binds by name for the same reason.</p>
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param hasFragmentParams whether the method has {@code @SqlFragment}/{@code @SqlFragmentList}/{@code @BindList}
     *        parameters, which may change the SQL per invocation
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @return the setter for one batch element, or {@code null} for named (non-procedure) SQL whose fragments may add
     *         named parameters, when the method has fragment parameters ({@code hasFragmentParams})
     * @throws UnsupportedOperationException if the static named SQL (fragments cannot add named parameters, or the method
     *         has no fragment parameters) does not have exactly one named parameter besides the auto-set system-time
     *         parameters
     */
    private static Jdbc.BiParametersSetter<? super AbstractQuery<?, ?>, Object> createSingleBatchParameterSetter(final QueryInfo queryInfo,
            final boolean hasFragmentParams, final String fullClassMethodName) throws UnsupportedOperationException {
        if (!queryInfo.isNamedQuery || queryInfo.isProcedure) {
            return ColumnOne.SET_OBJECT;
        }

        // WHY hasFragmentParams: without fragment parameters the static SQL is the SQL of every call, so a mismatch is rejected
        // at DAO creation, also when fragmentsContainNamedParameters is set (every call failed instead).
        if (queryInfo.fragmentsContainNamedParameters && hasFragmentParams) {
            return null;
        }

        final String singleParamName = singleNonSystemParameterName(queryInfo, queryInfo.parsedSql.namedParameters());

        if (singleParamName == null) {
            throw new UnsupportedOperationException(singleBatchParameterMismatchMessage(queryInfo, queryInfo.parsedSql.namedParameters(), fullClassMethodName));
        }

        return bindSingleBatchParameter(singleParamName);
    }

    /**
     * Returns the setter binding one element of a {@code collectionAsSingleParameter} batch to the named parameter
     * {@code paramName} (at every occurrence).
     *
     * @param paramName the only non-system named parameter of the SQL
     * @return the setter for one batch element
     */
    private static Jdbc.BiParametersSetter<AbstractQuery<?, ?>, Object> bindSingleBatchParameter(final String paramName) {
        return (preparedQuery, value) -> ((NamedQuery) preparedQuery).setObject(paramName, value);
    }

    private static boolean isInjectedTimeParameter(final QueryInfo queryInfo, final String name) {
        return queryInfo.autoSetSysTimeParam && (JdbcUtil.PN_NOW.equals(name) || JdbcUtil.PN_SYS_TIME.equals(name) || JdbcUtil.PN_SYS_DATE.equals(name));
    }

    /** Static statements can also reuse this immutable binding plan as their add-batch action. */
    private record TimeParameters(boolean now, boolean sysTime, boolean sysDate)
            implements Throwables.BiConsumer<AbstractQuery<?, ?>, PreparedStatement, SQLException> {
        static TimeParameters of(final List<String> names) {
            final boolean now = names.contains(JdbcUtil.PN_NOW);
            final boolean sysTime = names.contains(JdbcUtil.PN_SYS_TIME);
            final boolean sysDate = names.contains(JdbcUtil.PN_SYS_DATE);
            return now || sysTime || sysDate ? new TimeParameters(now, sysTime, sysDate) : null;
        }

        void bind(final AbstractQuery<?, ?> query) throws SQLException {
            // A single clock reading keeps both timestamp aliases identical and the date consistent at midnight.
            final java.sql.Timestamp timestamp = Dates.currentTimestamp();
            if (now) {
                setSysTimestampParam(query, JdbcUtil.PN_NOW, timestamp);
            }
            if (sysTime) {
                setSysTimestampParam(query, JdbcUtil.PN_SYS_TIME, timestamp);
            }
            if (sysDate) {
                setSysDateParam(query, JdbcUtil.PN_SYS_DATE, new java.sql.Date(timestamp.getTime()));
            }
        }

        @Override
        public void accept(final AbstractQuery<?, ?> query, final PreparedStatement statement) throws SQLException {
            bind(query);
            statement.addBatch();
        }
    }

    /**
     * Returns the only distinct named parameter in {@code paramNames}, ignoring the reserved system-time parameters
     * when {@code queryInfo} auto-sets them.
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param paramNames the named parameters of the SQL, in order and possibly repeated
     * @return the only distinct non-system named parameter, or {@code null} if there is none or more than one
     */
    private static String singleNonSystemParameterName(final QueryInfo queryInfo, final List<String> paramNames) {
        String result = null;

        for (int i = 0, size = paramNames.size(); i < size; i++) {
            final String paramName = paramNames.get(i);

            if (isInjectedTimeParameter(queryInfo, paramName)) {
                continue;
            }

            if (result == null) {
                result = paramName;
            } else if (!result.equals(paramName)) {
                return null;
            }
        }

        return result;
    }

    private static String singleBatchParameterMismatchMessage(final QueryInfo queryInfo, final List<String> paramNames, final String fullClassMethodName) {
        return "In method: " + fullClassMethodName
                + ", a batch method with collectionAsSingleParameter binds each element by name and requires exactly one non-system named SQL parameter, but found: "
                + nonSystemParameterNames(queryInfo, paramNames);
    }

    private static String singleParameterMismatchMessage(final QueryInfo queryInfo, final List<String> paramNames, final String fullClassMethodName) {
        return "In method: " + fullClassMethodName
                + ", collectionAsSingleParameter without @Bind requires exactly one non-system named SQL parameter, but found: "
                + nonSystemParameterNames(queryInfo, paramNames);
    }

    /** Checks names known only after substitution, before obtaining a connection or preparing the statement. */
    private interface FragmentParametersSetter extends BiParametersSetter<AbstractQuery<?, ?>, Object[]> {
        void validate(List<String> sqlNames);
    }

    /** One implicit value bound to every occurrence of the sole non-system name. */
    private record FragmentSingleParameterSetter(QueryInfo queryInfo, int argIndex, String fullClassMethodName) implements FragmentParametersSetter {
        @Override
        public void validate(final List<String> sqlNames) {
            resolveParamName(sqlNames);
        }

        /**
         * Returns the named parameter the argument is bound to.
         *
         * @param paramNames the named parameters of the expanded SQL, in order and possibly repeated
         * @return the only distinct non-system named parameter
         * @throws IllegalArgumentException if the expanded SQL does not have exactly one non-system named parameter
         */
        private String resolveParamName(final List<String> paramNames) throws IllegalArgumentException {
            // WHY the shared scan: it allocates nothing on success, while a set of the names was built on every call.
            final String singleParamName = singleNonSystemParameterName(queryInfo, paramNames);

            if (singleParamName == null) {
                throw new IllegalArgumentException(singleParameterMismatchMessage(queryInfo, paramNames, fullClassMethodName));
            }

            return singleParamName;
        }

        @Override
        public void accept(final AbstractQuery<?, ?> preparedQuery, final Object[] args) throws SQLException {
            final NamedQuery namedQuery = (NamedQuery) preparedQuery;

            namedQuery.setObject(resolveParamName(namedQuery.parameterNames()), args[argIndex]);
        }
    }

    /**
     * All explicit names must occur in the expanded SQL, and each marker must have a source.
     * Checking only the first condition left newly introduced markers unset until driver execution.
     * The method's set of bindings is built once. Repeated markers require no extra binding.
     */
    private record FragmentNamedParametersSetter(QueryInfo queryInfo, String methodName, int[] indexes, String[] names, Set<String> bound)
            implements FragmentParametersSetter {
        @Override
        public void validate(final List<String> sqlNames) {
            for (int i = 0, size = sqlNames.size(); i < size; i++) {
                final String name = sqlNames.get(i);
                if (!bound.contains(name) && !isInjectedTimeParameter(queryInfo, name)) {
                    throw new IllegalArgumentException("In method: " + methodName + ", no binding for named parameter in expanded SQL: " + name);
                }
            }
            for (final String name : names) {
                if (!sqlNames.contains(name)) {
                    throw new IllegalArgumentException("In method: " + methodName + ", @Bind name not found in expanded SQL: " + name);
                }
            }
        }

        @Override
        public void accept(final AbstractQuery<?, ?> preparedQuery, final Object[] args) throws SQLException {
            ((NamedQuery) preparedQuery).bindArguments(args, indexes, names);
        }
    }

    /**
     * Returns the distinct named parameters in {@code paramNames}, in order, without the reserved system-time parameters
     * when {@code queryInfo} auto-sets them; for the message of a single-parameter mismatch.
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param paramNames the named parameters of the SQL, in order and possibly repeated
     * @return the distinct non-system named parameters
     */
    private static Set<String> nonSystemParameterNames(final QueryInfo queryInfo, final List<String> paramNames) {
        final Set<String> requiredParamNames = new LinkedHashSet<>(paramNames);

        if (queryInfo.autoSetSysTimeParam) {
            requiredParamNames.remove(JdbcUtil.PN_NOW);
            requiredParamNames.remove(JdbcUtil.PN_SYS_TIME);
            requiredParamNames.remove(JdbcUtil.PN_SYS_DATE);
        }

        return requiredParamNames;
    }

    /**
     * Checks explicit bindings and methods with no statement arguments. Each static marker needs a source.
     * {@link #validateBindNames} has already checked the opposite direction for static SQL. Additional
     * names introduced by fragments are checked when the expanded query is prepared.
     */
    private static Set<String> validateNamedParameterBindings(final QueryInfo queryInfo, final String[] boundParamNames, final String fullClassMethodName)
            throws UnsupportedOperationException {
        final Set<String> boundParamNameSet = HashSet.newHashSet(boundParamNames.length);
        final List<String> duplicateParamNames = new ArrayList<>();

        for (final String paramName : boundParamNames) {
            if (Strings.isBlank(paramName)) {
                throw new UnsupportedOperationException(
                        "In method: " + fullClassMethodName + ", every @Bind on a named-query parameter must specify a non-empty name");
            }

            if (!boundParamNameSet.add(paramName) && !duplicateParamNames.contains(paramName)) {
                duplicateParamNames.add(paramName);
            }
        }

        if (N.notEmpty(duplicateParamNames)) {
            throw new UnsupportedOperationException(
                    "In method: " + fullClassMethodName + ", multiple method parameters are bound to the same named parameter: " + duplicateParamNames);
        }

        final Set<String> missing = new HashSet<>(queryInfo.parsedSql.namedParameters());

        if (queryInfo.autoSetSysTimeParam) {
            checkNoReservedSysTimeBinding(boundParamNameSet, fullClassMethodName);
            missing.remove(JdbcUtil.PN_NOW);
            missing.remove(JdbcUtil.PN_SYS_TIME);
            missing.remove(JdbcUtil.PN_SYS_DATE);
        }

        missing.removeAll(boundParamNameSet);
        if (!missing.isEmpty()) {
            throw new UnsupportedOperationException(
                    "In method: " + fullClassMethodName + ", named SQL parameters and @Bind names do not match. Missing bindings: " + missing);
        }
        return boundParamNameSet;
    }

    /**
     * Rejects a {@code @Bind} name that is a reserved system-time parameter ({@code now}, {@code sysTime} or
     * {@code sysDate}); called only when {@code injectCurrentTimeParameters} applies, because the injected current time
     * is bound after the method arguments and would silently overwrite the caller's value.
     *
     * @param boundParamNames the {@code @Bind} names declared on the method's parameters
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @throws UnsupportedOperationException if a binding name is a reserved system-time parameter
     */
    private static void checkNoReservedSysTimeBinding(final Collection<String> boundParamNames, final String fullClassMethodName)
            throws UnsupportedOperationException {
        if (boundParamNames.contains(JdbcUtil.PN_NOW) || boundParamNames.contains(JdbcUtil.PN_SYS_TIME) || boundParamNames.contains(JdbcUtil.PN_SYS_DATE)) {
            throw new UnsupportedOperationException("In method: " + fullClassMethodName
                    + ", cannot manually bind reserved system-time parameters (:now, :sysTime, :sysDate) when injectCurrentTimeParameters is enabled");
        }
    }

    // A procedure whose SQL uses named parameters is prepared as a CallableQuery, not a NamedQuery;
    // both declare named setters but share no common interface for them.
    /**
     * Sets a named timestamp parameter on the prepared query, dispatching to {@link CallableQuery} or
     * {@link NamedQuery} as appropriate.
     *
     * @param preparedQuery the query to bind; must be a {@link CallableQuery} or {@link NamedQuery}
     * @param parameterName the named parameter to set
     * @param value the timestamp value to bind
     * @throws SQLException if setting the parameter fails
     * @throws IllegalArgumentException if {@code preparedQuery} is a {@link NamedQuery} and {@code parameterName}
     *         is not a named parameter of that query
     */
    private static void setSysTimestampParam(final AbstractQuery<?, ?> preparedQuery, final String parameterName, final java.sql.Timestamp value)
            throws SQLException, IllegalArgumentException {
        if (preparedQuery instanceof CallableQuery) {
            ((CallableQuery) preparedQuery).setTimestamp(parameterName, value);
        } else {
            ((NamedQuery) preparedQuery).setTimestamp(parameterName, value);
        }
    }

    /**
     * Sets a named date parameter on the prepared query, dispatching to {@link CallableQuery} or
     * {@link NamedQuery} as appropriate.
     *
     * @param preparedQuery the query to bind; must be a {@link CallableQuery} or {@link NamedQuery}
     * @param parameterName the named parameter to set
     * @param value the date value to bind
     * @throws SQLException if setting the parameter fails
     * @throws IllegalArgumentException if {@code preparedQuery} is a {@link NamedQuery} and {@code parameterName}
     *         is not a named parameter of that query
     */
    private static void setSysDateParam(final AbstractQuery<?, ?> preparedQuery, final String parameterName, final java.sql.Date value)
            throws SQLException, IllegalArgumentException {
        if (preparedQuery instanceof CallableQuery) {
            ((CallableQuery) preparedQuery).setDate(parameterName, value);
        } else {
            ((NamedQuery) preparedQuery).setDate(parameterName, value);
        }
    }

    /** Keywords that may stand between {@code INSERT} and an {@code INTO}-less target (MySQL's). */
    private static final Set<String> INSERT_TARGET_MODIFIERS = Set.of("LOW_PRIORITY", "DELAYED", "HIGH_PRIORITY", "IGNORE");

    /**
     * Tokens that, right after {@code TOP (...)}, show that {@code TOP} was the target table followed by its column list
     * (MySQL's {@code INSERT top (a) VALUES ...}, SQL Server's {@code INSERT [top] (a) OUTPUT ...}) rather than SQL Server's
     * {@code TOP (n)} clause, which a target follows.
     */
    private static final Set<String> TOP_TABLE_COLUMN_LIST_FOLLOWERS = Set.of("VALUES", "VALUE", "SELECT", "TABLE", "WITH", "OUTPUT", ";");

    /**
     * Reads the target of the outer INSERT, ignoring comments, quoted text and INSERTs inside CTEs: the name after its
     * {@code INTO}, or, without a top-level {@code INTO}, the first name after {@code INSERT} and its modifiers (MySQL and
     * SQL Server accept {@code INSERT users (...) VALUES ...}; SQL Server's {@code TOP (n) [PERCENT]} is a modifier, a
     * MySQL table named {@code top} is not). Returns {@code null} for a shape without an identifiable target, leaving key
     * selection to the driver.
     */
    private static String insertTargetTable(final String sql) {
        final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
        int depth = 0;
        int statementDepth = -1;
        boolean insert = false;
        // WHY: an INTO-less INSERT gave no target, so an insert into the DAO's own table was taken for one into another
        // table and its generated key was no longer written back to the entity (4.9.3 did). The first name is only a
        // candidate, as it may be a keyword: an INTO before the inserted values (SQLite's INSERT OR REPLACE INTO, Oracle's
        // INSERT ALL INTO) still decides. The INTO of SQL Server's OUTPUT ... INTO clause names where OUTPUT writes, and an
        // INTO after a ';' belongs to another statement: the candidate is the target at an OUTPUT or a ';'.
        String targetWithoutInto = null;
        // SQL Server's TOP (n): the TOP token (kept in case it was a MySQL table named top), whether its group is open,
        // and whether that group has just closed (a PERCENT may follow).
        String topToken = null;
        boolean topGroupOpen = false;
        boolean afterTopGroup = false;
        // Reading a qualified name reads the token after it too, which is then the next one to examine.
        boolean tokenPending = false;

        while (tokenPending || cursor.next()) {
            tokenPending = false;
            final String token = cursor.token();

            if ("(".equals(token)) {
                // WHY: a group right after TOP (...) shows that TOP was a MySQL table named top, followed by its column list and
                // a parenthesized query (INSERT top (a) (SELECT 1) UNION (SELECT 2)), rather than SQL Server's TOP (n), which a
                // target follows: the UNION after the query was taken for the target.
                if (afterTopGroup && depth == statementDepth) {
                    afterTopGroup = false;
                    targetWithoutInto = topToken;
                }

                depth++;
            } else if (")".equals(token)) {
                depth--;

                if (topGroupOpen && depth == statementDepth) {
                    topGroupOpen = false;
                    afterTopGroup = true;
                }
            } else {
                if (statementDepth < 0) {
                    statementDepth = depth;
                }

                if (depth != statementDepth) {
                    continue;
                }

                if (afterTopGroup) {
                    afterTopGroup = false;

                    if ("PERCENT".equalsIgnoreCase(token)) {
                        continue;
                    }

                    if (TOP_TABLE_COLUMN_LIST_FOLLOWERS.contains(token.toUpperCase(Locale.ROOT))) {
                        targetWithoutInto = topToken;
                    }
                }

                if ("INSERT".equalsIgnoreCase(token)) {
                    // WHY: a top-level INSERT after the candidate begins another statement, which a SQL Server batch need not
                    // separate by ';' (INSERT users (a) EXEC p INSERT INTO audit ...): its INTO was taken for the target.
                    if (insert && targetWithoutInto != null) {
                        return targetWithoutInto;
                    }

                    insert = true;
                } else if (insert && "INTO".equalsIgnoreCase(token)) {
                    if (!cursor.next()) {
                        break;
                    }

                    final StringBuilder table = new StringBuilder(cursor.token());
                    appendQualifiedNameParts(cursor, table);
                    return table.toString();
                } else if (insert && ("VALUES".equalsIgnoreCase(token) || "SELECT".equalsIgnoreCase(token) || ";".equals(token))) {
                    return targetWithoutInto;
                } else if (insert && targetWithoutInto != null && "OUTPUT".equalsIgnoreCase(token)) {
                    return targetWithoutInto;
                } else if (insert && targetWithoutInto == null && !INSERT_TARGET_MODIFIERS.contains(token.toUpperCase(Locale.ROOT))) {
                    final StringBuilder table = new StringBuilder(token);
                    tokenPending = appendQualifiedNameParts(cursor, table);

                    if (topToken == null && "TOP".equalsIgnoreCase(token) && tokenPending && table.length() == token.length() && "(".equals(cursor.token())) {
                        topToken = token;
                        topGroupOpen = true;
                    } else {
                        targetWithoutInto = table.toString();
                    }
                }
            }
        }

        return targetWithoutInto == null && afterTopGroup ? topToken : targetWithoutInto;
    }

    /**
     * Appends the remaining parts of a qualified name whose first token is already in {@code name}: depending on quoting,
     * a qualified name may be one token or several tokens separated by dots. SQL Server's table variable ({@code @tv}) is
     * read as one name too: the cursor splits it into {@code @} and {@code tv}.
     *
     * @param cursor the cursor positioned on the name's first token
     * @param name the name read so far
     * @return {@code true} if the cursor is positioned on the token after the name, {@code false} if no token follows it
     */
    private static boolean appendQualifiedNameParts(final SqlParser.TokenCursor cursor, final StringBuilder name) {
        while (cursor.next()) {
            final String next = cursor.token();

            if (name.charAt(name.length() - 1) == '.' || next.startsWith(".") || (name.length() == 1 && name.charAt(0) == '@')) {
                name.append(next);
            } else {
                return true;
            }
        }

        return false;
    }

    /**
     * Resolves table identifiers on the execution connection, respecting its current namespace and its identifier case
     * rules (case folding, quoted-name case, case-insensitive matching).
     */
    private static boolean sameTable(final Connection conn, final String insertTable, final String daoTable) throws SQLException {
        if (Strings.isEmpty(insertTable) || Strings.isEmpty(daoTable)) {
            return false;
        }

        if (insertTable.equals(daoTable)) {
            return true;
        }

        try {
            final SqlIdentifierUtil.QualifiedName parsedInsert = SqlIdentifierUtil.parseQualifiedName(insertTable, cs.tableName);
            final SqlIdentifierUtil.QualifiedName parsedDao = SqlIdentifierUtil.parseQualifiedName(daoTable, cs.tableName);
            final String[] insertParts = parsedInsert.parts();
            final String[] daoParts = parsedDao.parts();

            // A Unicode fold can change length (for example, straße -> STRASSE). Only reject a
            // different spelling without consulting the database when both names are simple ASCII.
            final String insertName = insertParts[insertParts.length - 1];
            final String daoName = daoParts[daoParts.length - 1];
            if (!insertName.equalsIgnoreCase(daoName) && Strings.isAsciiPrintable(insertName) && Strings.isAsciiPrintable(daoName)) {
                return false;
            }

            final DatabaseMetaData metadata = conn.getMetaData();
            final boolean[] insertDelimited = parsedInsert.exact();
            final boolean[] daoDelimited = parsedDao.exact();
            // Compare both names under one driver case rule. Connection-supplied qualifiers are already stored names.
            final int storageCase = N.contains(insertDelimited, false) || N.contains(daoDelimited, false) ? SqlIdentifierUtil.unquotedIdentifierCase(metadata)
                    : 0;
            final boolean folded = parsedInsert.foldUnquotedParts(storageCase);
            parsedDao.foldUnquotedParts(storageCase);

            if (insertParts.length == daoParts.length) {
                return sameIdentifierParts(metadata, insertParts, insertDelimited, daoParts, daoDelimited, folded);
            }

            // An explicit qualifier may name the current namespace or an entirely different table. Resolve it on the
            // connection actually executing the INSERT, rather than guessing by the unqualified table name.
            final boolean hasSchemas = metadata.supportsSchemasInTableDefinitions();
            final String schema = hasSchemas ? JdbcUtil.getCurrentSchema(conn) : null;
            final String catalog = metadata.supportsCatalogsInTableDefinitions() ? conn.getCatalog() : null;
            return sameIdentifierParts(metadata, qualifyTable(insertParts, hasSchemas, catalog, schema), qualifyDelimited(insertDelimited, hasSchemas),
                    qualifyTable(daoParts, hasSchemas, catalog, schema), qualifyDelimited(daoDelimited, hasSchemas), folded);
        } catch (final IllegalArgumentException e) {
            // Unexpanded fragments and dialect-specific target syntax are not entity-table matches.
            return false;
        }
    }

    /** Compares normalized names, including the current namespace when only one spelling supplied it. */
    private static boolean sameIdentifierParts(final DatabaseMetaData metadata, final String[] a, final boolean[] aDelimited, final String[] b,
            final boolean[] bDelimited, final boolean folded) throws SQLException {
        if (a.length != b.length) {
            return false;
        }
        if (Arrays.equals(a, b)) {
            return true;
        }

        if ("H2".equalsIgnoreCase(metadata.getDatabaseProductName())) {
            // CASE_INSENSITIVE_IDENTIFIERS folds table names to uppercase, but H2 still permits
            // distinct schemas "Billing" and "BILLING". Treating the latter as the DAO's schema
            // could request an unrelated column and write its value back as the generated ID.
            final int last = a.length - 1;
            if (last > 0 && !Objects.equals(a[last - 1], b[last - 1])) {
                return false;
            }

            // H2 accepts catalog case variants only when DATABASE_TO_UPPER is disabled.
            if (last > 1 && !Objects.equals(a[0], b[0]) && (a[0] == null || metadata.storesUpperCaseIdentifiers() || !a[0].equalsIgnoreCase(b[0]))) {
                return false;
            }

            return a[last].equals(b[last])
                    || (!metadata.supportsMixedCaseQuotedIdentifiers() && a[last].toUpperCase(Locale.ROOT).equals(b[last].toUpperCase(Locale.ROOT)));
        }

        // A wrapper may implement only one of these capabilities. Ask once for each rule
        // that can affect the match, even when other parts of the name use different quoting.
        boolean checkQuoted = false;
        boolean checkUnquoted = false;
        for (int i = 0; i < a.length; i++) {
            if (Objects.equals(a[i], b[i])) {
                continue;
            }
            if (a[i] == null || !a[i].equalsIgnoreCase(b[i])) {
                return false;
            }
            if (aDelimited[i] || bDelimited[i]) {
                checkQuoted = true;
            } else {
                checkUnquoted = true;
            }
        }

        return (!checkQuoted || !metadata.supportsMixedCaseQuotedIdentifiers()) && (!checkUnquoted || (!folded && !metadata.supportsMixedCaseIdentifiers()));
    }

    /** Expands per-part delimiter flags to match {@link #qualifyTable(String[], boolean, String, String)}. */
    private static boolean[] qualifyDelimited(final boolean[] delimited, final boolean hasSchemas) {
        if (delimited.length >= 3) {
            return delimited;
        }

        final boolean[] qualified = { false, false, delimited[delimited.length - 1] };
        if (delimited.length == 2) {
            qualified[hasSchemas ? 1 : 0] = delimited[0];
        }
        return qualified;
    }

    /** Fills omitted catalog/schema components with the connection's already-resolved namespace. */
    private static String[] qualifyTable(final String[] parts, final boolean hasSchemas, final String catalog, final String schema) {
        if (parts.length >= 3) {
            return parts;
        }

        final String[] qualified = { catalog, schema, parts[parts.length - 1] };
        if (parts.length == 2) {
            qualified[hasSchemas ? 1 : 0] = parts[0];
        }
        return qualified;
    }

    private static final String[] PRIMARY_KEY_TABLE_FIELDS = { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME" };

    /**
     * Selects another table's generated key before the INSERT executes. A primary key may be supplied by the caller,
     * while a different column holds the generated identity. Verify generation metadata before requesting a column.
     * When primary-key metadata is unavailable (including a non-conforming null result), the reader below requires
     * an unambiguous single generated column.
     */
    private static String[] customInsertKeyColumnNames(final Connection conn, final String insertTable) throws SQLException {
        if (Strings.isEmpty(insertTable)) {
            return null;
        }

        final SqlIdentifierUtil.QualifiedName name;
        try {
            name = SqlIdentifierUtil.parseQualifiedName(insertTable, cs.tableName);
        } catch (final IllegalArgumentException e) {
            return null; // Dialect-specific targets can still use an unambiguous driver-generated key.
        }

        final DatabaseMetaData metadata;
        final String[] qualified;
        final ResultSet primaryKeys;
        try {
            metadata = conn.getMetaData();
            name.foldUnquotedParts(metadata);
            final boolean hasSchemas = metadata.supportsSchemasInTableDefinitions();
            final String catalog = conn.getCatalog();
            qualified = qualifyTable(name.parts(), hasSchemas, catalog, hasSchemas ? JdbcUtil.getCurrentSchema(conn) : null);
            qualified[0] = SqlIdentifierUtil.metadataCatalog(metadata, qualified[0], catalog);
            if (hasSchemas && qualified[1] == null) {
                return null; // A null schema filter could select a different table outside the connection's search path.
            }

            // Unlike getColumns, getPrimaryKeys takes literal schema/table names, not search patterns.
            primaryKeys = metadata.getPrimaryKeys(qualified[0], qualified[1], qualified[2]);
        } catch (final SQLException e) {
            if (!JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
            return null;
        } catch (final UnsupportedOperationException | AbstractMethodError e) {
            return null;
        }

        // Only an unavailable lookup permits the driver fallback. Once a cursor was returned, a failure
        // reading or closing it must stop the INSERT, even if the driver reports an unsupported feature.
        final String key = JdbcFailures.useAndClose(primaryKeys, keys -> {
            if (keys == null) {
                // JDBC specifies an empty ResultSet, but tolerate wrappers returning null for unavailable metadata.
                return null;
            }
            // Compare stored names only with other metadata rows. The requested spelling may differ on a
            // case-insensitive lookup, and a driver can omit a qualifier on one of several duplicate rows.
            final String[] resolved = new String[PRIMARY_KEY_TABLE_FIELDS.length];
            String columnName = null;
            while (keys.next()) {
                final String column = keys.getString("COLUMN_NAME");
                if (Strings.isEmpty(column)) {
                    // A malformed row is not an empty lookup. Falling back could write before detecting ambiguity.
                    throw new SQLException("Missing primary-key column name for custom INSERT into " + insertTable);
                }
                if (columnName != null && !columnName.equals(column)) {
                    throw new SQLException("A custom INSERT into another table cannot return a scalar key for a composite primary key: " + insertTable);
                }

                for (int i = 0; i < resolved.length; i++) {
                    final String stored = keys.getString(PRIMARY_KEY_TABLE_FIELDS[i]);
                    if (stored == null) {
                        continue;
                    }
                    if (resolved[i] != null && !resolved[i].equals(stored)) {
                        throw new SQLException("Conflicting primary-key tables for custom INSERT into " + insertTable);
                    }
                    // getColumns matches patterns against the stored spelling. Keep omitted qualifiers unchanged.
                    resolved[i] = stored;
                    qualified[i] = stored;
                }
                columnName = column;
            }
            return columnName;
        });
        return key == null ? null : new String[] { customInsertGeneratedKeyColumn(metadata, qualified, key) };
    }

    /** Verifies a known scalar primary key, or selects a unique generated alternative, without executing the INSERT. */
    private static String customInsertGeneratedKeyColumn(final DatabaseMetaData metadata, final String[] table, final String primaryKey) throws SQLException {
        final String name;
        try {
            name = JdbcFailures.useAndClose(
                    metadata.getColumns(table[0], JdbcUtil.escapeMetadataPattern(metadata, table[1]), JdbcUtil.escapeMetadataPattern(metadata, table[2]), null),
                    columns -> findGeneratedKeyColumn(columns, table, primaryKey));
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // Once a PK is known, losing its generation metadata must not silently fall back to returning that supplied PK.
            throw new SQLException(
                    "Cannot determine the generated key for custom INSERT into " + Arrays.toString(table) + "; use explicit generated-key columns", e);
        }

        if (name == null) {
            throw new SQLException("Cannot determine an unambiguous generated key for custom INSERT into " + Arrays.toString(table) + " with primary key "
                    + primaryKey + "; use explicit generated-key columns");
        }
        return name;
    }

    private static String findGeneratedKeyColumn(final ResultSet columns, final String[] table, final String primaryKey) throws SQLException {
        if (columns == null) {
            // As for getPrimaryKeys, tolerate a non-conforming null result: the generation metadata is then unknown.
            throw new SQLException("Column metadata is unavailable");
        }

        final Set<String> identities = new HashSet<>();
        final Set<String> generated = new HashSet<>();
        boolean primaryKeyFound = false;
        boolean complete = true;

        while (columns.next()) {
            // getColumns takes patterns; also filter returned identifiers in case a driver cannot escape wildcards.
            // A row whose TABLE_CAT or TABLE_SCHEM is null is accepted: a driver that does not report the catalog or
            // schema (or a database without one) cannot contradict the requested one, and skipping its rows left the
            // primary key unfound, so no generated-key column could be chosen.
            final String catalog = columns.getString("TABLE_CAT");
            final String schema = columns.getString("TABLE_SCHEM");
            if (!table[2].equals(columns.getString("TABLE_NAME")) || (table[0] != null && catalog != null && !table[0].equals(catalog))
                    || (table[1] != null && schema != null && !table[1].equals(schema))) {
                continue;
            }

            final String name = columns.getString("COLUMN_NAME");
            final String autoIncrement = columns.getString("IS_AUTOINCREMENT");
            final String generatedColumn = columns.getString("IS_GENERATEDCOLUMN");
            final boolean identity = "YES".equalsIgnoreCase(autoIncrement);
            final boolean computed = "YES".equalsIgnoreCase(generatedColumn);
            primaryKeyFound |= primaryKey.equals(name);
            complete &= (identity || "NO".equalsIgnoreCase(autoIncrement)) && (computed || "NO".equalsIgnoreCase(generatedColumn));

            // A generated primary key remains the explicit key contract even when other computed columns exist.
            // Defaults are not proof: a caller-supplied PK with a default still need not be the generated identity.
            if (primaryKey.equals(name) && (identity || computed)) {
                return name;
            }
            if (identity) {
                identities.add(name);
            }
            if (identity || computed) {
                generated.add(name);
            }
        }

        if (primaryKeyFound && complete) {
            if (identities.size() == 1) {
                return identities.iterator().next();
            }
            if (identities.isEmpty() && generated.size() == 1) {
                return generated.iterator().next();
            }
        }
        return null;
    }

    /**
     * The SQL of one DAO method invocation with its fragments substituted: the text to prepare and, for a named query,
     * its parse (otherwise the method's static parse), and, when expanded by {@link #expandSingleBatchParameterSql}, the
     * named parameter each element of the {@code collectionAsSingleParameter} batch is bound to ({@code null} otherwise).
     */
    private record ExpandedSql(String query, ParsedSql parsedSql, String singleBatchParamName) {
    }

    /**
     * Substitutes the SQL-fragment arguments of one invocation into the method's SQL, re-parsing the result of a named query.
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param args the invocation arguments
     * @param fragments the SQL fragment bindings in declaration order, empty for a static query
     * @return the expanded SQL (the static SQL when the method has no fragments)
     * @throws ParsingException if a fragment argument value whose type renders as JSON cannot be converted to SQL text
     * @throws UncheckedIOException if rendering such a fragment value as JSON fails while reading a value
     * @throws IllegalArgumentException if the SQL left after fragment substitution cannot be parsed
     */
    private static ExpandedSql expandSql(final QueryInfo queryInfo, final Object[] args, final FragmentBinding[] fragments)
            throws ParsingException, UncheckedIOException, IllegalArgumentException {
        String query = queryInfo.sql;
        ParsedSql parsedSql = queryInfo.parsedSql;

        if (fragments.length > 0) {
            // The SQL mapper replaces named markers with "?". Start with the original names even
            // for callable statements, or a fragment introducing another name mixes marker styles.
            if (queryInfo.isNamedQuery) {
                query = parsedSql.originalSql();
            }

            if (fragments.length == 1) {
                query = Strings.replaceAll(query, fragments[0].placeholder, fragments[0].render(args));
            } else {
                final String[] replacements = new String[fragments.length];

                for (int i = 0; i < replacements.length; i++) {
                    replacements[i] = fragments[i].render(args);
                }

                query = substituteFragments(query, fragments, replacements);
            }

            if (queryInfo.isNamedQuery) {
                parsedSql = ParsedSql.parse(query);
                // Preserve the caller's SQL style for inline calls and the mapper's JDBC markers for mapped calls.
                query = queryInfo.mappedProcedure ? mappedSql(parsedSql) : parsedSql.originalSql();
            }
        }

        return new ExpandedSql(query, parsedSql, null);
    }

    // Scan the template once. Replacing in the previous result also rewrote literal text like '{b}' supplied
    // for {a}, making the SQL depend on the declaration order of the method parameters.
    private static String substituteFragments(final String sql, final FragmentBinding[] fragments, final String[] replacements) {
        final StringBuilder result = new StringBuilder(sql.length());
        int start = 0;

        for (int pos = sql.indexOf('{'); pos >= 0; pos = sql.indexOf('{', pos + 1)) {
            for (int i = 0; i < fragments.length; i++) {
                final String token = fragments[i].placeholder;
                if (sql.startsWith(token, pos)) {
                    result.append(sql, start, pos).append(Objects.toString(replacements[i], ""));
                    start = pos + token.length();
                    pos = start - 1;
                    break;
                }
            }
        }

        return result.append(sql, start, sql.length()).toString();
    }

    /**
     * Expands the SQL of one invocation of a batch method with {@code collectionAsSingleParameter} and
     * {@code fragmentsContainNamedParameters} (named, non-procedure SQL) and checks that it has exactly one named parameter
     * besides the auto-set system-time parameters, the parameter each batch element is bound to.
     *
     * <p>WHY before the batch's transaction scope begins: a mismatch is an argument error, like the other argument checks
     * of the batch call, so it is rejected before the statement is prepared and before a failure could mark an enclosing
     * Spring transaction rollback-only. It is also checked for a {@code null} or empty batch, which executes no
     * statement, as the other argument checks are. The name resolved here is the one every element of this call is bound
     * to, so it is not looked up again per element.</p>
     *
     * @param queryInfo the parsed metadata of the method's SQL query
     * @param args the invocation arguments
     * @param fragments the SQL fragment bindings in declaration order, empty for a static query
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @return the expanded SQL, to be prepared by {@code prepareQuery} without expanding the fragments again, with the
     *         resolved {@linkplain ExpandedSql#singleBatchParamName() parameter name} the batch elements are bound to
     * @throws ParsingException if a fragment argument value whose type renders as JSON cannot be converted to SQL text
     * @throws UncheckedIOException if rendering such a fragment value as JSON fails while reading a value
     * @throws IllegalArgumentException if the expanded SQL cannot be parsed or does not have exactly one non-system named parameter
     */
    private static ExpandedSql expandSingleBatchParameterSql(final QueryInfo queryInfo, final Object[] args, final FragmentBinding[] fragments,
            final String fullClassMethodName) throws ParsingException, UncheckedIOException, IllegalArgumentException {
        final ExpandedSql expandedSql = expandSql(queryInfo, args, fragments);
        final List<String> paramNames = expandedSql.parsedSql().namedParameters();
        final String singleParamName = singleNonSystemParameterName(queryInfo, paramNames);

        if (singleParamName == null) {
            throw new IllegalArgumentException(singleBatchParameterMismatchMessage(queryInfo, paramNames, fullClassMethodName));
        }

        return new ExpandedSql(expandedSql.query(), expandedSql.parsedSql(), singleParamName);
    }

    /**
     * Resolve repeated OUT annotations in declaration order. Validate the names and positions before the driver sees
     * them, including a whitespace-only name which otherwise looks like a missing name in diagnostics.
     */
    private static OutParameter[] outParameters(final Method method, final boolean isProcedure, final String fullClassMethodName) {
        final OutParameter[] parameters = method.getAnnotationsByType(OutParameter.class);

        if (parameters.length == 0) {
            return parameters;
        }

        if (!isProcedure) {
            throw new UnsupportedOperationException(
                    "@OutParameter annotations are only supported by @Query methods with procedure=true, in method: " + fullClassMethodName);
        }

        final Set<String> names = new HashSet<>();
        final Set<Integer> positions = new HashSet<>();

        for (final OutParameter parameter : parameters) {
            final String name = parameter.name();
            final int position = parameter.position();
            final int scale = parameter.scale();
            final String typeName = parameter.typeName();

            if (name.isEmpty()) {
                if (position < 0) {
                    throw new UnsupportedOperationException(
                            "One of the attribute: (name, position) of @OutParameter must be set in method: " + fullClassMethodName);
                } else if (position == 0) {
                    throw new UnsupportedOperationException("@OutParameter position must be greater than 0 in method: " + fullClassMethodName);
                } else if (!positions.add(position)) {
                    throw new UnsupportedOperationException("Duplicate @OutParameter position " + position + " in method: " + fullClassMethodName);
                }
            } else if (position != -1) {
                // WHY != -1 (not >= 0): -1 is the default unset sentinel; any other value (including negative values
                // like -2) set alongside 'name' means both location attributes were supplied.
                throw new UnsupportedOperationException(
                        "Only one of the attribute: (name, position) of @OutParameter can be set in method: " + fullClassMethodName);
            } else if (name.isBlank()) {
                throw new UnsupportedOperationException("@OutParameter name must not be blank in method: " + fullClassMethodName);
            } else if (!names.add(name)) {
                throw new UnsupportedOperationException("Duplicate @OutParameter name '" + name + "' in method: " + fullClassMethodName);
            }

            if (scale < -1) {
                throw new UnsupportedOperationException("@OutParameter scale must be >= 0 (or -1 when unset) in method: " + fullClassMethodName);
            }

            if (!typeName.isEmpty() && typeName.isBlank()) {
                throw new UnsupportedOperationException("@OutParameter typeName must not be blank in method: " + fullClassMethodName);
            }

            if (scale >= 0 && !typeName.isEmpty()) {
                throw new UnsupportedOperationException(
                        "Only one of the attributes: (scale, typeName) of @OutParameter can be set in method: " + fullClassMethodName);
            }
        }

        if (!names.isEmpty() && !positions.isEmpty()) {
            throw new UnsupportedOperationException("Cannot mix named and positional @OutParameter annotations on the same method: " + fullClassMethodName);
        }

        return parameters;
    }

    /** Selects the method's fetch behavior once, including the extra row needed to detect duplicate results. */
    private static Throwables.Consumer<AbstractQuery<?, ?>, SQLException> fetchConfiguration(final QueryInfo queryInfo, final Method method,
            final Map<TypeVariable<?>, Type> daoTypeBindings, final Class<?> effectiveReturnType, final Class<?> queryReturnType,
            final MergedById mergedByIdAnno, final String fullClassMethodName) {
        if (queryInfo.fetchSize > 0) {
            return q -> q.setFetchSize(queryInfo.fetchSize);
        } else if (!queryInfo.isSelect) {
            return null;
        } else if (mergedByIdAnno != null) {
            return AbstractQuery::configureForLargeResult;
        }

        final QueryOperation op = queryInfo.queryOperation;
        final boolean exists = isExistsQuery(method, effectiveReturnType, op, fullClassMethodName);
        final boolean list = isListQuery(method, daoTypeBindings, queryReturnType, op, fullClassMethodName);

        // A name prefix implies a single result only for methods dispatched as single-row queries. A stream or Dataset
        // named e.g. findOnlyOneOrMoreByStatus still needs its multi-row settings.
        final boolean unique = (isFindOnlyOne(method, op) || isQueryForUnique(method, op))
                && !(list || BaseStream.class.isAssignableFrom(queryReturnType) || Dataset.class.isAssignableFrom(queryReturnType));

        if (op == QueryOperation.findOnlyOne || op == QueryOperation.queryForUnique || unique) {
            return q -> q.setFetchSizeHint(2);
        } else if (op == QueryOperation.findFirst || op == QueryOperation.queryForSingle || op == QueryOperation.exists || exists
                || isSingleReturnType(queryReturnType)) {
            return q -> q.setFetchSizeHint(1);
        } else if (op == QueryOperation.stream || op == QueryOperation.streamAll || Stream.class.isAssignableFrom(queryReturnType)) {
            return AbstractQuery::configureForStream;
        } else if (op == QueryOperation.list || op == QueryOperation.listAll || op == QueryOperation.query || op == QueryOperation.queryAll || list
                || op == QueryOperation.DEFAULT && Dataset.class.isAssignableFrom(queryReturnType)) {
            return AbstractQuery::configureForLargeResult;
        }

        return null;
    }

    /**
     * The statement setup shared by every call of one {@code @Query} method. Keep only method metadata here.
     * A routed data source, expanded SQL and generated-key reader belong to one invocation.
     */
    private record MethodQuery(QueryInfo queryInfo, FragmentBinding[] fragments, boolean returnGeneratedKeys, String[] generatedKeyColumnNames,
            OutParameter[] outParameters, Jdbc.BiParametersSetter<AbstractQuery<?, ?>, Object[]> parametersSetter,
            Throwables.Consumer<AbstractQuery<?, ?>, SQLException> configureFetch) {

        /**
         * Expands the SQL, prepares the statement and binds the arguments, closing a partially prepared query on any failure.
         *
         * @param proxy the DAO proxy supplying the entity table name for inserts
         * @param dataSource the source already selected for this invocation, including its transaction and ID rollback action
         * @param args the invocation arguments
         * @param generatedKeys the key reader to configure for the resolved insert table, or {@code null}
         * @param expandedSql the SQL already expanded for single-value batch binding, or {@code null} to expand it here
         * @return the prepared and configured query; the caller is responsible for closing it
         * @throws ParsingException if a fragment argument value, or an element of a {@code @SqlFragmentList} argument, whose
         *         type renders as JSON (e.g. a bean or map) cannot be converted to SQL text; elements are otherwise joined
         *         verbatim, not serialized as JSON
         * @throws UncheckedIOException if rendering such a fragment value as JSON fails while reading a value
         * @throws IllegalArgumentException if the SQL left after fragment substitution cannot be parsed, if a bound name
         *         has no matching named parameter in the expanded SQL, if the expanded SQL of a {@code collectionAsSingleParameter}
         *         argument without {@code @Bind} does not have exactly one non-system named parameter (checked before the
         *         statement is prepared), or if an argument value has a type that cannot be bound to a named parameter
         * @throws UncheckedSQLException if acquiring a required database connection fails
         * @throws SQLException if preparing or configuring the query, or binding its parameters, fails
         */
        AbstractQuery<?, ?> prepareQuery(final DaoBase<?, ?> proxy, final javax.sql.DataSource dataSource, final Object[] args,
                final CustomInsertKeys generatedKeys, final ExpandedSql expandedSql) throws SQLException {
            final String query;
            final ParsedSql parsedSql;
            if (fragments.length == 0 && expandedSql == null) {
                query = queryInfo.sql;
                parsedSql = queryInfo.parsedSql;
            } else {
                final ExpandedSql expanded = expandedSql != null ? expandedSql : expandSql(queryInfo, args, fragments);
                query = expanded.query();
                parsedSql = expanded.parsedSql();
            }

            if (parametersSetter instanceof final FragmentParametersSetter fragmentSetter) {
                fragmentSetter.validate(parsedSql.namedParameters());
            }

            AbstractQuery<?, ?> preparedQuery = null;

            try {
                if (queryInfo.isProcedure) {
                    preparedQuery = JdbcUtil.prepareCallableQuery(dataSource, query);
                } else if (returnGeneratedKeys) {
                    // Parameter types do not identify the destination: scalar arguments can insert the DAO's own table too.
                    // Request its IDs by name so another generated column (e.g. a timestamp) cannot be mistaken for the ID.
                    // Other tables may have entirely different key names. Resolve fragments before making this choice.
                    final String insertTable = fragments.length == 0 ? queryInfo.insertTable : insertTargetTable(query);
                    final String daoTable = proxy.targetTableName();
                    final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator = (conn, sql) -> {
                        final boolean entityTable = !queryInfo.isInsert || sameTable(conn, insertTable, daoTable);
                        if (generatedKeys != null) {
                            generatedKeys.entityTable = entityTable;
                            generatedKeys.insertSql = parsedSql;
                        }
                        final String[] keyColumnNames = entityTable ? generatedKeyColumnNames
                                : generatedKeys != null && !generatedKeys.discardOtherTableKeys ? customInsertKeyColumnNames(conn, insertTable) : null;
                        return keyColumnNames == null ? JdbcUtil.prepareStatement(conn, sql, true) : JdbcUtil.prepareStatement(conn, sql, keyColumnNames);
                    };
                    preparedQuery = queryInfo.isNamedQuery ? JdbcUtil.prepareNamedQuery(dataSource, parsedSql, stmtCreator)
                            : JdbcUtil.prepareQuery(dataSource, query, stmtCreator);
                } else {
                    preparedQuery = queryInfo.isNamedQuery ? JdbcUtil.prepareNamedQuery(dataSource, parsedSql) : JdbcUtil.prepareQuery(dataSource, query);
                }

                if (outParameters.length > 0) {
                    final CallableQuery callableQuery = (CallableQuery) preparedQuery;

                    for (final OutParameter outParameter : outParameters) {
                        final String outName = outParameter.name();
                        final int sqlType = outParameter.sqlType();
                        final int scale = outParameter.scale();
                        final String typeName = outParameter.typeName();

                        if (Strings.isEmpty(outName)) {
                            final int position = outParameter.position();

                            if (scale >= 0) {
                                callableQuery.registerOutParameter(position, sqlType, scale);
                            } else if (!typeName.isEmpty()) {
                                callableQuery.registerOutParameter(position, sqlType, typeName);
                            } else {
                                callableQuery.registerOutParameter(position, sqlType);
                            }
                        } else if (scale >= 0) {
                            callableQuery.registerOutParameter(outName, sqlType, scale);
                        } else if (!typeName.isEmpty()) {
                            callableQuery.registerOutParameter(outName, sqlType, typeName);
                        } else {
                            callableQuery.registerOutParameter(outName, sqlType);
                        }
                    }
                }

                if (queryInfo.isSelect) {
                    preparedQuery.configureDefaultFetchDirection();
                }

                if (configureFetch != null) {
                    configureFetch.accept(preparedQuery);
                }

                if (queryInfo.queryTimeout >= 0) {
                    preparedQuery.setQueryTimeout(queryInfo.queryTimeout);
                }
                // Resolve any fragment-supplied aliases once per call, never once per row.
                final TimeParameters times = queryInfo.timeParametersFor(parsedSql);
                if (queryInfo.isBatch) {
                    if (times != null) {
                        preparedQuery.configAddBatchAction(times);
                    }
                } else {
                    if (parametersSetter != null) {
                        preparedQuery.bindingObserver = BoundInputs.isFor(args) ? BoundInputs::observe : null;
                        try {
                            preparedQuery.settParameters(args, parametersSetter);
                        } finally {
                            // The query can outlive the invocation, for example in a stream.
                            preparedQuery.bindingObserver = null;
                        }
                    }
                    if (times != null) {
                        times.bind(preparedQuery);
                    }
                }

                return preparedQuery;
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                // WHY Throwable: an undeclared checked exception (of a parameter setter or a fragment mapper) left the query open.
                if (preparedQuery != null) {
                    try {
                        preparedQuery.close();
                    } catch (final Throwable closeFailure) { //NOSONAR
                        if (keepPrimaryFailure(e, closeFailure) instanceof final VirtualMachineError vmError && vmError != e) {
                            throw vmError;
                        }
                    }
                }

                throw e;
            }
        }
    }

    /**
     * Applies a row-count limit to a condition, returning the condition to use. A non-positive {@code count} leaves
     * the condition unchanged, and an existing limit (standalone, inside a {@code Criteria}, spelled out as a
     * top-level {@code LIMIT}/{@code OFFSET}/{@code FETCH} clause in a {@code SqlExpression} literal—including one
     * wrapped in {@code Where} or {@code Criteria.where}—or detected in a pre-scanned {@code RowClauses} such as from
     * pagination checks on a non-literal {@code Criteria}) is always preserved. Clauses inside subqueries, quoted
     * literals, PostgreSQL {@code ::} type casts, or comments do not count. This overload scans a literal with the
     * standard syntax (block and {@code --} comments): dialect-specific comments (MySQL {@code #}, H2 {@code //}) are
     * recognized only in a {@code RowClauses} pre-scanned with the DAO's dialect, as every DAO call with a literal passes.
     * Otherwise a limit of {@code count} is added; when {@code skipLimitWithoutOrderBy} is {@code true} the limit is
     * dropped instead if the resulting condition has no {@code ORDER BY} (for dialects that cannot render a limit
     * without one).
     *
     * @param cond the condition to limit, or {@code null}
     * @param count the maximum row count; non-positive means no framework-added limit
     * @param skipLimitWithoutOrderBy {@code true} to skip adding a limit when there is no {@code ORDER BY}
     * @return the condition with the limit applied as described; {@code null} only when {@code cond} is {@code null}
     *         and no limit is added
     * @throws IllegalArgumentException if {@code count} is positive and {@code cond} is rejected by
     *         {@link Criteria.Builder#add(Condition)}
     */
    private static Condition handleLimit(final Condition cond, final int count, final boolean skipLimitWithoutOrderBy) throws IllegalArgumentException {
        return handleLimit(cond, count, skipLimitWithoutOrderBy, null);
    }

    private enum DialectSource {
        SPECULATIVE, CONFIGURED, METADATA
    }

    private record RowSyntax(SqlCommentStyle comments, boolean bracketIdentifiers, boolean standaloneArrays, DollarQuoteMode dollars, DialectSource source) {
        static final RowSyntax STANDARD = new RowSyntax(SqlCommentStyle.NESTED_BLOCKS, false, false, DollarQuoteMode.FULL, DialectSource.SPECULATIVE);
        static final RowSyntax MYSQL = new RowSyntax(SqlCommentStyle.MYSQL, false, false, DollarQuoteMode.NONE, DialectSource.SPECULATIVE);
        static final RowSyntax H2 = new RowSyntax(SqlCommentStyle.H2, false, false, DollarQuoteMode.UNTAGGED_ONLY, DialectSource.SPECULATIVE);

        static RowSyntax of(final SqlDialect.ProductInfo product, final DialectSource source) {
            final boolean brackets = product.isSQLite() || product.isSQLServer() || SqlIdentifierUtil.usesBracketQuotes(product.name());
            final SqlCommentStyle comments = SqlCommentStyle.of(product);
            return new RowSyntax(comments, brackets, JdbcCodeGenerationUtil.usesStandaloneArrays(product, comments), DollarQuoteMode.of(product), source);
        }

        boolean standardStringsWithAlternativeQuotes() {
            return source != DialectSource.SPECULATIVE && (dollars == DollarQuoteMode.FULL || comments == SqlCommentStyle.ORACLE);
        }
    }

    // Reads and writes must agree on which parts of a literal are SQL. A routed DAO can
    // consult metadata when this is ambiguous, then prepare on that same data source.
    private record QueryLimits(boolean autoLimit, boolean requiresOrderBy, RowSyntax syntax, AtomicReference<RowSyntax> detectedSyntax,
            LiteralContext columnContext) {
        RowClauses scan(final DaoBase<?, ?> proxy, final String sql, final Holder<javax.sql.DataSource> route, final LiteralContext context) {
            return scan(known(), proxy, sql, route, context);
        }

        // Once a lookup has detected the dialect, scan with it directly. A speculative scan would
        // stop at each ambiguous token, and only then rescan the whole literal with the same syntax.
        private RowSyntax known() {
            return syntax != null ? syntax : detectedSyntax.get();
        }

        private RowClauses scan(final RowSyntax known, final DaoBase<?, ?> proxy, final String sql, final Holder<javax.sql.DataSource> route,
                final LiteralContext context) {
            return scanRowClauses(sql, known == null ? RowSyntax.STANDARD : known, known == null ? proxy : null, route, detectedSyntax, context);
        }

        Holder<javax.sql.DataSource> metadataRoute(final boolean routed) {
            return routed && syntax == null && detectedSyntax.get() == null ? Holder.of(null) : null;
        }

        Collection<String> joinProjection(final DaoBase<?, ?> proxy, final javax.sql.DataSource source, final Collection<String> names) {
            // Join plans render their own SELECT. Apply the same comment and literal rules as a
            // regular read, using the source already chosen for this load even on a routed DAO.
            return N.isEmpty(names) ? names : new StatementExpressions(this, proxy, Holder.of(source)).projection(names);
        }

        Condition single(final DaoBase<?, ?> proxy, final Condition cond, final int count) {
            if (!autoLimit) {
                return cond;
            }
            final SqlExpression literal = literalPredicate(cond);
            return literal == null ? handleLimit(cond, count, requiresOrderBy)
                    : handleLimit(cond, count, requiresOrderBy, scan(proxy, literal.literal(), null, LiteralContext.PREDICATE));
        }

        SqlExpression forCount(final DaoBase<?, ?> proxy, final SqlExpression expr) {
            // Decide before scanning. Another call can publish the dialect after a speculative scan.
            final RowSyntax known = known();
            final RowClauses clauses = scan(known, proxy, expr.literal(), null, LiteralContext.PREDICATE);
            return known == null ? stripTrailingRowClauses(expr, clauses, proxy, detectedSyntax) : clauses.strip(expr);
        }
    }

    /** Per-call syntax and the optional source selected while interpreting a literal. */
    private static final class StatementExpressions extends DaoConditions {
        private final QueryLimits limits;
        private final DaoBase<?, ?> proxy;
        private final Holder<javax.sql.DataSource> route;
        private final LiteralContext predicateContext;
        private boolean deferred;

        StatementExpressions(final QueryLimits limits, final DaoBase<?, ?> proxy, final Holder<javax.sql.DataSource> route) {
            this(limits, proxy, route, null);
        }

        StatementExpressions(final QueryLimits limits, final DaoBase<?, ?> proxy, final Holder<javax.sql.DataSource> route, final Condition namedPredicate) {
            super(namedPredicate != null);
            this.limits = limits;
            this.proxy = proxy;
            this.route = route;
            // A named fragment can be followed by bindings contributed by its enclosing condition.
            predicateContext = namedPredicate == null || namedPredicate instanceof SqlExpression ? LiteralContext.PREDICATE : LiteralContext.NAMED_FRAGMENT;
        }

        @Override
        String normalize(final String sql, final boolean column) {
            return normalize(sql, column ? limits.columnContext() : predicateContext);
        }

        @Override
        String table(final String name) {
            return normalize(name, LiteralContext.TABLE);
        }

        private String normalize(final String sql, final LiteralContext context) {
            final boolean column = context.isIdentifierOrProjection();
            if (deferred || column && SqlIdentifierUtil.isSimpleSqlIdentifier(sql) || !mayNeedLiteralScan(sql, limits.syntax(), column)) {
                return sql;
            }
            if (proxy == null) {
                // Streams first check whether rendering can proceed without opening a connection.
                deferred = true;
                return sql;
            }

            final RowClauses clauses = limits.scan(proxy, sql, route, context);
            return clauses.normalized() == null ? sql : clauses.normalized();
        }

        Collection<String> assignments(final Collection<String> targets) {
            return columns(targets, true);
        }

        Collection<String> projection(final Collection<String> names) {
            return N.isEmpty(names) ? names : columns(names, false);
        }

        private Collection<String> columns(final Collection<String> targets, final boolean assignments) {
            // Replacing an expression by index requires the same encounter order as the
            // original scan. A second traversal of an unordered collection can drop a column.
            List<String> adjusted = targets instanceof SequencedCollection<?> || targets.size() < 2 ? null : new ArrayList<>(targets);
            int index = 0;
            for (final String target : adjusted == null ? targets : adjusted) {
                if (!assignments) {
                    N.checkArgNotBlank(target, "selectPropNames element");
                }
                if (!assignments || target.indexOf('=') >= 0) {
                    final String expression = normalize(target, true);
                    if (expression != target) {
                        if (adjusted == null) {
                            adjusted = new ArrayList<>(targets);
                        }
                        adjusted.set(index, expression);
                    }
                }
                index++;
            }
            return adjusted == null ? targets : adjusted;
        }
    }

    // Reuse the scan from the pagination check or the dialect-specific single-row query.
    private static Condition handleLimit(Condition cond, final int count, final boolean skipLimitWithoutOrderBy, final RowClauses scanned) {
        // A non-positive count means "no framework-added limit": return the condition unchanged. Any existing Limit
        // (standalone or inside a Criteria) is preserved as-is and rendered per dialect later by the SQL builder.
        // skipLimitWithoutOrderBy marks a best-effort limit on a dialect (SQL Server) that renders LIMIT as
        // OFFSET/FETCH, whose grammar requires ORDER BY: adding it to an ORDER-BY-less condition would make the
        // query unbuildable. Mandatory limits (paging) have already been checked for an outer ORDER BY.

        if (count <= 0) {
            return cond;
        } else if (cond == null) {
            return skipLimitWithoutOrderBy ? null : Filters.limit(count);
        } else if (cond instanceof Limit) {
            return cond;
        }

        // A literal in Where or Criteria.where is still part of the outer query. Appending another LIMIT there
        // produces invalid SQL. Only a standalone literal can itself be parsed as a Limit.
        final SqlExpression literal = literalPredicate(cond);
        if (literal != null) {
            final RowClauses clauses = scanned != null ? scanned : scanRowClauses(literal.literal(), RowSyntax.STANDARD, null);
            final Criteria criteria = cond instanceof final Criteria c ? c : null;
            if (clauses.ordered() && (clauses.orderStart() == 0 || (skipLimitWithoutOrderBy && !clauses.limited()))
                    && (criteria == null || criteria.orderBy() == null)) {
                // SQL Server's builder checks the ORDER BY slot before rendering OFFSET/FETCH.
                // A literal can carry this clause in its predicate, or consist of nothing else.
                final String sql = clauses.normalized() == null ? literal.literal() : clauses.normalized();
                final Criteria.Builder builder = Criteria.builder();
                if (criteria != null) {
                    // The promoted expression may leave no predicate to replace a copied WHERE.
                    builder.selectModifier(criteria.selectModifier());
                    for (final Condition clause : criteria.conditions()) {
                        if (!(clause instanceof Where)) {
                            builder.add(clause);
                        }
                    }
                }
                if (clauses.orderStart() > 0) {
                    builder.where(Filters.expr(sql.substring(0, clauses.orderStart()).stripTrailing()));
                }
                builder.orderBy(Filters.expr(sql.substring(clauses.orderByEnd()).stripLeading()));
                if (!clauses.limited() && (criteria == null || criteria.limit() == null)) {
                    builder.limit(count);
                }
                return builder.build();
            }
            if (clauses.normalized() != null) {
                cond = withPredicate(cond, Filters.expr(clauses.normalized()));
            }
            if (clauses.limited()) {
                if (cond instanceof final SqlExpression expr) {
                    try {
                        return Filters.limit(expr.literal());
                    } catch (final IllegalArgumentException ignored) {
                        // The expression also contains a predicate or ORDER BY, e.g. "id > 0 FETCH FIRST 10 ROWS ONLY".
                    }
                }
                return cond;
            }
        }

        // WHY: checkCondForPaginate scans cond.toString() even when literal == null (e.g., HAVING ... ORDER BY ... LIMIT
        // inside a Criteria without a literal WHERE predicate). Preserve a pre-scanned limit to avoid appending a second LIMIT.
        if (scanned != null && scanned.limited()) {
            return cond;
        }

        if (cond instanceof final Criteria criteria) {
            return criteria.limit() != null || (skipLimitWithoutOrderBy && criteria.orderBy() == null) ? cond : criteria.toBuilder().limit(count).build();
        }

        // Criteria.Builder.add routes a bare OrderBy into the slot required by SQL Server's OFFSET/FETCH.
        final Criteria criteria = Criteria.builder().limit(count).add(cond).build();
        return skipLimitWithoutOrderBy && criteria.orderBy() == null ? cond : criteria;
    }

    /** The SQL builder emits a one-child AND or OR without parentheses, so its literal can include outer row clauses. */
    private static SqlExpression literalPredicate(final Condition cond) {
        final Condition clause = cond instanceof final Criteria criteria ? criteria.where() : cond;
        Condition predicate = clause instanceof final Where where ? where.condition() : clause;
        while (predicate instanceof final Junction junction) {
            final List<Condition> children = junction.conditions();
            if (children.size() != 1) {
                return null;
            }
            predicate = children.get(0);
        }
        return predicate instanceof final SqlExpression expr ? expr : null;
    }

    private static Condition withPredicate(final Condition cond, final Condition predicate) {
        return cond instanceof final Criteria criteria ? criteria.toBuilder().where(predicate).build()
                : cond instanceof Where ? Filters.where(predicate) : predicate;
    }

    // Fast rejection for ordinary predicates. The scanner checks actual tokens, including quotes.
    private static boolean mayNeedLiteralScan(final String sql, final RowSyntax syntax, final boolean column) {
        // Table sources bypass the builder's column validation. Apply its no-comment rule here
        // as well, even when the dialect has already been configured.
        if (column && (sql.contains("--") || sql.contains("//"))) {
            return true;
        }
        if ((syntax == null || syntax.comments() == SqlCommentStyle.ORACLE) && (sql.contains("q'") || sql.contains("Q'"))) {
            return true;
        }
        if (sql.contains("/*") || (syntax == null || syntax.comments() == SqlCommentStyle.H2 || syntax.comments() == SqlCommentStyle.HSQLDB
                || syntax.comments() == SqlCommentStyle.SQLITE || syntax.standardStringsWithAlternativeQuotes()) && sql.contains("\\'")) {
            return true;
        }
        if ((syntax == null || syntax.comments() == SqlCommentStyle.H2) && DaoSqlLiterals.maySplitH2Strings(sql)) {
            return true;
        }
        if (syntax == null || syntax.dollars() != DollarQuoteMode.NONE) {
            final int dollar = sql.indexOf('$');
            if (dollar >= 0 && sql.indexOf('$', dollar + 1) >= 0) {
                return true;
            }
        }
        if (syntax == null) {
            return sql.contains("--") || sql.contains("//") || sql.indexOf('#') >= 0;
        }
        if (syntax.comments() == SqlCommentStyle.MYSQL && sql.indexOf('#') >= 0) {
            return true;
        }
        if (syntax.comments() == SqlCommentStyle.SNOWFLAKE && sql.contains("//")) {
            return true; // a line comment the builder does not recognize, see scanRowClauses
        }
        return (syntax.comments() == SqlCommentStyle.HSQLDB || syntax.comments().lineFeedOnly()) && sql.contains("--") && sql.indexOf('\r') >= 0;
    }

    /** Keep the database used to interpret a literal and the one used to execute it on the same route. */
    @SuppressWarnings("rawtypes")
    private static Throwables.BiFunction<DaoBase, Object[], ?, Throwable> withLiteralSyntax(final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body,
            final String methodName, final Class<?>[] paramTypes, final QueryLimits limits, final boolean routed) {
        // Lazy reads capture their own route. Counts and automatic limits handle a single outer
        // literal themselves. A literal inside a compound predicate still needs comment handling.
        final boolean count = methodName.equals("count");
        final boolean scanned = count || limits.autoLimit()
                && (methodName.equals("exists") || methodName.equals("findFirst") || methodName.equals("findOnlyOne") || methodName.startsWith("queryFor"));
        final boolean pin = routed && limits.syntax() == null;
        if (methodName.equals("paginate") || methodName.equals("stream")) {
            return body;
        }
        // The two preparation overloads also accept a declared subtype (e.g. SqlExpression).
        // Their invokers already checked the signature. ID types in CRUD methods are unrelated.
        final boolean prepare = methodName.equals("prepareQuery") || methodName.equals("prepareNamedQuery");
        final int index = prepare ? 1 : Arrays.asList(paramTypes).indexOf(Condition.class);
        // Scalar and collection projections reach the same builder, including named reads by ID.
        // A comment in either can hide the FROM or WHERE appended after it.
        final boolean singleColumn = methodName.startsWith("queryFor") && paramTypes.length >= 2 && paramTypes[0] == String.class;
        final int projection;
        if (singleColumn || index == 1 && Collection.class.isAssignableFrom(paramTypes[0])) {
            projection = 0;
        } else if (methodName.equals("getOrNull") && paramTypes.length == 2 && Collection.class.isAssignableFrom(paramTypes[1])) {
            projection = 1;
        } else {
            projection = -1;
        }
        if (index < 0 && projection < 0) {
            return body;
        }

        final boolean update = methodName.equals("update");
        final boolean named = methodName.equals("prepareNamedQuery");
        final int required = index >= 0 ? index : singleColumn ? 1 : 0; // condition or ID
        return (proxy, args) -> {
            // Leave invalid calls to the method's own validation before consulting a database.
            // A projection can be absent. Callbacks and target types after the condition are required.
            for (int i = required; i < args.length; i++) {
                if (i != projection && args[i] == null) {
                    return body.apply(proxy, args);
                }
            }
            if ((update && (args[0] == null || (index == 1 ? N.isEmpty((Map<?, ?>) args[0]) : N.isEmpty((Collection<?>) args[1]))))
                    || (singleColumn && Strings.isBlank((String) args[0]))) {
                return body.apply(proxy, args);
            }

            final Condition original = index < 0 ? null : (Condition) args[index];
            if (projection < 0 && scanned && !pin && original != null && original.getClass() == SqlExpression.class) {
                return body.apply(proxy, args);
            }

            final Holder<javax.sql.DataSource> route = limits.metadataRoute(routed);
            // A grouped count retains all of its clauses, so it needs the complete predicate here.
            final boolean keepOuterLiteral = scanned && !(count && original instanceof final Criteria criteria && criteria.groupBy() != null);
            final StatementExpressions expressions = new StatementExpressions(limits, proxy, route, named ? original : null);
            final Object names = projection < 0 ? null : args[projection];
            final Object adjustedNames;
            if (names == null || singleColumn) {
                adjustedNames = names == null ? null : expressions.normalize((String) names, true);
            } else {
                // Preparation bypasses the execution wrapper. First-use dialect discovery can
                // invoke a routing override between scanning the columns and building the SELECT.
                final Collection<String> columns = propertyNamesArgument(names);
                adjustedNames = expressions.projection(prepare && route != null ? DaoUtil.snapshotArguments(columns) : columns);
            }
            final Condition adjusted = expressions.adapt(original, keepOuterLiteral);
            if (keepOuterLiteral && route != null && route.value() == null) {
                final SqlExpression outer = literalPredicate(adjusted);
                if (outer != null && mayNeedDialect(outer.literal())) {
                    route.setValue(proxy.dataSource());
                }
            }

            final Object[] effective;
            if (adjusted == original && adjustedNames == names) {
                effective = args;
            } else {
                // Keep the caller's condition and the arguments seen by handlers and caches intact.
                effective = args.clone();
                if (index >= 0) {
                    effective[index] = adjusted;
                }
                if (projection >= 0) {
                    effective[projection] = adjustedNames;
                }
            }
            return route == null || route.value() == null ? body.apply(proxy, effective)
                    : withPinnedDataSourceIfPresent(proxy, route.value(), () -> body.apply(proxy, effective));
        };
    }

    private static boolean mayNeedDialect(final String sql) {
        // A single-row read or count can also resolve ambiguous quote boundaries while
        // scanning its outer clauses. Pin the source before that scan when routing is enabled.
        return mayNeedLiteralScan(sql, null, false) || sql.indexOf('\\') >= 0 || sql.indexOf('$') >= 0 || sql.indexOf('[') >= 0
                || (sql.indexOf('(') >= 0 && (sql.indexOf('@') >= 0 || sql.indexOf(':') >= 0));
    }

    private record RowClauses(int orderStart, int orderByEnd, boolean limited, int stripEnd, String normalized) {
        static final RowClauses NONE = new RowClauses(-1, -1, false, -1, null);

        static RowClauses malformed(final StringBuilder normalized) {
            // Falling back to the original text would restore a discarded line comment. The
            // builder can flatten its newline, hiding a predicate or even the entire WHERE.
            if (normalized != null) {
                throw new IllegalArgumentException("Unbalanced SQL expression after dialect-specific normalization");
            }
            return NONE;
        }

        boolean ordered() {
            return orderStart >= 0;
        }

        SqlExpression strip(final SqlExpression expr) {
            if (stripEnd < 0 && normalized == null) {
                return expr;
            }
            final String text = normalized == null ? expr.literal() : normalized;
            final String remaining = stripEnd < 0 ? text : text.substring(0, stripEnd).stripTrailing();
            return Strings.isBlank(remaining) ? null : Filters.expr(remaining);
        }
    }

    /**
     * Removes the outer {@code ORDER BY}, {@code LIMIT}, {@code OFFSET} or {@code FETCH FIRST|NEXT} clause (and everything
     * after it) that ends a literal condition, for {@code count(Condition)}: applied to the single aggregate row, an
     * {@code OFFSET} skips it and an {@code ORDER BY} is rejected by strict databases.
     *
     * <p>No clauses are removed when the literal has no such clause, has an outer {@code GROUP BY} or set operation (the
     * clauses are then meaningful), or when its structure is uncertain: unbalanced parentheses, an unterminated quote or
     * comment, or a quote or comment whose boundary depends on dialect-specific syntax (backslash escapes, MySQL
     * {@code #} comments or whitespace-sensitive {@code --} comments, or H2 {@code //} line comments).</p>
     *
     * @param expr the literal condition
     * @return {@code expr} itself if unchanged, {@code null} if nothing is left, otherwise the remaining condition
     */
    private static SqlExpression stripTrailingRowClauses(final SqlExpression expr) {
        return stripTrailingRowClauses(expr, scanRowClauses(expr.literal(), RowSyntax.STANDARD, null), null, null);
    }

    private static SqlExpression stripTrailingRowClauses(final SqlExpression expr, final RowClauses clauses, final DaoBase<?, ?> proxy,
            final AtomicReference<RowSyntax> detectedSyntax) {
        if (clauses.stripEnd() < 0 || clauses.normalized() != null) {
            return clauses.strip(expr);
        }

        // Without a configured dialect, only trust a cut point outside the quotes and comments
        // of every plausible reading. A real DAO can settle disagreements using JDBC metadata.
        final String sql = expr.literal();
        final boolean mysql = sql.indexOf('#') >= 0 || sql.indexOf('\\') >= 0 || sql.contains("--");
        if ((mysql && clauses.stripEnd() != scanRowClauses(sql, RowSyntax.MYSQL, null).stripEnd())
                || (sql.contains("//") && clauses.stripEnd() != scanRowClauses(sql, RowSyntax.H2, null).stripEnd())) {
            return proxy == null ? expr : scanRowClauses(sql, resolveRowSyntax(proxy, null, detectedSyntax), null).strip(expr);
        }
        return clauses.strip(expr);
    }

    /**
     * Finds outer ORDER BY and row limits for pagination and the safe cut point for {@link #stripTrailingRowClauses}.
     * Scanning the actual literal avoids treating keywords inside dollar quotes, nested comments or subqueries
     * as clauses. A tokenizer fallback to a substring search used to leave such pages unbounded.
     *
     * @param sql the literal condition
     * @param syntax the database's comment and identifier delimiters
     * @param unresolvedDao the DAO to consult for ambiguous comments when no dialect was configured
     * @return the outer clauses and the end of the code to keep for a count, or {@code -1} if no cut is safe
     */
    private static RowClauses scanRowClauses(final String sql, final RowSyntax syntax, final DaoBase<?, ?> unresolvedDao) {
        return scanRowClauses(sql, syntax, unresolvedDao, null, null, LiteralContext.PREDICATE);
    }

    private static RowClauses scanWithDetectedSyntax(final String sql, final DaoBase<?, ?> dao, final Holder<javax.sql.DataSource> route,
            final AtomicReference<RowSyntax> detectedSyntax, final LiteralContext context) {
        // Rescan from the start. The dialect can change quote boundaries before the ambiguous token.
        return scanRowClauses(sql, resolveRowSyntax(dao, route, detectedSyntax), null, null, null, context);
    }

    private static RowSyntax resolveRowSyntax(final DaoBase<?, ?> dao, final Holder<javax.sql.DataSource> route,
            final AtomicReference<RowSyntax> detectedSyntax) {
        final RowSyntax cached = detectedSyntax == null ? null : detectedSyntax.get();
        if (cached != null) {
            return cached;
        }

        final javax.sql.DataSource source = route != null && route.value() != null ? route.value() : dao.dataSource();
        if (route != null) {
            // A lazy query must use the same database that determined its SQL syntax.
            route.setValue(source);
        }

        // The dialect lookup can be the first connection request. Use the same translation as
        // unchecked prepareQuery, including proxy wrappers and deduplication of cleanup failures.
        final SqlDialect.ProductInfo product = DaoUtil.isUncheckedReadOps(dao.getClass()) ? DaoUtil.uncheckedSql(() -> JdbcUtil.getDBProductInfo(source))
                : JdbcUtil.getDBProductInfo(source);
        final RowSyntax detected = RowSyntax.of(product, DialectSource.METADATA);
        if (detectedSyntax != null) {
            // DaoBase requires all routes to use the same database product and version.
            // Publish only successful lookups. Avoid holding a monitor during pool access.
            detectedSyntax.set(detected);
        }
        return detected;
    }

    private static RowClauses scanRowClauses(final String sql, final RowSyntax syntax, final DaoBase<?, ?> unresolvedDao,
            final Holder<javax.sql.DataSource> route, final AtomicReference<RowSyntax> detectedSyntax, final LiteralContext context) {
        final boolean column = context.isIdentifierOrProjection();
        final boolean adjacentEscapes = (syntax.comments() == SqlCommentStyle.H2 || syntax.comments() == SqlCommentStyle.HSQLDB)
                && syntax.source() != DialectSource.SPECULATIVE && sql.contains("\\'");
        final boolean standardEscapes = syntax.standardStringsWithAlternativeQuotes() && sql.contains("\\'");
        final DaoSqlLiterals.Sqlite sqlite = syntax.comments() == SqlCommentStyle.SQLITE && sql.contains("\\'")
                ? new DaoSqlLiterals.Sqlite(context == LiteralContext.TABLE)
                : null;
        final int lastHsqlCarriageReturn = syntax.comments().lastHsqlCarriageReturn(sql);
        final int lastPossibleCr = unresolvedDao != null ? sql.lastIndexOf('\r') : lastHsqlCarriageReturn;
        int orderStart = -1;
        int orderByEnd = -1;
        boolean limited = false;
        boolean canStrip = true;
        StringBuilder normalized = null;
        int copyFrom = 0;
        int renderedTokenEnd = 0;
        final int len = sql.length();
        int depth = 0;
        int arrayDepth = 0;
        int previousTokenStart = -1;
        int previousTokenEnd = -1;
        boolean previousString = false; // whether the previous token (at any depth) was a string literal
        int lastTokenEnd = 0; // end of the last top-level token (word or symbol), comments and whitespace excluded
        String previousWord = null; // the previous top-level token, if it was a word; null after any other token
        int previousWordPrecedingEnd = -1;
        boolean previousWasDot = false;
        int pendingEnd = -1; // LIMIT/OFFSET/FETCH seen: a clause only if a row count (or FIRST/NEXT) follows
        boolean pendingFunction = false;
        int keepEnd = -1;

        for (int i = 0; i < len;) {
            final char ch = sql.charAt(i);

            if (DaoSqlLiterals.isSqlWhitespace(ch, syntax.comments())) {
                i++;
                continue;
            }
            if (ch == '-' || ch == '#' || ch == '/') {
                final int end = JdbcCodeGenerationUtil.skipSqlComment(sql, i, syntax.comments(), lastHsqlCarriageReturn);
                final boolean block = end > i && sql.startsWith("/*", i);
                // The builder can treat a second opener as nesting even on a database that
                // stops at the first close. Include an opener that overlaps that close (/*/).
                final boolean innerOpener = block && sql.indexOf("/*", i + 2, end) >= 0;
                final boolean executable = block && (sql.startsWith("/*!", i) || sql.startsWith("/*M!", i));
                // HSQLDB can skip an LF before a later CR. In the speculative scan the LF is
                // the terminator itself, in a resolved HSQLDB scan it lies inside the comment.
                final boolean mixed = ch == '-' && end > i && end <= lastPossibleCr && sql.indexOf('\n', i, end + 1) >= 0;
                // Some databases keep a bare CR inside a line comment. The builder could resume there,
                // exposing any text before the next LF as part of the predicate.
                final boolean embeddedCr = ch == '-' && end > i && (syntax.comments().lineFeedOnly() ? sql.indexOf('\r', i, end) >= 0
                        : unresolvedDao != null && end < len && sql.charAt(end) == '\r' && !sql.startsWith("\r\n", end));
                if (unresolvedDao != null && (innerOpener || executable || mixed || embeddedCr || end < 0 || sql.startsWith("//", i)
                        || (ch == '#' && JdbcCodeGenerationUtil.startsSqlComment(sql, i, SqlCommentStyle.MYSQL))
                        || (ch == '-' && end > i && !JdbcCodeGenerationUtil.startsSqlComment(sql, i, SqlCommentStyle.MYSQL)))) {
                    return scanWithDetectedSyntax(sql, unresolvedDao, route, detectedSyntax, context);
                }
                if (column && end > i) {
                    // The SQL builder rejects comments in column expressions. An unspecified
                    // dialect can miss an H2 // or MySQL # and append WHERE inside the comment.
                    throw new IllegalArgumentException("SQL comment token is not allowed in column expression: " + sql);
                }
                if (end < 0) {
                    if (syntax.source() == DialectSource.SPECULATIVE) {
                        return RowClauses.NONE;
                    }
                    // A builder that drops an unfinished comment could execute a truncated UPDATE or DELETE.
                    throw new IllegalArgumentException("Unclosed block comment in SQL condition");
                }
                if (executable && syntax.comments() == SqlCommentStyle.MYSQL && syntax.source() != DialectSource.SPECULATIVE) {
                    // Only the server knows which versioned predicates to execute. Passing one
                    // through a builder that drops comments could broaden an UPDATE or DELETE.
                    throw new IllegalArgumentException("Executable MySQL or MariaDB comments require a complete SQL statement");
                }
                if (innerOpener && sql.startsWith("/*+", i) && syntax.source() != DialectSource.SPECULATIVE
                        && (syntax.comments() == SqlCommentStyle.ORACLE || syntax.comments() == SqlCommentStyle.MYSQL)) {
                    // Leaving the hint in place can hide live SQL from the builder. Removing
                    // it can change the plan, so require an unambiguous hint instead.
                    throw new IllegalArgumentException("Unexpected block comment opener inside an optimizer hint");
                }

                // The builder can flatten a newline after H2's // or MySQL's # operators, or drop
                // subtraction of a negative operand. Keep the resolved dialect's line boundaries
                // even for --text, whose meaning differs in the speculative MySQL count scan.
                final boolean detected = syntax.source() == DialectSource.METADATA;
                final boolean separateMinus = detected && end == i && sql.startsWith("--", i);
                // The builder does not know Snowflake's // comment either. Joining the lines would turn
                // the rest of the predicate into comment text, e.g. id > 0 // note AND id = 2.
                final boolean snowflakeSlashes = ch == '/' && end > i && !block && syntax.comments() == SqlCommentStyle.SNOWFLAKE;
                if (innerOpener || mixed || embeddedCr || separateMinus || snowflakeSlashes || (end > i && (ch == '#' || detected && !block))) {
                    if (normalized == null) {
                        normalized = new StringBuilder(len);
                    }
                    normalized.append(sql, copyFrom, separateMinus ? i + 1 : i).append(' ');
                    copyFrom = separateMinus ? i + 1 : end;
                }
                if (end > i) {
                    i = end;
                    continue;
                }
            }

            final int tokenStart = i;
            String word = null;
            boolean isParameter = false;
            boolean string = false;

            final int literalEnd = ch == '$' ? JdbcCodeGenerationUtil.skipDollarQuotedString(sql, i, syntax.dollars(), syntax.comments())
                    : unresolvedDao != null || syntax.comments() == SqlCommentStyle.ORACLE ? JdbcCodeGenerationUtil.skipOracleQQuotedString(sql, i, len) : i;
            final int parameterEnd = syntax.comments() == SqlCommentStyle.SQLITE || unresolvedDao != null && (ch == '$' || ch == '@' || ch == ':')
                    ? JdbcCodeGenerationUtil.skipSqliteParameter(sql, i)
                    : i;
            // Only the first segment of adjacent strings can carry a prefix. HSQLDB can
            // also start the entire expression with a character-set name.
            final DaoSqlLiterals.StringChain chain = adjacentEscapes && (ch == '\'' && (previousTokenStart < 0 || sql.charAt(previousTokenStart) != '\'')
                    || ch == '_' && syntax.comments() == SqlCommentStyle.HSQLDB)
                            ? DaoSqlLiterals.stringChain(sql, i, column, syntax.comments(), lastHsqlCarriageReturn)
                            : null;
            // A dollar tag may instead be a SQLite bind name. Its parenthesized suffix, like
            // Oracle's q literal, can contain punctuation that would change the outer scan.
            if (unresolvedDao != null && (literalEnd != i || ch == '[' || (parameterEnd > i && sql.charAt(parameterEnd - 1) == ')')
                    || (ch == '$' && i > 0 && Character.isSpaceChar(sql.charAt(i - 1)) && sql.startsWith("$$", i)))) {
                return scanWithDetectedSyntax(sql, unresolvedDao, route, detectedSyntax, context);
            }
            if (chain != null) {
                if (normalized == null) {
                    normalized = new StringBuilder(len);
                }
                chain.appendTo(normalized.append(sql, copyFrom, chain.prefixStart()), sql, context);
                i = chain.end() + 1;
                copyFrom = i;
                string = true;
            } else if (parameterEnd > i && syntax.comments() == SqlCommentStyle.SQLITE) {
                i = parameterEnd;
                isParameter = true;
            } else if (literalEnd < 0) {
                return RowClauses.malformed(normalized);
            } else if (literalEnd > i) {
                string = true;
                // Next to another string literal this is a syntax error. As an ordinary string the
                // database could join the two instead, so leave it for the database to reject.
                if (syntax.source() != DialectSource.SPECULATIVE && !previousString
                        && !DaoSqlLiterals.precedesString(sql, literalEnd, syntax.comments(), lastHsqlCarriageReturn)) {
                    // The builder and named-parameter parser only recognize doubled apostrophes.
                    // Keep literal comments, whitespace and placeholders inside a single token.
                    if (normalized == null) {
                        normalized = new StringBuilder(len);
                    }
                    DaoSqlLiterals.appendQuotedLiteral(normalized.append(sql, copyFrom, i), sql, i, literalEnd, syntax.comments());
                    copyFrom = literalEnd;
                }
                i = literalEnd;
            } else if (ch == '[' && (arrayDepth > 0 || syntax.standaloneArrays() || JdbcCodeGenerationUtil.startsArrayExpression(sql, i, previousTokenStart,
                    previousTokenEnd, syntax.comments(), syntax.bracketIdentifiers(), lastHsqlCarriageReturn))) {
                arrayDepth++;
                i++;
            } else if (ch == ']' && arrayDepth > 0) {
                arrayDepth--;
                i++;
            } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                // PostgreSQL E strings may escape an apostrophe even outside MySQL mode.
                int closing = JdbcCodeGenerationUtil.findSqlQuoteEnd(sql, i, syntax.comments());
                if (unresolvedDao != null && (ch == '\'' || ch == '"') && sql.indexOf('\\', i + 1, closing < 0 ? len : closing) >= 0) {
                    return scanWithDetectedSyntax(sql, unresolvedDao, route, detectedSyntax, context);
                }
                if (closing < 0) {
                    return RowClauses.malformed(normalized);
                }
                // Even without a backslash, the builder can collapse two distinct string
                // tokens. Resolve the dialect only when the gap actually separates literals.
                if (ch == '\'' && (unresolvedDao != null || syntax.comments() == SqlCommentStyle.H2 && syntax.source() != DialectSource.SPECULATIVE)
                        && DaoSqlLiterals.afterString(sql, closing, column, SqlCommentStyle.H2, -1) < 0) {
                    if (unresolvedDao != null) {
                        return scanWithDetectedSyntax(sql, unresolvedDao, route, detectedSyntax, context);
                    }
                    throw new IllegalArgumentException("Invalid separator between H2 string literals");
                }
                if (ch == '\'' && sqlite != null
                        && sqlite.needsRewrite(sql, i, closing, context == LiteralContext.PREDICATE && depth == 0 ? previousWord : null)) {
                    if (normalized == null) {
                        normalized = new StringBuilder(len);
                    }
                    sqlite.appendTo(normalized.append(sql, copyFrom, i), sql, i, closing, previousTokenStart, previousTokenEnd);
                    copyFrom = closing + 1;
                } else if (ch == '\'' && standardEscapes && syntax.comments().escapes == JdbcCodeGenerationUtil.StringEscapes.E_PREFIX) {
                    // PostgreSQL continues a string on the next line, in the escape mode of its first
                    // segment. Rewriting a single segment could change the value of the next one or
                    // break the continuation, and an E string ends where its escapes say.
                    if (JdbcCodeGenerationUtil.hasEscapePrefix(sql, i)) {
                        closing = DaoSqlLiterals.escapeStringEnd(sql, closing, column, syntax.comments());
                        if (closing < 0) {
                            return RowClauses.malformed(normalized);
                        }
                    } else if (previousTokenStart < 0 || sql.charAt(previousTokenStart) != '\'') {
                        final DaoSqlLiterals.StringChain continued = DaoSqlLiterals.continuedString(sql, i, closing, column, syntax.comments());
                        if (continued != null) {
                            if (normalized == null) {
                                normalized = new StringBuilder(len);
                            }
                            continued.appendTo(normalized.append(sql, copyFrom, continued.prefixStart()), sql, context);
                            closing = continued.end();
                            copyFrom = closing + 1;
                        }
                    }
                } else if (ch == '\'' && standardEscapes) {
                    final int prefix = DaoSqlLiterals.standardStringStart(sql, i, closing);
                    if (prefix >= 0) {
                        if (normalized == null) {
                            normalized = new StringBuilder(len);
                        }
                        DaoSqlLiterals.appendQuotedLiteral(normalized.append(sql, copyFrom, prefix), sql, prefix, closing + 1, syntax.comments());
                        copyFrom = closing + 1;
                    }
                }
                string = ch == '\'';
                i = closing + 1;
            } else if (ch == '#' && i + 1 < len && sql.charAt(i + 1) == '{') {
                final int closing = JdbcCodeGenerationUtil.findHashParameterEnd(sql, i);

                if (closing < 0) {
                    return RowClauses.malformed(normalized);
                }

                i = closing + 1;
                isParameter = true;
            } else if (ch == '(') {
                depth++;
                i++;
            } else if (ch == ')') {
                if (--depth < 0) {
                    return RowClauses.malformed(normalized);
                }

                i++;
            } else if (ch == '$' && i + 1 < len && Character.isDigit(sql.charAt(i + 1))) {
                // PostgreSQL positional parameter ($1, $2, ...), unless followed by non-digit identifier characters.
                i++;

                while (i < len && Character.isDigit(sql.charAt(i))) {
                    i++;
                }

                if (i < len && (Character.isLetter(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                        i++;
                    }

                    word = sql.substring(tokenStart, i);
                } else {
                    isParameter = true;
                }
            } else if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$') {
                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }

                word = sql.substring(tokenStart, i);
            } else if (ch == ':' && i + 1 < len && sql.charAt(i + 1) == ':') {
                // WHY: Consume PostgreSQL type-cast operator "::" as a 2-char symbol; advancing one char at a time
                // would let the second ":" combine with the following type identifier (e.g., "::text") as a ":text" parameter.
                i += 2;
            } else if (ch == ':' && i + 1 < len && (Character.isLetter(sql.charAt(i + 1)) || sql.charAt(i + 1) == '_')) {
                // a named parameter (:name)
                i++;

                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }

                isParameter = true;
            } else {
                isParameter = ch == '?';
                i++;
            }

            if (sqlite != null) {
                sqlite.token(ch, word, depth);
            }
            // Array constructors and subscripts can occur at any depth, even inside a subquery.
            previousTokenStart = tokenStart;
            previousTokenEnd = i;
            previousString = string;
            final boolean topLevel = arrayDepth == 0 && (ch == '(' ? depth == 1 : depth == 0);

            if (pendingEnd >= 0) {
                final boolean fetch = "FETCH".equalsIgnoreCase(previousWord);
                final boolean confirmed;
                if (pendingFunction) {
                    confirmed = ch == '(';
                } else if (fetch) {
                    confirmed = "FIRST".equalsIgnoreCase(word) || "NEXT".equalsIgnoreCase(word);
                } else {
                    confirmed = Character.isDigit(ch) || isParameter || ch == '\'' || ("LIMIT".equalsIgnoreCase(previousWord) && "ALL".equalsIgnoreCase(word))
                            || "CASE".equalsIgnoreCase(word);
                }
                if (topLevel && confirmed) {
                    limited = true;
                    if (keepEnd < 0) {
                        keepEnd = pendingEnd;
                    }
                } else if (topLevel && !pendingFunction && !fetch && (ch == '(' || ch == '@' || ch == '-' || ch == '+' || "NULL".equalsIgnoreCase(word))) {
                    // Respect dialect-specific expressions for paging without cutting an uncertain predicate from a count.
                    limited = true;
                }
                // Wait for '(' after a possibly qualified function name, across whitespace and comments.
                // In "offset IN (...)" and "limit AND (...)" the keyword is a column instead.
                final boolean name = ch == '"' || ch == '`' || ch == '[' || (word != null && !expectsOperand(word));
                pendingFunction = topLevel && !confirmed && (pendingFunction ? ch == '.' || (previousWasDot && name) : !fetch && name);
                if (!pendingFunction) {
                    pendingEnd = -1;
                }
            }

            if (topLevel && word != null && !previousWasDot) {
                if ("BY".equalsIgnoreCase(word) && "GROUP".equalsIgnoreCase(previousWord)) {
                    canStrip = false;
                } else if ("UNION".equalsIgnoreCase(word) || "INTERSECT".equalsIgnoreCase(word) || "EXCEPT".equalsIgnoreCase(word)
                        || "MINUS".equalsIgnoreCase(word)) {
                    canStrip = false;
                    orderStart = -1;
                    orderByEnd = -1;
                    limited = false;
                } else if ("BY".equalsIgnoreCase(word) && "ORDER".equalsIgnoreCase(previousWord)) {
                    orderStart = previousWordPrecedingEnd;
                    orderByEnd = normalized == null ? i : normalized.length() + (i - copyFrom);
                    if (keepEnd < 0) {
                        keepEnd = previousWordPrecedingEnd;
                    }
                } else if (("LIMIT".equalsIgnoreCase(word) || "OFFSET".equalsIgnoreCase(word) || "FETCH".equalsIgnoreCase(word))
                        && rowClausePosition(sql, lastTokenEnd, previousWord)) {
                    pendingEnd = renderedTokenEnd;
                    pendingFunction = false;
                }
            }

            if (topLevel) {
                // A dot after a number can end a literal (1. ORDER BY). A qualifier such as t . order
                // instead prevents the following word from starting a clause, even across comments.
                final boolean qualifier = ch == '.' && !(lastTokenEnd == tokenStart && previousWord != null && Character.isDigit(previousWord.charAt(0)));
                previousWordPrecedingEnd = word == null ? -1 : renderedTokenEnd;
                previousWord = previousWasDot ? null : word;
                previousWasDot = qualifier;
                lastTokenEnd = i;
                // Token recognition uses the input offsets. Slicing the predicate for count or ORDER BY
                // must instead use the offsets after removing comments or separating minus signs.
                renderedTokenEnd = normalized == null ? i : normalized.length() + (i - copyFrom);
            }
        }

        if (depth != 0 || arrayDepth != 0) {
            return RowClauses.malformed(normalized);
        }
        if (orderStart < 0 && !limited && normalized == null) {
            return RowClauses.NONE;
        }
        return new RowClauses(orderStart, orderByEnd, limited, canStrip ? keepEnd : -1,
                normalized == null ? null : normalized.append(sql, copyFrom, len).toString());
    }

    // A keyword in an operand position is a column, e.g. "id = offset + 1" or "ORDER BY limit DESC".
    private static boolean rowClausePosition(final String sql, final int lastTokenEnd, final String previousWord) {
        if (lastTokenEnd == 0) {
            return true;
        }
        if (previousWord == null) {
            // WHY ':': PostgreSQL type casts (e.g. "x::offset + 1", "x::limit", "x::fetch") end with ':',
            // so a following keyword is a type name rather than a row-limiting clause.
            return ",=<>!+-*/%|&^~:".indexOf(sql.charAt(lastTokenEnd - 1)) < 0;
        }
        return !expectsOperand(previousWord);
    }

    private static boolean expectsOperand(final String word) {
        return switch (word.toUpperCase(Locale.ROOT)) {
            case "BY", "AND", "OR", "NOT", "IS", "IN", "LIKE", "ILIKE", "BETWEEN", "WHEN", "THEN", "ELSE", "AS" -> true;
            default -> false;
        };
    }

    /**
     * Sums the positive entries of a JDBC batch update-count array, ignoring zero and negative entries
     * (e.g. {@link java.sql.Statement#SUCCESS_NO_INFO}).
     *
     * @param updateCounts the per-statement update counts returned by a batch execution
     * @return the total number of affected rows
     */
    private static long sumUpdateCounts(final int[] updateCounts) {
        long total = 0;

        for (final int updateCount : updateCounts) {
            if (updateCount > 0) {
                total += updateCount;
            }
        }

        return total;
    }

    /**
     * Sums the positive entries of a JDBC large-batch update-count array, ignoring zero and negative entries
     * (e.g. {@link java.sql.Statement#SUCCESS_NO_INFO}).
     *
     * @param updateCounts the per-statement update counts returned by a batch execution
     * @return the total number of affected rows
     * @throws ArithmeticException if the total overflows a {@code long}
     */
    private static long sumUpdateCounts(final long[] updateCounts) throws ArithmeticException {
        long total = 0;

        for (final long updateCount : updateCounts) {
            if (updateCount > 0) {
                total = Math.addExact(total, updateCount);
            }
        }

        return total;
    }

    /**
     * Returns whether {@code entity} already holds the single-property ID {@code id} returned for it: a driver that returns
     * an explicit ID as the generated key (H2, PostgreSQL, Oracle) hands back the ID the entity was inserted with. Writing it
     * back changed nothing, while inside a transaction the write first took a snapshot of the entity's ID, kept until the
     * transaction ended (see {@link EnclosingIdSnapshot}). A composite ID may come back partial, and is always written.
     * An array ID (such as {@code byte[]}) is compared by its elements: the driver hands back another array instance with
     * the same content.
     *
     * @param entity the inserted entity
     * @param id the ID returned for it
     * @param compareId whether the statement could have bound the single ID property and its current value should be compared
     * @param idGetter reads the entity's ID
     * @return {@code true} if the current ID was compared and already matches the returned key
     */
    private static boolean holdsReturnedId(final Object entity, final Object id, final boolean compareId, final Function<Object, Object> idGetter) {
        // WHY deepEquals: Objects.equals compares arrays by identity, so an explicit array ID never counted as held: the
        // returned array replaced the entity's own instance, and in a transaction the write registered an ID snapshot.
        return compareId && Objects.deepEquals(idGetter.apply(entity), id);
    }

    private static boolean needsBatchIdWrite(final Object entity, final Object id, final boolean compareId, final Function<Object, Object> idGetter,
            final boolean checkScalar) {
        if (id == DeferredIdAssignments.NO_KEY) {
            return false;
        }

        // After the first mismatch only explicit arrays still need comparing. Replacing such
        // an array with a driver copy would change its identity even when its contents match.
        final boolean compare = compareId && (checkScalar || (id != null && id.getClass().isArray()));
        return !holdsReturnedId(entity, id, compare, idGetter);
    }

    /**
     * Skip a rollback snapshot if a uniform batch already holds all its keys. Mixed runs only
     * supply keys for selected rows. Composite keys always need merging because they may be partial.
     */
    private static void writeBatchInsertKeys(final Collection<?> entities, final List<?> ids, final boolean compareSingleId, final ParsedSql propertySql,
            final int batchSize, final Function<Object, Object> idGetter, final BiConsumer<Object, Object> idSetter, final EnclosingIdSnapshot enclosingIds) {
        // Mixed runs have already selected a statement per row and checked all input IDs.
        final boolean checkBinding = compareSingleId && propertySql != null;
        final Iterator<?> keys = ids.iterator();
        boolean writing = false;
        boolean compareId = compareSingleId;
        Class<?> bindingClass = null;
        int index = 0;
        int nextChunk = 0;

        try {
            for (final Object entity : entities) {
                // NamedQuery resolves a bean plan on the first row of each JDBC chunk. An alias
                // on a subclass can bind a different property, even for the same SQL text.
                if (checkBinding && index == nextChunk) {
                    nextChunk += batchSize;
                    if (bindingClass != entity.getClass()) {
                        bindingClass = entity.getClass();
                        compareId = enclosingIds.mayBindId(propertySql, bindingClass);
                    }
                }
                index++;

                final Object id = keys.next();
                if (!needsBatchIdWrite(entity, id, compareId, idGetter, checkBinding && !writing)) {
                    continue;
                }

                // Delay the snapshot until a key really needs writing. One snapshot covers all
                // chunks, including changes made by a setter that throws after assigning a key.
                if (!writing) {
                    if (enclosingIds != null) {
                        enclosingIds.beforeWrite();
                    }
                    writing = true;
                }
                idSetter.accept(id, entity);
            }
        } catch (final Throwable failure) {
            if (writing && enclosingIds != null) {
                enclosingIds.afterFailedWrite(failure);
            }
            throw failure;
        }

        if (writing && enclosingIds != null) {
            enclosingIds.afterWrite();
        }
    }

    /**
     * Validate and bind the same rows, including when routing, an ID getter or a JDBC callback changes
     * the input collection. For inserts, generated keys must also be assigned in the same order.
     * Assigning an ID can shrink a filtered view. Reuse a snapshot taken before cache or transaction routing.
     * Test emptiness on the snapshot itself because a live view can lose its last row during capture.
     */
    private static List<?> orderedBatchRows(final Collection<?> rows) {
        return DaoUtil.snapshotArguments(rows);
    }

    // A routing callback can edit a selection, a batch or an update map before the DAO body runs.
    // Read caches use the captured arguments to build consistent keys. Custom write callbacks and
    // handlers can rely on the original parameter type (for example, a Set of rows).
    // mutableCollections: a library default forwards the collections to application code (see forwardedMethodName).
    private static Object[] snapshotRoutingArguments(final Object[] args, final Class<?>[] paramTypes, final boolean annotatedBatch,
            final boolean mutableCollections) {
        Object[] effective = args;
        for (int i = 0; i < paramTypes.length; i++) {
            final Object value = args[i];
            if (value == null) {
                continue;
            }

            final Object snapshot;
            if (paramTypes[i] == Collection.class || (annotatedBatch && Collection.class.isAssignableFrom(paramTypes[i]))) {
                final Collection<?> values = (Collection<?>) value;
                snapshot = mutableCollections ? new ArrayList<>(values) : DaoUtil.snapshotArguments(values);
            } else if (!annotatedBatch && paramTypes[i] == Map.class) {
                // Preserve null assignments and encounter order. A map using identity keys can
                // contain equal names, which must still be rejected as duplicate write targets.
                final Map<?, ?> updates = (Map<?, ?>) value;
                final Map<?, ?> copy = new LinkedHashMap<>(updates);
                N.checkArgument(copy.size() == updates.size(), "Duplicate write target or changing key set in updateProps");
                snapshot = copy;
            } else if (annotatedBatch && paramTypes[i].isArray()) {
                // Batch methods accept arrays only as @SqlFragmentList. Clone even primitive
                // arrays before routing, so the SQL still describes the captured rows.
                final int length = Array.getLength(value);
                snapshot = java.lang.reflect.Array.newInstance(value.getClass().getComponentType(), length);
                System.arraycopy(value, 0, snapshot, 0, length);
            } else {
                continue;
            }

            if (snapshot != value) {
                if (effective == args) {
                    effective = args.clone();
                }
                effective[i] = snapshot;
            }
        }
        return effective;
    }

    // The library defaults that forward their collection arguments to a differently named proxy method.
    // All other forwarding defaults call a same-named overload.
    private static String forwardedMethodName(final String methodName) {
        return switch (methodName) {
            case "get" -> "getOrNull";
            case "foreach" -> "forEach";
            case "prepareQueryForLargeResult" -> "prepareQuery";
            case "prepareNamedQueryForLargeResult" -> "prepareNamedQuery";
            case "deleteAllJoinEntities" -> "deleteJoinEntities";
            case "loadAllJoinEntities" -> "loadJoinEntities";
            case "loadAllJoinEntitiesIfAbsent" -> "loadJoinEntitiesIfAbsent";
            default -> null;
        };
    }

    /** A diagnostic must not turn a committed batch into a failure that the caller might retry. */
    private static void warnKeyCountMismatch(final Logger daoLogger, final long keyCount, final int rowCount) {
        JdbcUtil.logSafely(() -> {
            if (daoLogger.isWarnEnabled()) {
                daoLogger.warn("The size of returned id list: {} is different from the size of input entity list: {}", keyCount, rowCount);
            }
        });
    }

    /** Pairs generated keys with entities before an ID write can change the caller's collection view. */
    private static List<Object> applyBatchInsertKeys(final Collection<?> entities, final List<Object> ids, final boolean isOneId, final boolean returnIds,
            final ParsedSql propertySql, final int batchSize, final Function<Object, Object> idGetter, final BiConsumer<Object, Object> idSetter,
            final EnclosingIdSnapshot enclosingIds, final Logger daoLogger) {
        if (N.isEmpty(ids) || ids.size() != entities.size()) {
            if (N.notEmpty(ids)) {
                warnKeyCountMismatch(daoLogger, ids.size(), entities.size());
            }
        } else {
            writeBatchInsertKeys(entities, ids, isOneId && propertySql != null, propertySql, batchSize, idGetter, idSetter, enclosingIds);
            if (isOneId) {
                return ids;
            }
        }

        // Reconstruct partial composite or missing keys only for callers that receive them.
        // A void insert may have committed before an otherwise unused ID getter throws.
        return returnIds ? Stream.of(entities).map(idGetter).toList() : null;
    }

    /**
     * Check the declared components directly. A record ID can reject missing values in its constructor,
     * and a full key is only needed after the database has supplied its generated components.
     */
    private static Predicate<Object> defaultIdProperties(final BeanInfo bean, final List<String> idPropNames) {
        if (idPropNames.isEmpty()) {
            return value -> true;
        }

        if (idPropNames.size() == 1) {
            final PropInfo property = bean.getPropInfo(idPropNames.get(0));
            return value -> JdbcUtil.isDefaultIdPropValue(property.getPropValue(value));
        }

        final PropInfo[] properties = new PropInfo[idPropNames.size()];

        for (int i = 0; i < properties.length; i++) {
            properties[i] = bean.getPropInfo(idPropNames.get(i));
        }

        return value -> {
            for (final PropInfo property : properties) {
                if (!JdbcUtil.isDefaultIdPropValue(property.getPropValue(value))) {
                    return false;
                }
            }

            return true;
        };
    }

    /**
     * Shared by the built-in CRUD insert overloads. A supplied SQL statement (including one built from selected
     * properties) fixes the columns. Otherwise each row's ID decides whether to include the ID columns.
     * Use the same data source for ID generation, the rollback snapshot, transaction and statements of an insert.
     */
    private record EntityInserts(BeanInfo entityInfo, List<String> idPropNames, Function<Object, Object> idGetter, BiConsumer<Object, Object> idSetter,
            Predicate<Object> hasDefaultId, Predicate<Object> isDefaultIdTester, String[] keyColumns, ParsedSql withId, ParsedSql withoutId, Logger daoLogger,
            boolean dataSourceOverridden) {

        private Runnable generate(final DaoBase<?, ?> proxy, final EnclosingIdSnapshot ids, final Throwables.Runnable<SQLException> generator)
                throws SQLException {
            // A generator can run a sequence query on this DAO. Resolve the route only once for
            // the whole batch so the sequence and the inserted rows belong to the same database.
            return dataSourceOverridden ? withPinnedDataSourceIfPresent(proxy, ids.dataSource, () -> ids.generate(generator)) : ids.generate(generator);
        }

        Object insert(final DaoBase<?, ?> proxy, final javax.sql.DataSource dataSource, final Jdbc.BiRowMapper<Object> keyExtractor, final Object entity,
                final ParsedSql suppliedSql, final boolean generateId) throws SQLException {
            final EnclosingIdSnapshot enclosingIds = new EnclosingIdSnapshot(dataSource, List.of(entity), idPropNames, entityInfo);
            final boolean missingId = (suppliedSql == null || generateId) && hasDefaultId.test(entity);
            final Runnable restorer = generateId && missingId ? generate(proxy, enclosingIds, () -> idSetter.accept(DaoUtil.generateId(proxy), entity)) : null;
            final ExecutionMark executionMark = restorer == null ? null : new ExecutionMark();
            final Optional<Object> generatedKey;
            final ParsedSql sql;

            try {
                // A custom generator or setter can leave the ID unset. Match the batch path and let the database
                // supply it, unless the caller explicitly chose the columns or provided the SQL.
                final boolean omitId = suppliedSql == null && missingId && (!generateId || hasDefaultId.test(entity));
                sql = suppliedSql != null ? suppliedSql : omitId ? withoutId : withId;
                generatedKey = JdbcUtil.prepareNamedQuery(dataSource, sql, keyColumns)
                        .settParameters(entity, objParamsSetter)
                        .insert(keyExtractor, isDefaultIdTester, executionMark);
            } catch (final Throwable failure) {
                restoreGeneratedIdsUnlessExecuted(restorer, executionMark, failure);
                throw failure;
            }

            if (!generatedKey.isPresent()) {
                return idGetter.apply(entity);
            }

            final Object key = generatedKey.get();
            final boolean singleId = idPropNames.size() == 1;
            if (!holdsReturnedId(entity, key, singleId && enclosingIds.mayBindId(sql, entity.getClass()), idGetter)) {
                enclosingIds.write(() -> idSetter.accept(key, entity));
            }

            // A driver may supply only the generated part of a composite ID. The setter merged it into the entity.
            return singleId ? key : idGetter.apply(entity);
        }

        List<Object> batchInsert(final DaoBase<?, ?> proxy, final javax.sql.DataSource dataSource, final Jdbc.BiRowMapper<Object> keyExtractor,
                final List<?> entities, final int batchSize, final ParsedSql suppliedSql, final boolean generateIds) throws Throwable {
            boolean anyDefault = false;
            boolean anyExplicit = false;

            // Validate every row before writing any IDs or registering a rollback action for the batch.
            for (final Object entity : entities) {
                N.checkArgNotNull(entity, cs.entity);

                if (suppliedSql == null || (generateIds && !anyDefault)) {
                    if (hasDefaultId.test(entity)) {
                        anyDefault = true;
                    } else {
                        anyExplicit = true;
                    }
                }
            }

            final boolean willGenerate = generateIds && anyDefault;
            final EnclosingIdSnapshot enclosingIds = new EnclosingIdSnapshot(dataSource, entities, idPropNames, entityInfo);
            final Runnable restorer;

            if (willGenerate) {
                restorer = generate(proxy, enclosingIds, () -> {
                    for (final Object entity : entities) {
                        if (hasDefaultId.test(entity)) {
                            idSetter.accept(DaoUtil.generateId(proxy), entity);
                        }
                    }
                });

                if (suppliedSql == null) {
                    // A generator can leave a default ID. Classify the actual IDs before deciding which SQL to use.
                    try {
                        anyDefault = N.anyMatch(entities, hasDefaultId);
                        anyExplicit = !anyDefault || anyExplicit || N.anyMatch(entities, entity -> !hasDefaultId.test(entity));
                    } catch (final Throwable failure) {
                        restoreGeneratedIds(restorer, failure);
                        throw failure;
                    }
                }
            } else {
                restorer = null;
            }

            final ParsedSql sql = suppliedSql != null ? suppliedSql : anyExplicit ? withId : withoutId;
            final boolean mixed = suppliedSql == null && anyExplicit && anyDefault;
            // A generator that leaves the ID unset falls back to database generation. This path opens
            // a transaction even for one row, including the Spring participation check before the write.
            final boolean generatorLeftDefault = suppliedSql == null && willGenerate && anyDefault;
            DeferredIdAssignments assignments = null;
            List<Object> ids = null;
            Throwable failureAfterCommit = null;

            if (entities.size() == 1 && !generatorLeftDefault) {
                final ExecutionMark executionMark = restorer == null ? null : new ExecutionMark();

                try {
                    ids = JdbcUtil.prepareNamedQuery(dataSource, sql, keyColumns)
                            .addBatchParameters(entities)
                            .batchInsert(keyExtractor, isDefaultIdTester, executionMark);
                } catch (final Throwable failure) {
                    restoreGeneratedIdsUnlessExecuted(restorer, executionMark, failure);
                    throw failure;
                }
            } else {
                final SqlTransaction tran = beginInsertTransaction(dataSource, restorer);
                Throwable failure = null;

                try {
                    if (mixed) {
                        // Allocate the result buffer inside the rollback guard, after application ID generation.
                        assignments = new DeferredIdAssignments(entities);
                        insertMixedBatch(dataSource, keyExtractor, batchSize, assignments);
                    } else {
                        ids = JdbcFailures.useAndClose(JdbcUtil.prepareNamedQuery(dataSource, sql, keyColumns).closeAfterExecution(false),
                                query -> Seq.of(entities, SQLException.class)
                                        .split(batchSize)
                                        .flatmap(chunk -> query.addBatchParameters(chunk).batchInsert(keyExtractor, KEEP_CHUNK_KEYS))
                                        .toList());
                        if (JdbcUtil.isAllNullIds(ids, isDefaultIdTester)) {
                            ids = null;
                        }
                    }

                    tran.commit();
                } catch (final Throwable e) {
                    failure = e;

                    if (tran.status() != SqlTransaction.Status.COMMITTED) {
                        try {
                            restoreGeneratedIds(restorer, e);
                        } catch (final Throwable restoreFailure) { //NOSONAR - keep fatal VirtualMachineError for rollback
                            failure = restoreFailure;
                            throw restoreFailure;
                        }
                        throw e;
                    }

                    // The rows exist even if restoring the connection failed. Apply their keys before rethrowing.
                    failureAfterCommit = e;
                } finally {
                    JdbcUtil.rollbackAfterTransactionCommand(tran, failure);
                }
            }

            try {
                if (assignments != null) {
                    ids = assignments.apply(idPropNames.size() == 1, idGetter, idSetter, enclosingIds);
                } else {
                    ids = applyBatchInsertKeys(entities, ids, idPropNames.size() == 1, true, sql, batchSize, idGetter, idSetter, enclosingIds, daoLogger);
                }
            } catch (final Throwable keyFailure) {
                throw keepPrimaryFailure(failureAfterCommit, keyFailure);
            }

            if (failureAfterCommit != null) {
                throw failureAfterCommit;
            }

            return ids;
        }

        // Explicit IDs can affect the identity sequence for later rows. Keep consecutive runs in input order,
        // staging the returned keys until the entire transaction has committed.
        private void insertMixedBatch(final javax.sql.DataSource dataSource, final Jdbc.BiRowMapper<Object> keyExtractor, final int batchSize,
                final DeferredIdAssignments assignments) throws SQLException {
            executeMixedBatch(assignments.entities, batchSize, hasDefaultId, () -> JdbcUtil.prepareNamedQuery(dataSource, withoutId, keyColumns),
                    () -> JdbcUtil.prepareNamedQuery(dataSource, withId, keyColumns), (query, chunk) -> assignments.addChunk(chunk.size(),
                            query.addBatchParameters(chunk).batchInsert(keyExtractor, KEEP_CHUNK_KEYS), isDefaultIdTester),
                    () -> assignments.finishRun(daoLogger));
        }
    }

    /**
     * The rollback action that puts back the IDs an insert writes onto its entities if a transaction enclosing the insert rolls
     * back later (see {@code JdbcUtil.registerEnclosingTransactionRollbackAction}). It is
     * registered right before the insert first writes an ID, so that an insert that writes none (its entities carry their IDs,
     * and the database returns no keys for them) takes no snapshot of its entities: one taken before every insert in a
     * transaction cost a batch of a million entities a million weak references. The values written are recorded after each
     * write, so that a rollback puts back only the IDs that still hold them: an ID the application has set since is kept.
     */
    private static final class EnclosingIdSnapshot {
        private final javax.sql.DataSource dataSource;
        private final Collection<?> entities;
        private final List<String> idPropNameList;
        private final BeanInfo entityInfo;
        private RollbackActionLog.IdSnapshot snapshot;
        private boolean registered;

        EnclosingIdSnapshot(final javax.sql.DataSource dataSource, final Collection<?> entities, final List<String> idPropNameList, final BeanInfo entityInfo) {
            this.dataSource = dataSource;
            this.entities = entities;
            this.idPropNameList = idPropNameList;
            this.entityInfo = entityInfo;
        }

        // Only named property bindings can supply the entity ID. Resolve aliases like
        // the binder, before comparing a returned key with an already assigned property.
        boolean mayBindId(final ParsedSql sql, final Class<?> bindingClass) {
            final List<String> names = sql.namedParameters();
            if (names.isEmpty()) {
                return false;
            }

            final String idName = idPropNameList.getFirst();
            final BeanInfo bindings = bindingClass == entityInfo.clazz ? entityInfo : ParserUtil.getBeanInfo(bindingClass);
            for (int i = 0, size = names.size(); i < size; i++) {
                final String name = names.get(i);
                final PropInfo property = bindings.getPropInfo(name);
                if (property != null && idName.equals(property.name)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Generates application IDs and returns the action to undo them if the subsequent insert fails.
         * Recording the written values reads the IDs through application getters. A failing getter must
         * restore the IDs just like a failing setter, since no statement has run yet.
         */
        Runnable generate(final Throwables.Runnable<SQLException> generator) throws SQLException {
            final RollbackActionLog.IdSnapshot restorer = RollbackActionLog.captureIdValues(entities, idPropNameList, entityInfo);
            if (!registered) {
                registered = true;
                // WHY copyInitialValues(): Reuse the already-captured initial ID values without scanning the batch
                // and invoking every ID getter a second time, while keeping the enclosing transaction's mutable
                // writtenValues state independent from restorer (which must unconditionally undo on generation failure).
                snapshot = JdbcUtil.registerEnclosingTransactionRollbackAction(dataSource, restorer::copyInitialValues);
            }

            try {
                generator.run();
                afterWrite();
            } catch (final Throwable failure) {
                restoreGeneratedIds(restorer, failure);
                afterFailedWrite(failure);
                throw failure;
            }

            // Once a failed insert puts its generated IDs back, an enclosing rollback must compare against those
            // restored values. The application may subsequently reuse the discarded IDs.
            return () -> {
                try {
                    restorer.run();
                } catch (final Throwable failure) {
                    afterFailedWrite(failure);
                    throw failure;
                }
                afterWrite();
            };
        }

        /**
         * Registers the snapshot with the enclosing transaction, if there is one, capturing the IDs before the first write;
         * later calls do nothing.
         */
        void beforeWrite() {
            if (!registered) {
                registered = true;
                snapshot = JdbcUtil.registerEnclosingTransactionRollbackAction(dataSource,
                        () -> RollbackActionLog.captureIdValues(entities, idPropNameList, entityInfo));
            }
        }

        /**
         * Records the ID values just written, even if a callback rolled back a nested scope during the write.
         */
        void afterWrite() {
            if (snapshot != null) {
                if (snapshot.wasConsumed()) {
                    // A generator or setter can recover from a nested rollback and finish assigning IDs.
                    // The rollback drained the local log before those assignments. Track the later writes
                    // until the outer rollback, leaving Spring's savepoint and completion decisions alone.
                    final TransactionContext context = TransactionContext.getTransaction(dataSource, SqlTransaction.CreatedBy.JDBC_UTIL);
                    if (context != null && !context.isSpringParticipating() && context.status() == SqlTransaction.Status.MARKED_ROLLBACK) {
                        snapshot = snapshot.copyInitialValues();
                        context.addRollbackAction(snapshot);
                    }
                }
                snapshot.recordWrittenValues();
            }
        }

        /**
         * Records the ID values a failed write has left as the values written (those it has just put back, after a failed ID
         * generation, or those a failed database-key setter left), so that a rollback of the enclosing transaction leaves an ID
         * the application sets afterwards alone. WHY: with no write recorded (the ID generation or the ID setter failed before
         * any was), such a rollback put back every captured ID, overwriting one the application had set since, e.g. to retry
         * the insert. A failure to read the values is attached to {@code failure}.
         *
         * @param failure the failure of the write, being propagated
         */
        void afterFailedWrite(final Throwable failure) {
            try {
                afterWrite();
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                // WHY Throwable: an undeclared checked exception of an ID getter escaped here, replacing the write's own failure.
                if (keepPrimaryFailure(failure, e) instanceof final VirtualMachineError vmError && vmError != failure) {
                    throw vmError;
                }
            }
        }

        /**
         * Writes the keys the database generated onto the entities (see {@link #beforeWrite()} and {@link #afterWrite()}),
         * recording the values a failing setter left as written too (see {@link #afterFailedWrite(Throwable)}). WHY: a key
         * setter that failed after assigning (a custom setter, or the setter of a later entity of a batch, after those of the
         * earlier ones) recorded no write, so a rollback put back every captured ID, also one the application had set since.
         *
         * @param writes the setter calls
         */
        void write(final Runnable writes) {
            beforeWrite();

            try {
                writes.run();
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                // WHY Throwable: an undeclared checked exception of a key setter skipped recording the values it left as written.
                afterFailedWrite(e);
                throw e;
            }

            afterWrite();
        }

        /**
         * As {@link #write(Runnable)}, for an insert that may have no snapshot.
         *
         * @param enclosingIds the snapshot, or {@code null} to only run {@code writes}
         * @param writes the setter calls
         */
        static void write(final EnclosingIdSnapshot enclosingIds, final Runnable writes) {
            if (enclosingIds == null) {
                writes.run();
            } else {
                enclosingIds.write(writes);
            }
        }
    }

    private static boolean isBuiltInCache(final Jdbc.DaoCache cache) {
        return cache instanceof Jdbc.DefaultDaoCache || cache instanceof Jdbc.DaoCacheByMap;
    }

    // A custom lookup runs after key formation and before SQL execution. Isolate its
    // argument slots so replacing a value cannot publish another row under that key.
    private static Object[] cacheArguments(final Jdbc.DaoCache cache, final Object[] args) {
        return args == null || args.length == 0 || isBuiltInCache(cache) ? args : args.clone();
    }

    private static String tableCacheKey(final String tableName) {
        return Strings.concat(JdbcUtil.CACHE_KEY_SEPARATOR, JdbcUtil.encodeCacheKeySegment(tableName), JdbcUtil.CACHE_KEY_SEPARATOR);
    }

    private static boolean needsCustomCacheKey(final List<Jdbc.DaoCache> caches) {
        for (int i = 0, size = caches.size(); i < size; i++) {
            if (!isBuiltInCache(caches.get(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * A join DELETE uses the source DAO's dialect to name the referenced table, even if a different DAO prepares the statement.
     * Include known junctions for that table because a foreign-key cascade can remove their rows as well.
     */
    private static void addJoinDeleteTables(final Set<String> affected, final Map<String, JoinInfo> joins, final NamingPolicy namingPolicy,
            final Collection<?> names) {
        for (final Object name : names) {
            final JoinInfo join = name instanceof String ? joins.get(name) : null;
            if (join != null) {
                affected.add(getTableName(join.referencedEntityClass, join.referencedBeanInfo, namingPolicy, null));
            }
        }

        for (final JoinInfo join : joins.values()) {
            if (join.middleEntityClass != null && affected.contains(getTableName(join.referencedEntityClass, join.referencedBeanInfo, namingPolicy, null))) {
                affected.add(getTableName(join.middleEntityClass, ParserUtil.getBeanInfo(join.middleEntityClass), namingPolicy, null));
            }
        }
    }

    private enum BatchWrite {
        NOT_BATCHED, EMPTY, NONEMPTY
    }

    /** Refreshes one write's thread-local and DAO caches, preserving failures from each cache. */
    private record CacheRefresh(DaoBase<?, ?> proxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature, String tableName, String key,
            Object result, Throwable invocationFailure, boolean invalidatesNow, javax.sql.DataSource transactionSource, BatchWrite batchWrite) {

        Throwable updateAll(final List<Jdbc.DaoCache> caches, final Object pendingCommit, final Throwable priorFailure) {
            if (pendingCommit != null) {
                PendingCommits.add(tableName, pendingCommit);
            }
            if (invalidatesNow) {
                // Advance the generation before eviction so a racing reader cannot put back the old result.
                CacheGenerations.invalidating(tableName);
            }

            Throwable failure = priorFailure;
            for (int i = 0, size = caches.size(); i < size; i++) {
                failure = update(caches.get(i), failure);
            }
            return failure;
        }

        private Throwable update(final Jdbc.DaoCache cache, final Throwable priorFailure) {
            // A routing callback or ID setter may have emptied or invalidated the caller's own
            // view. Built-in caches need only the original emptiness decision, even at commit.
            final boolean builtIn = isBuiltInCache(cache);
            if (builtIn && batchWrite == BatchWrite.EMPTY) {
                return priorFailure;
            }

            Throwable failure = priorFailure;

            if (invalidatesNow) {
                try {
                    cache.update(key, result, proxy, builtIn && batchWrite == BatchWrite.NONEMPTY ? null : cacheArguments(cache, args), signature);
                } catch (final Throwable e) {
                    // The invocation failure already propagates. Attaching it to another update's failure can form a cycle.
                    if (e != invocationFailure) {
                        failure = keepPrimaryFailure(failure, e);
                    }
                }
            }

            if (transactionSource != null) {
                try {
                    // Even if the immediate update failed, the caller can still commit the write. Register the
                    // second invalidation independently so a temporary cache failure cannot leave stale results.
                    runCacheUpdateAfterCommit(transactionSource, proxy, cache, tableName, key, result, args, signature);
                } catch (final Throwable e) {
                    if (e != invocationFailure) {
                        failure = keepPrimaryFailure(failure, e);
                    }
                }
            }

            return failure;
        }
    }

    /**
     * Registers a cache update after the write's transaction commits (see {@code JdbcUtil.runAfterCommit}). A write that
     * joins a transaction managed by {@code JdbcUtil} updates the cache only at commit. Other writes can also invalidate
     * it immediately (see {@code invalidatesNow} in the cache wrapper).
     *
     * <p>A built-in cache invalidates by table once per transaction. Keeping an update per write used to retain every
     * batch of a chunked import until commit and scan the cache once per chunk. A custom cache still receives each
     * write with its original arguments and result.</p>
     *
     * @param dataSource the DAO's data source
     * @param proxy the DAO the write ran through
     * @param cache the cache to update
     * @param tableName the DAO's table
     * @param cacheKey the write's cache key
     * @param result the write's result
     * @param args the write's arguments
     * @param methodSignature the write's method signature
     */
    private static void runCacheUpdateAfterCommit(final javax.sql.DataSource dataSource, @SuppressWarnings("rawtypes") final DaoBase proxy,
            final Jdbc.DaoCache cache, final String tableName, final String cacheKey, final Object result, final Object[] args,
            final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
        if (isBuiltInCache(cache)) {
            // The key that names the table only, as for a write whose arguments can't be serialized. No result: the update
            // stands for every write of the transaction on the table, so it invalidates the table whatever a single write changed
            // (with a result of zero rows, a built-in cache skips the update of a built-in write).
            final String tableKey = tableCacheKey(tableName);

            JdbcUtil.runAfterCommit(dataSource, new CacheUpdateKey(cache, tableName), () -> {
                CacheGenerations.invalidating(tableName);
                cache.update(tableKey, null, proxy, null, methodSignature);
            });
        } else {
            // An afterInvoke callback may replace argument slots before the outer transaction commits.
            final Object[] committedArgs = cacheArguments(cache, args);
            JdbcUtil.runAfterCommit(dataSource, null, () -> {
                CacheGenerations.invalidating(tableName);
                cache.update(cacheKey, result, proxy, committedArgs, methodSignature);
            });
        }
    }

    /**
     * Removes a result just stored in {@code cache} for {@code cacheKey} because an invalidation of its table ran while it
     * was read (see {@link CacheGenerations}). A {@code DaoCache} removes no single entry: a built-in cache invalidates the
     * table, another cache is updated as for a write with the read's key, which names the table.
     */
    private static void invalidateStoredResult(final Jdbc.DaoCache cache, final String tableName, final String cacheKey,
            @SuppressWarnings("rawtypes") final DaoBase proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
        if (isBuiltInCache(cache)) {
            cache.update(tableCacheKey(tableName), null, proxy, null, methodSignature);
        } else {
            cache.update(cacheKey, null, proxy, cacheArguments(cache, args), methodSignature);
        }
    }

    /**
     * The connection holders of the Spring-managed transactions that wrote a table and have not completed yet, by invalidation
     * generation (see {@link CacheGenerations}, which shares one between the table names that hash to it): while one of them
     * runs, the shared caches (a DAO's and an {@code openDaoCacheScope}'s) neither serve nor store results of the table read
     * outside it. WHY: a write in a Spring-managed transaction invalidated the caches right away and again once the transaction
     * had committed, as Spring's transaction synchronization reported it, which is that of the innermost transaction on the
     * thread. A read outside the transaction in between stored the rows as they were before it, which the cache kept for good
     * (with a cache by map) once the second invalidation was lost or ran too early: the write joined an enclosing transaction
     * from inside another transaction manager's transaction, which then rolled back (or committed before the enclosing one), or
     * the synchronization was disabled. What tells when the transaction has completed, whatever synchronizations Spring runs:
     * its {@code SpringTransactionOwners.Owner}, if a {@link SpringTransactionTracker} is registered with its transaction
     * manager (published in a {@code volatile} field, so that every thread sees it; JPA transactions included), or else the
     * holder of a {@code DataSourceTransactionManager} or {@code JdbcTransactionManager} transaction (see
     * {@code JdbcUtil.springResourceRecordingCompletion}), whose transaction-active flag another thread may see change late,
     * so a delayed observation keeps the caches out longer. Without a tracker that flag cannot distinguish failed cleanup.
     * Tracked entries are forgotten only after reported or explicitly confirmed settlement, and are held independently of GC
     * from their first cache-affecting write. A JPA transaction's holder tells nothing: without a tracker, writes in one rely
     * on the synchronization alone.
     */
    private static final class PendingCommits {
        /** The index of the holders of the writes of every table (a DAO with an empty table name). */
        private static final int ALL_TABLES = CacheGenerations.SLOTS;
        // Two ConnectionHolder instances can compare equal but finish independently. Keep each one
        // until its own completion, without calling application equals/hashCode under the slot lock.
        private static final AtomicReferenceArray<WeakIdentityConcurrentMap<Boolean>> holders = new AtomicReferenceArray<>(ALL_TABLES + 1);

        private PendingCommits() {
            // utility class
        }

        /**
         * Returns what tells when the Spring-managed transaction that owns the connection of {@code dataSource} completes:
         * its {@code SpringTransactionOwners.Owner}, if a {@link SpringTransactionTracker} is registered with its transaction
         * manager (any transaction manager whose transaction object exposes its JDBC connection holder, JPA ones included),
         * or else its connection holder, if it records the completion (see
         * {@code JdbcUtil.springResourceRecordingCompletion}).
         *
         * @param dataSource the data source written
         * @return the owner or the holder, or {@code null} if neither tells (a JPA transaction without a tracker)
         */
        static Object pendingCommitOf(final javax.sql.DataSource dataSource) {
            final SpringTransactionOwners.Owner owner = SpringTransactionOwners.of(JdbcUtil.boundSpringResource(dataSource));

            return owner != null ? owner : JdbcUtil.springResourceRecordingCompletion(dataSource);
        }

        /**
         * Records that the transaction told by {@code holder} wrote {@code tableName}.
         *
         * @param tableName the table, or an empty name for every table
         * @param holder the owner or the connection holder, from {@link #pendingCommitOf(javax.sql.DataSource)}
         */
        static void add(final String tableName, final Object holder) {
            if (holder instanceof final SpringTransactionOwners.Owner owner) {
                // Retain the lightweight owner independently of this weak map, even if no completion callback arrives: as a
                // weak key alone, garbage collection released the block while pending work could still commit (see
                // SpringTransactionOwners.Owner.cacheWrite).
                owner.cacheWrite(tableName);
            }

            final int index = Strings.isEmpty(tableName) ? ALL_TABLES : CacheGenerations.slotOf(tableName);
            WeakIdentityConcurrentMap<Boolean> map = holders.get(index);

            if (map == null) {
                holders.compareAndSet(index, null, new WeakIdentityConcurrentMap<>());
                map = holders.get(index);
            }

            synchronized (map) {
                // Set before the write's invalidation bumps the generation: see the read path of the cache wrapper.
                map.put(holder, Boolean.TRUE);
            }
        }

        /**
         * Returns whether a transaction that wrote a table of generation {@code slot} (or every table) still runs, forgetting
         * those that have completed.
         *
         * @param slot the table's generation (see {@link CacheGenerations#slotOf(String)})
         * @return {@code true} if one does
         */
        static boolean isPending(final int slot) {
            return isPendingAt(ALL_TABLES) || isPendingAt(slot);
        }

        private static boolean isPendingAt(final int index) {
            final WeakIdentityConcurrentMap<Boolean> map = holders.get(index);
            if (map == null || map.size() == 0) {
                return false;
            }

            final CompletionCheck check = new CompletionCheck();
            final boolean pending;

            synchronized (map) {
                map.removeKeysIf(check);
                pending = map.size() != 0;
            }

            // A logger/appender is external code and may block or reenter a DAO. Never call it under the map monitor.
            if (check.warnings != null) {
                for (final SpringTransactionOwners.Owner owner : check.warnings) {
                    owner.warnIfUnresolved();
                }
            }

            return pending;
        }

        private static final class CompletionCheck implements Predicate<Object> {
            private List<SpringTransactionOwners.Owner> warnings;

            @Override
            public boolean test(final Object entry) {
                if (!(entry instanceof final SpringTransactionOwners.Owner owner)) {
                    return JdbcUtil.hasSpringTransactionCompleted(entry);
                }
                if (owner.isCompleted()) {
                    return true;
                }
                if (owner.needsWarning()) {
                    if (warnings == null) {
                        warnings = new ArrayList<>();
                    }
                    warnings.add(owner);
                }
                return false;
            }
        }
    }

    /**
     * The invalidation generations of the cached tables: every invalidation of a table's cached results bumps its generation
     * first, and a read stores its result only while the generation it saw before reading is current. A fixed number of
     * generations, each shared by the table names that hash to it ignoring case, across caches and data sources: an
     * invalidation of another table sharing the generation only skips a store. A table name that is empty (a built-in cache
     * then clears all its entries) bumps the generation of every table.
     *
     * <p>WHY ignoring case: the built-in caches invalidate the entries of a table ignoring the case of its name (see
     * {@code Jdbc.DaoCacheByMap}), while the generations were keyed by the exact name, so a write through a DAO declaring the
     * table in another letter case left the generation of a read through the first DAO unchanged, and the read stored the rows
     * it had fetched before the write. WHY a fixed number: one generation per table name, kept for the JVM's life, grew without
     * limit for DAOs created per table name (a table per tenant or per day).</p>
     */
    static final class CacheGenerations {
        private static final int SLOTS = 1024; // a power of two
        private static final AtomicLongArray byTable = new AtomicLongArray(SLOTS);
        private static final AtomicLong allTables = new AtomicLong();

        private CacheGenerations() {
            // utility class
        }

        static int hashIgnoreCase(final String tableName) {
            int h = 0;

            if (tableName != null) {
                for (int i = 0, len = tableName.length(); i < len;) {
                    // Fold by code point via Character.toLowerCase(Character.toUpperCase(cp)): guarantees every pair
                    // considered equal by String.equalsIgnoreCase (which folds UTF-16 char units) shares the same hash,
                    // while also folding supplementary case pairs (e.g., Deseret capital/small letters) consistently.
                    final int codePoint = tableName.codePointAt(i);
                    h = 31 * h + Character.toLowerCase(Character.toUpperCase(codePoint));
                    i += Character.charCount(codePoint);
                }
            }

            return h;
        }

        /**
         * Returns the generation of {@code tableName}: names that {@link String#equalsIgnoreCase(String)} takes for equal
         * share one.
         *
         * @param tableName the table name, or {@code null}
         * @return the index of its generation
         */
        static int slotOf(final String tableName) {
            final int h = hashIgnoreCase(tableName);

            return (h ^ (h >>> 16)) & (SLOTS - 1);
        }

        static long current(final int slot) {
            // Both only grow, so the sum changes whenever either does.
            return byTable.get(slot) + allTables.get();
        }

        static void invalidating(final String tableName) {
            if (Strings.isEmpty(tableName)) {
                allTables.incrementAndGet();
            } else {
                byTable.incrementAndGet(slotOf(tableName));
            }
        }
    }

    /**
     * Identifies the update of a built-in DAO cache for a table after a commit (see
     * {@link #runCacheUpdateAfterCommit}): equal for the same cache instance and table (ignoring case, matching built-in cache invalidation).
     */
    record CacheUpdateKey(Jdbc.DaoCache cache, String tableName) {
        @Override
        public boolean equals(final Object obj) {
            // Compare the cache by identity: a custom DaoCache may define value equality, yet distinct caches are distinct.
            return obj instanceof final CacheUpdateKey other && other.cache == cache && Strings.equalsIgnoreCase(other.tableName, tableName);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(cache) * 31 + CacheGenerations.hashIgnoreCase(tableName);
        }
    }

    /**
     * Returns whether {@code daoInterface} overrides {@code dataSource()} with a default method, whose data source its
     * statements then run on.
     *
     * @param daoInterface the DAO interface
     * @return {@code true} if its {@code dataSource()} is not abstract
     */
    private static boolean isDataSourceOverridden(final Class<?> daoInterface) {
        try {
            return !Modifier.isAbstract(daoInterface.getMethod("dataSource").getModifiers());
        } catch (final NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * Returns whether {@code daoInterface} overrides {@code targetEntityClass()} with a default method.
     *
     * @param daoInterface the DAO interface
     * @return {@code true} if its {@code targetEntityClass()} is not abstract
     */
    private static boolean isTargetEntityClassOverridden(final Class<?> daoInterface) {
        try {
            return !Modifier.isAbstract(daoInterface.getMethod("targetEntityClass").getModifiers());
        } catch (final NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * Only data fixed by the declaring interface belongs here. A proxy supplies its own type bindings,
     * handlers, SQL mapper and cache. In particular, a shared default-method handle never binds a receiver.
     * Cache entries follow the lifetime of their declaring interface.
     */
    private record MethodMetadata(boolean nonDBOperation, Transactional transaction, MethodHandle defaultHandle, String simpleName, String fullName,
            String cacheName) {
        static MethodMetadata forMethod(final Method method) {
            final MethodMetadata cached = methodMetadata.get(method.getDeclaringClass()).get(method);
            return cached != null ? cached : inspect(method);
        }

        private static MethodMetadata inspect(final Method method) {
            final Class<?> owner = method.getDeclaringClass();
            final String name = method.getName();
            final String simpleName = owner.getSimpleName() + "." + name;
            final String fullName = ClassUtil.getCanonicalClassName(owner) + "." + name;
            // Proxy arguments are boxed, so int and Integer overloads can have identical serialized arguments.
            final String cacheName = overridableMethodsByName.get(owner).getOrDefault(name, List.of()).size() > 1
                    ? fullName + MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString()
                    : fullName;
            final boolean nonDBOperation = findInheritedAnnotation(method, NonDBOperation.class) != null;
            final Transactional transaction = nonDBOperation ? null : findInheritedAnnotation(method, Transactional.class);
            final MethodHandle defaultHandle = method.isDefault() ? createMethodHandle(method) : null;

            return new MethodMetadata(nonDBOperation, transaction, defaultHandle, simpleName, fullName, cacheName);
        }
    }

    private static final ClassValue<Map<Method, MethodMetadata>> methodMetadata = new ClassValue<>() {
        @Override
        protected Map<Method, MethodMetadata> computeValue(final Class<?> type) {
            // A DAO can also extend a shared API such as AutoCloseable. Storing a MethodMetadata
            // on that longer-lived class would pin this copy of the library after undeployment.
            if (!JdbcUtil.isSameOrAncestorClassLoader(DaoImpl.class.getClassLoader(), type.getClassLoader())) {
                return Map.of();
            }

            final Method[] methods = type.getDeclaredMethods();
            final Map<Method, MethodMetadata> result = HashMap.newHashMap(methods.length);

            for (final Method method : methods) {
                if (Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers()) && !method.isBridge() && !method.isSynthetic()) {
                    result.put(method, MethodMetadata.inspect(method));
                }
            }

            return result;
        }
    };

    /**
     * Returns the annotation of type {@code annotationType} of {@code method}, or else that of the nearest method it overrides
     * in a super-interface of its declaring interface that declares one (an override in between that declares none does not
     * stop the search), as Spring finds {@code @Transactional}. Java does not inherit method
     * annotations, so a default method overriding a {@code @Transactional} one lost its transaction, and one overriding a
     * {@code @NonDBOperation} one (such as {@code dataSource()}) was processed as a database operation. A method of a generic
     * super-interface is overridden when its parameter types, with the type arguments given along the way, erase to those of
     * {@code method} (as {@code save(String)} overrides {@code save(T)} of {@code Base<T>} for {@code Base<String>}).
     *
     * @param <A> the annotation type
     * @param method a method of the DAO interface
     * @param annotationType {@code Transactional} or {@code NonDBOperation}
     * @return the annotation, or {@code null} if neither declares one
     */
    private static <A extends Annotation> A findInheritedAnnotation(final Method method, final Class<A> annotationType) {
        final A declared = method.getAnnotation(annotationType);

        if (declared != null || Modifier.isStatic(method.getModifiers())) {
            return declared;
        }

        final Class<?>[] parameterTypes = method.getParameterTypes();
        // Each super-interface with the type arguments of its type variables, nearest first.
        final ArrayDeque<Tuple2<Class<?>, Map<TypeVariable<?>, Class<?>>>> types = new ArrayDeque<>();
        final Set<Class<?>> visited = new HashSet<>();

        addSuperInterfaces(method.getDeclaringClass(), Map.of(), types);

        while (!types.isEmpty()) {
            final Tuple2<Class<?>, Map<TypeVariable<?>, Class<?>>> next = types.poll();
            final Class<?> type = next._1;

            if (!visited.add(type)) {
                continue;
            }

            for (final Method candidate : overridableMethodsByName.get(type).getOrDefault(method.getName(), List.of())) {
                // WHY the type arguments: looked up by its erased parameter types, save(String) did not find the save(T) it
                // overrides, whose erasure is save(Object); only the bridge method javac adds inherited the annotation.
                if (overridesParameters(candidate, next._2, parameterTypes)) {
                    final A inherited = candidate.getAnnotation(annotationType);

                    if (inherited != null) {
                        return inherited;
                    }
                }
            }

            addSuperInterfaces(type, next._2, types);
        }

        return null;
    }

    /**
     * The methods an interface declares that another one can override (neither private, static, bridge nor synthetic), by
     * name, for {@link #findInheritedAnnotation(Method, Class)}: {@code getDeclaredMethods()} copies every method on each call, and is
     * needed for each method of a DAO and each of its super-interfaces. A {@link ClassValue}: released with the interface.
     */
    private static final ClassValue<Map<String, List<Method>>> overridableMethodsByName = new ClassValue<>() {
        @Override
        protected Map<String, List<Method>> computeValue(final Class<?> type) {
            final Map<String, List<Method>> methods = new HashMap<>();

            for (final Method declared : type.getDeclaredMethods()) {
                if (!declared.isBridge() && !declared.isSynthetic() && !Modifier.isPrivate(declared.getModifiers())
                        && !Modifier.isStatic(declared.getModifiers())) {
                    methods.computeIfAbsent(declared.getName(), k -> new ArrayList<>(1)).add(declared);
                }
            }

            return methods;
        }
    };

    /**
     * Adds the super-interfaces of {@code type} to {@code types}, each with the erasures of the type arguments {@code type}
     * gives its type variables, a type variable of {@code type} erased to its binding in {@code bindings}.
     */
    private static void addSuperInterfaces(final Class<?> type, final Map<TypeVariable<?>, Class<?>> bindings,
            final ArrayDeque<Tuple2<Class<?>, Map<TypeVariable<?>, Class<?>>>> types) {
        for (final Type superInterface : type.getGenericInterfaces()) {
            if (superInterface instanceof final ParameterizedType parameterized && parameterized.getRawType() instanceof final Class<?> raw) {
                final TypeVariable<?>[] variables = raw.getTypeParameters();
                final Type[] arguments = parameterized.getActualTypeArguments();
                final Map<TypeVariable<?>, Class<?>> superBindings = new HashMap<>();

                for (int i = 0; i < variables.length && i < arguments.length; i++) {
                    superBindings.put(variables[i], erasure(arguments[i], bindings));
                }

                types.add(Tuple.of(raw, superBindings));
            } else if (superInterface instanceof final Class<?> raw) {
                types.add(Tuple.of(raw, Map.of()));
            }
        }
    }

    /**
     * Returns whether the parameter types of {@code candidate}, with {@code bindings} applied to the type variables of its
     * declaring interface, erase to {@code parameterTypes}.
     */
    private static boolean overridesParameters(final Method candidate, final Map<TypeVariable<?>, Class<?>> bindings, final Class<?>[] parameterTypes) {
        final Type[] candidateTypes = candidate.getGenericParameterTypes();

        if (candidateTypes.length != parameterTypes.length) {
            return false;
        }

        for (int i = 0; i < candidateTypes.length; i++) {
            if (erasure(candidateTypes[i], bindings) != parameterTypes[i]) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns the erasure of {@code type}, a type variable bound in {@code bindings} erased to its binding there, and another
     * one to its first bound.
     */
    private static Class<?> erasure(final Type type, final Map<TypeVariable<?>, Class<?>> bindings) {
        if (type instanceof final Class<?> cls) {
            return cls;
        } else if (type instanceof final ParameterizedType parameterized) {
            return erasure(parameterized.getRawType(), bindings);
        } else if (type instanceof final GenericArrayType array) {
            return erasure(array.getGenericComponentType(), bindings).arrayType();
        } else if (type instanceof final TypeVariable<?> variable) {
            final Class<?> bound = bindings.get(variable);
            return bound != null ? bound : erasure(variable.getBounds()[0], bindings);
        } else if (type instanceof final WildcardType wildcard) {
            return erasure(wildcard.getUpperBounds()[0], bindings);
        }

        return Object.class;
    }

    /**
     * Returns the id extractor for the given DAO: the extractor declared on the DAO interface if present, otherwise
     * {@code defaultIdExtractor}. The resolved extractor is stored in {@code idExtractorHolder} so subsequent calls
     * reuse it.
     *
     * @param idExtractorHolder holder caching the resolved extractor between calls
     * @param defaultIdExtractor the fallback extractor when the DAO declares none
     * @param dao the DAO whose declared id extractor is looked up
     * @return the id extractor to use
     */
    private static Jdbc.BiRowMapper<Object> getIdExtractor(final Holder<Jdbc.BiRowMapper<Object>> idExtractorHolder,
            final Jdbc.BiRowMapper<Object> defaultIdExtractor, final DaoBase<?, ?> dao) {
        // WHY the unlocked first read is safe: Holder's value field is volatile (abacus-common), so this double-checked
        // locking publishes the resolved extractor safely; it only spares the lock once the extractor is resolved.
        Jdbc.BiRowMapper<Object> keyExtractor = idExtractorHolder.value();

        if (keyExtractor == null) {
            synchronized (idExtractorHolder) {
                keyExtractor = idExtractorHolder.value();

                if (keyExtractor == null) {
                    final Jdbc.BiRowMapper<?> declared = DaoUtil.getDeclaredIdExtractor(dao);
                    keyExtractor = declared == null ? defaultIdExtractor : declared::apply;
                    idExtractorHolder.setValue(keyExtractor);
                }
            }
        }

        return keyExtractor;
    }

    /**
     * Distinguishes a missing Kryo dependency from a Kryo parser that is present but failed to initialize.
     * {@code ParserFactory} only exposes a combined availability flag and discards the failure, so the Kryo entry
     * class is probed directly and the parser is created once more to quote the actual failure instead of guessing
     * at a cause. Nothing thrown by the probes escapes: a diagnostic must never fail harder than the condition it
     * describes.
     *
     * @return a sentence naming the cause and the remedy for the Kryo parser being unavailable
     */
    private static String describeKryoUnavailability() {
        try {
            try {
                Class.forName("com.esotericsoftware.kryo.Kryo", false, DaoImpl.class.getClassLoader());
            } catch (final ClassNotFoundException e) {
                return "Kryo is absent from the classpath. Add the Kryo dependency.";
            } catch (final Throwable e) {
                // A restrictive classloader can reject the package outright; the parser attempt below reports it.
            }

            final Throwable root;

            try {
                ParserFactory.createKryoParser();

                return "Kryo was unavailable when this DAO class initialized but its parser can be created now; the DAO keeps its "
                        + "start-up decision. Check for classpath or JVM access changes during start-up.";
            } catch (final Throwable e) {
                // A class loader can report a cyclic chain of causes. Diagnostics must still terminate.
                root = ExceptionUtil.getRootCause(e);
            }

            // The JVM reports a class whose initializer already failed as "Could not initialize class X" with a
            // synthetic ExceptionInInitializerError cause whose message names the original exception.
            final String cause = root instanceof ExceptionInInitializerError && Strings.isNotEmpty(root.getMessage()) ? root.getMessage() : root.toString();
            final boolean missingClass = (cause.contains("NoClassDefFoundError") || cause.contains("ClassNotFoundException"))
                    && !cause.contains("Could not initialize class");

            if (missingClass && (cause.contains("com/esotericsoftware/kryo/") || cause.contains("com.esotericsoftware.kryo."))) {
                return "Kryo is absent from the classpath (" + cause + "). Add the Kryo dependency.";
            } else if (missingClass) {
                return "Kryo is on the classpath but one of its dependencies is missing (" + cause + "). Add Kryo's transitive dependencies "
                        + "(minlog, objenesis, reflectasm).";
            } else if (root instanceof SecurityException) {
                return "Kryo is on the classpath but loading it was denied (" + cause + "). Check the classloader or security policy.";
            }

            return "Kryo is on the classpath but its parser failed to initialize (" + cause + "). Check the JVM's Unsafe/module access options "
                    + "(for example --sun-misc-unsafe-memory-access) and the Kryo dependency versions.";
        } catch (final Throwable e) {
            return "Kryo is unavailable and the cause could not be determined (" + e + ").";
        }
    }

    /**
     * Returns {@code declaredType} when it is resolved to something more specific than {@code Object}; otherwise the
     * type of the runtime class shared by all non-{@code null} elements of {@code elements}, falling back to
     * {@code declaredType} (possibly {@code null}) when the elements have no single common class or share a
     * container class the copy cannot build.
     *
     * <p>A JDK view such as {@code Collections.unmodifiableSortedMap}, {@code TreeMap.descendingMap} or
     * {@code List.of} has no default constructor, so naming it as the element type would fail the copy with
     * "No default constructor found". Left untyped, such an element is rebuilt from its runtime shape instead
     * (a sorted one keeps its comparator, an ordinary one becomes the JSON default container).</p>
     *
     * <p>A resolved declared type that a type variable of the method's return type is bound to by the DAO yields to the
     * class its elements share, see {@link #boundRuntimeTypeOr}: the bound type is then only the fallback for elements of
     * different classes. (A bound abstract bean class is no fallback: it never gets here as a declared type, see
     * {@link #eraseUninstantiableBoundBeanClasses}.)</p>
     *
     * <p>A shared class the copy cannot build is not named: a container class without a constructor the parser can call,
     * or a bean class it cannot construct (no no-argument constructor, all-arguments constructor or builder, or an
     * anonymous class), see {@link #jsonConstructibleContainerClasses}. Such beans keep the declared type (the parser's
     * untyped form, a {@code Map}, where there is none).</p>
     *
     * <p>Beans left without a type here (they are of different classes) are copied one by one, each as its own class, see
     * {@link #holdsRuntimeTypedJsonBean}.</p>
     *
     * @param declaredType the declared element type, or {@code null} if unknown
     * @param elements the runtime elements to inspect
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     * @return the type to deserialize the elements as, or {@code null} if none could be determined
     */
    private static com.landawn.abacus.type.Type<?> resolvedOrRuntimeType(final com.landawn.abacus.type.Type<?> declaredType, final Iterable<?> elements,
            final JsonBoundTypes boundTypes) {
        if (declaredType != null && !Object.class.equals(declaredType.javaType())) {
            return boundRuntimeTypeOr(declaredType, elements, boundTypes);
        }

        final Class<?> elementClass = uniformElementClass(elements);

        if (elementClass == null) {
            return declaredType;
        }

        // Not a container or bean class the parser cannot construct: its elements stay untyped (see the Javadoc).
        return jsonConstructibleContainerClasses.get(elementClass) ? N.typeOf(elementClass) : declaredType;
    }

    /**
     * Returns the type to read {@code elements} as in a position of the resolved type {@code declaredType}:
     * {@code declaredType} itself, unless the position is declared through a type variable that the DAO binds (see
     * {@link JsonBoundTypes}) and the non-{@code null} elements share one proper subclass of the declared class that the
     * copy can build (see {@link #jsonConstructibleContainerClasses}). Then it is
     * <ul>
     * <li>the type of that class, for a declared type whose class a type variable is bound to, also with type arguments
     * (a uniform {@code [Dog, Dog]} of a {@code List<T>} with {@code T} bound to {@code Animal} is read as {@code Dog}s,
     * and so are {@code FancyBox}es for {@code T} bound to {@code Box<String>}, see
     * {@link #boundTypeVariableClasses});</li>
     * <li>that container class with the type arguments of the declared type, for a parameterized collection or map type
     * a type variable is bound to (the {@code LinkedHashMap} rows of a {@code List<T>} with {@code T} bound to
     * {@code Map<String, Object>} are read as {@code LinkedHashMap<String, Object>}).</li>
     * </ul>
     * The rule holds at any depth of the result: for the elements of a collection, the values of a map and the value of
     * an {@code Optional}/{@code Nullable}, each container being looked at on its own.
     *
     * <p>WHY: 4.10.0 left a {@code List<T>}/{@code Map<String, T>}/{@code Optional<T>} declared on a generic intermediate
     * interface unresolved and typed its elements by their shared runtime class, so a uniform {@code [Dog, Dog]} for
     * {@code T = Animal} came back as {@code Dog}s, and rows that were {@code LinkedHashMap}s (or sets that were
     * {@code TreeSet}s) for {@code T = Map<String, Object>} kept their class and iteration order. The bound type, now
     * resolved, must not replace that: Dog-only properties were lost, and the rows came back as {@code HashMap}s, in
     * another column order than the uncached call had returned. Below the root, where 4.10.0 read such elements untyped,
     * the bound type alone would likewise return the elements of a {@code Map<String, List<T>>} cut down to it.</p>
     *
     * @param declaredType the resolved type of the position, or {@code null} if unknown
     * @param elements the runtime elements, map values or held value of one container
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     * @return the type to deserialize the elements as; {@code declaredType} itself if the position does not yield
     */
    private static com.landawn.abacus.type.Type<?> boundRuntimeTypeOr(final com.landawn.abacus.type.Type<?> declaredType, final Iterable<?> elements,
            final JsonBoundTypes boundTypes) {
        if (declaredType == null || boundTypes.isEmpty()) {
            return declaredType;
        }

        final Class<?> declaredClass = declaredType.javaType();
        final ParameterizedType boundContainerType = boundTypes.containerTypes().get(declaredType);

        // Object stands for an erased bound class (see isRuntimeTypedJsonPosition), which has its own rules.
        if (boundContainerType == null && (Object.class.equals(declaredClass) || !boundTypes.classes().contains(declaredClass))) {
            return declaredType;
        }

        final Class<?> elementClass = uniformElementClass(elements);

        if (elementClass == null || elementClass == declaredClass || !declaredClass.isAssignableFrom(elementClass)
                || !jsonConstructibleContainerClasses.get(elementClass)) {
            return declaredType;
        }

        if (boundContainerType == null) {
            return N.typeOf(elementClass);
        }

        // The class the parser builds for the declared interface anyway.
        if ((declaredClass == Map.class && elementClass == HashMap.class) || (declaredClass == Set.class && elementClass == HashSet.class)
                || ((declaredClass == List.class || declaredClass == Collection.class) && elementClass == ArrayList.class)) {
            return declaredType;
        }

        return runtimeContainerTypeOr(declaredType, elementClass, boundContainerType);
    }

    /**
     * Returns the type of the container class {@code containerClass} with the type arguments of {@code boundContainerType}
     * (the declaration of {@code declaredType}), so that a copy read as it keeps both the class of the source container
     * and the declared element (key/value) types; {@code declaredType} if no such type can be built.
     */
    private static com.landawn.abacus.type.Type<?> runtimeContainerTypeOr(final com.landawn.abacus.type.Type<?> declaredType, final Class<?> containerClass,
            final ParameterizedType boundContainerType) {
        try {
            // The type factory reads the arguments as the element (key/value) types of the named container class, whatever
            // type parameters that class declares itself.
            return com.landawn.abacus.type.Type.of(new ResolvedParameterizedType(containerClass, boundContainerType.getActualTypeArguments(), null));
        } catch (final RuntimeException e) {
            return declaredType;
        }
    }

    /**
     * Returns whether {@code type} is the type of one of the library's immutable container classes that the JSON parser
     * and {@link #copyJsonContainerTree} know how to rebuild by class identity: a class the parser has an
     * {@code ImmutableList}, {@code ImmutableSet} or {@code ImmutableMap} type for (also the sorted and navigable variants
     * and the library's own list implementations), or {@code ImmutableCollection} or {@code ImmutableBiMap} itself, which
     * the parser builds through registered factories. Another subclass of {@code ImmutableCollection}, such as the
     * package-private one {@code N.slice(Collection, int, int)} returns for a collection that is not a {@code List}, is
     * not one of them.
     *
     * @param type the type of the class to check
     * @return {@code true} if the parser rebuilds the class by name
     */
    private static boolean isKnownJsonImmutableContainer(final com.landawn.abacus.type.Type<?> type) {
        // WHY by type: every subclass of ImmutableCollection counted, but the parser rebuilds only the classes it has a type
        // or a factory for, so a result (or the elements of an untyped position) of such a subclass without a no-argument
        // constructor was named as its own class, and every call of the method failed ("No default constructor found in
        // class: ...Iterables.Slice"), the first, uncached one included.
        final Class<?> cls = type.javaType();

        return type instanceof com.landawn.abacus.type.ImmutableListType || type instanceof com.landawn.abacus.type.ImmutableSetType
                || type instanceof com.landawn.abacus.type.ImmutableMapType || cls == com.landawn.abacus.util.ImmutableCollection.class
                || cls == com.landawn.abacus.util.ImmutableBiMap.class;
    }

    /**
     * Returns whether {@code type} can be named as a JSON element type: any type the parser does not treat as a
     * container (scalars, beans, and application-registered types with their own string form), one of the library's
     * immutable containers the parser rebuilds by name ({@code ImmutableList}, {@code ImmutableSet}, {@code ImmutableMap}
     * and their variants, see {@link #isKnownJsonImmutableContainer}), or a named container class with a no-argument
     * constructor the parser can call. Another container class implementing the {@link com.landawn.abacus.util.Immutable}
     * marker, or another subclass of {@code ImmutableCollection}, is judged like any other container class.
     *
     * @param type the type resolved for the runtime class shared by the elements
     * @return {@code true} if the copy can deserialize elements as {@code type}
     */
    private static boolean isUsableJsonElementType(final com.landawn.abacus.type.Type<?> type) {
        // WHY not every Immutable: any class may implement the marker, and the parser rebuilds by name only the library's
        // own immutable containers. An application (or anonymous) container implementing it without a no-argument constructor
        // the parser can call was named as the element type (or kept as a non-public root's class), so every call of the
        // method failed ("No default constructor found ..."); now it is rebuilt as the default container of its kind.
        if (!(type.isCollection() || type.isMap()) || isKnownJsonImmutableContainer(type)) {
            return true;
        }

        // The parser rejects an anonymous container class (recreating it would rerun its initializer).
        if (type.javaType().isAnonymousClass()) {
            return false;
        }

        for (final Constructor<?> constructor : type.javaType().getDeclaredConstructors()) {
            if (constructor.getParameterCount() == 0) {
                // WHY accessible: the parser makes a non-public constructor accessible first, which a JDK class does not
                // permit (e.g. the private one of Collections.emptyList()'s class): naming that class failed the copy with an
                // IllegalAccessException. A copy of the Constructor is probed: getDeclaredConstructors() returns new ones.
                return constructor.trySetAccessible();
            }
        }

        return false;
    }

    /**
     * Returns the runtime class shared by all non-{@code null} elements of {@code elements}, or {@code null} if there
     * is no non-{@code null} element or the non-{@code null} elements are of different classes. An enum constant counts
     * as an instance of its enum class ({@link Enum#getDeclaringClass()}), also a constant with a body.
     *
     * @param elements the elements to inspect
     * @return the common runtime class of the non-{@code null} elements, or {@code null}
     */
    private static Class<?> uniformElementClass(final Iterable<?> elements) {
        Class<?> elementClass = null;

        for (final Object element : elements) {
            if (element == null) {
                continue;
            }

            // WHY getDeclaringClass: a constant with a body is of an anonymous subclass of its enum, so a container also holding
            // the enum's other constants was copied untyped (they came back as Strings), and the subclass is resolved by name
            // (an enum that the library's class loader cannot see failed every call with "No class found by name").
            final Class<?> cls = element instanceof final Enum<?> constant ? constant.getDeclaringClass() : element.getClass();

            if (elementClass == null) {
                elementClass = cls;
            } else if (elementClass != cls) {
                return null;
            }
        }

        return elementClass;
    }

    /**
     * Returns {@code call} unchanged when {@code method} declares {@link SQLException} (or a supertype of it);
     * otherwise returns a wrapper that rethrows any {@link SQLException} raised by {@code call} as
     * {@link UncheckedSQLException}, so a checked failure never escapes the proxy as
     * {@link java.lang.reflect.UndeclaredThrowableException}.
     *
     * @param method the DAO method whose {@code throws} clause decides whether wrapping is needed
     * @param call the invoker to guard
     * @return {@code call} itself, or a wrapper converting {@link SQLException} to {@link UncheckedSQLException}
     */
    @SuppressWarnings("rawtypes")
    private static Throwables.BiFunction<DaoBase, Object[], ?, Throwable> wrapUndeclaredSQLException(final Method method,
            final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> call) {
        return N.anyMatch(method.getExceptionTypes(), e -> e.isAssignableFrom(SQLException.class)) ? call : uncheckedSqlCall(call);
    }

    @SuppressWarnings("rawtypes")
    private static Throwables.BiFunction<DaoBase, Object[], ?, Throwable> uncheckedSqlCall(final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> call) {
        return (proxy, args) -> {
            try {
                return call.apply(proxy, args);
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        };
    }

    /**
     * Logs the completed method, including any time spent in transaction cleanup. A diagnostic
     * failure can supplement a failed operation but cannot make a successful write look retryable.
     */
    private static Throwable logDaoMethodPerf(final Logger daoLogger, final String methodName, final long thresholdMillis, final long startTimeNanos,
            final Throwable failure) {
        try {
            if (JdbcUtil.isDaoMethodPerfLogAllowed && thresholdMillis >= 0 && daoLogger.isInfoEnabled()) {
                final long elapsedTime = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTimeNanos);

                if (elapsedTime >= thresholdMillis) {
                    daoLogger.info("[DAO-QUERY-OPERATION-PERF]-[{}]: {} ms", methodName, elapsedTime);
                }
            }
        } catch (final Throwable diagnostic) {
            if (failure != null || !(diagnostic instanceof Exception || diagnostic instanceof LinkageError)) {
                return keepPrimaryFailure(failure, diagnostic);
            }
            JdbcFailures.restoreInterruptIfInterrupted(diagnostic);
        }
        return failure;
    }

    /**
     * Decides which of two failures of a DAO method's wrap-up (the method's own failure, its performance log, the restore of
     * the thread's SQL-log settings, a handler's {@code afterInvoke}, the cache updates after a write, the put-back of
     * generated IDs) propagates, and attaches the other one to it as suppressed: {@code primary} stays
     * primary, unless {@code later} is a {@link VirtualMachineError} and {@code primary} is not.
     *
     * <p>WHY: a {@code VirtualMachineError} thrown by the performance log or a restore was attached as suppressed to the
     * method's (or the other restore's) failure, so a caller catching that failure went on after a {@code StackOverflowError}
     * or {@code OutOfMemoryError}; the cleanup helpers of {@code JdbcUtil} rethrow one. And an {@link InterruptedException}
     * thrown without being declared (Kotlin, a sneaky throw from a logger or appender) took the thread's interrupt request
     * with it when it ended up as a suppressed exception: only a first restore failure re-set the flag, a second one (or the
     * method's own failure, now suppressed on a {@code VirtualMachineError}) did not.</p>
     *
     * @param primary the failure propagating so far, or {@code null} if none
     * @param later the failure caught after it; not {@code null}
     * @return the failure to propagate: {@code later} if {@code primary} is {@code null} or {@code later} is a
     *         {@code VirtualMachineError} and {@code primary} is not, otherwise {@code primary}
     */
    private static Throwable keepPrimaryFailure(final Throwable primary, final Throwable later) {
        if (primary == null || primary == later) {
            return later;
        }

        final boolean laterWins = later instanceof VirtualMachineError && !(primary instanceof VirtualMachineError);
        final Throwable propagating = laterWins ? later : primary;
        final Throwable suppressed = laterWins ? primary : later;

        JdbcFailures.addSuppressed(propagating, suppressed);

        return propagating;
    }

    // A handler that overrides only afterInvoke may otherwise fail its compiler-generated
    // proxy cast for the first time after an update has committed. Resolve it once per class.
    private static final ClassValue<Class<?>> handlerProxyTypes = new ClassValue<>() {
        @Override
        protected Class<?> computeValue(final Class<?> handlerClass) {
            return handlerProxyType(handlerClass);
        }
    };

    private static Class<?> handlerProxyType(final Type handlerType) {
        final Type proxyType = resolveBoundType(Jdbc.Handler.class.getTypeParameters()[0], collectDaoTypeBindings(handlerType));
        return erasure(proxyType, Map.of());
    }

    private static void checkHandlerProxyType(final String name, final Class<?> required, final Class<?> daoInterface, final String methodName) {
        if (!required.isAssignableFrom(daoInterface) && !required.isAssignableFrom(java.lang.reflect.Proxy.class)) {
            throw new IllegalArgumentException("Handler " + name + " requires a " + required.getName() + " proxy and cannot handle " + methodName);
        }
    }

    // A factory's anonymous implementation may expose only Handler<T>. Its field can still declare
    // Handler<SpecificDao>. Only resolve that declaration if a method actually selects the field.
    private record LocalHandler(Jdbc.Handler<?> callback, Supplier<Class<?>> declaredProxyType) {
    }

    // actsAfterInvoke: whether the handler's afterInvoke can do anything (fail or replace the result).
    private record MethodHandler(Jdbc.Handler<DaoBase<?, ?>> callback, boolean externalOnly, boolean actsAfterInvoke) {
        static MethodHandler bind(final Jdbc.Handler<?> handler, final Class<?> daoInterface, final String methodName, final boolean externalOnly) {
            if (handler == null) {
                throw new IllegalArgumentException("No handler found/registered with qualifier or type in class/method: " + methodName);
            }

            checkHandlerProxyType(handler.getClass().getName(), handlerProxyTypes.get(handler.getClass()), daoInterface, methodName);

            // The binding never leaves this DAO's method invoker. Its proxy implements daoInterface.
            @SuppressWarnings("unchecked")
            final Jdbc.Handler<DaoBase<?, ?>> callback = (Jdbc.Handler<DaoBase<?, ?>>) handler;
            return new MethodHandler(callback, externalOnly, overridesAfterInvoke(handler.getClass()));
        }

        // A handler that keeps the interface's empty afterInvoke (one built by HandlerFactory.createForBeforeInvoke,
        // for example) cannot fail or replace a result after the call. Any other declaration counts, including
        // one a dynamic proxy or a subclass generated by a container declares.
        static boolean overridesAfterInvoke(final Class<?> handlerClass) {
            for (final Method candidate : handlerClass.getMethods()) {
                if ("afterInvoke".equals(candidate.getName()) && candidate.getParameterCount() == 4 && candidate.getDeclaringClass() != Jdbc.Handler.class) {
                    return true;
                }
            }
            return false;
        }

        static MethodHandler resolve(final Handler annotation, final Map<String, LocalHandler> localHandlers, final Class<?> daoInterface,
                final String methodName) {
            final String qualifier = annotation.qualifier();
            final Jdbc.Handler<?> handler;

            if (Strings.isEmpty(qualifier)) {
                handler = HandlerFactory.getOrCreate(annotation.impl());
            } else {
                // A Spring lookup can create a prototype, so consult DAO-local fields first.
                final LocalHandler local = localHandlers.get(qualifier);

                if (local == null) {
                    handler = HandlerFactory.get(qualifier);
                } else {
                    checkHandlerProxyType(qualifier, local.declaredProxyType.get(), daoInterface, methodName);
                    handler = local.callback;
                }
            }

            return bind(handler, daoInterface, methodName, annotation.externalCallsOnly());
        }
    }

    /**
     * Invokes the applicable handlers in declaration order and unwinds completed calls in reverse order.
     * The same handlers are skipped on both passes of a nested invocation, so only the position where
     * the forward pass ended is needed even when external-only handlers are interleaved.
     */
    @SuppressWarnings("rawtypes")
    private static Throwables.BiFunction<DaoBase, Object[], ?, Throwable> withHandlers(final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> call,
            final List<MethodHandler> handlers, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature, final String methodName,
            final Logger daoLogger, final ResultShape resultKind) {
        final boolean externalOnly = N.allMatch(handlers, MethodHandler::externalOnly);
        // Whether a handler running for an external (or a nested) call can fail or replace the result afterwards.
        final boolean externalAfterInvoke = N.anyMatch(handlers, MethodHandler::actsAfterInvoke);
        final boolean nestedAfterInvoke = N.anyMatch(handlers, handler -> handler.actsAfterInvoke && !handler.externalOnly);
        return (proxy, args) -> {
            final boolean nested = Boolean.TRUE.equals(isInDaoMethod_TL.get());

            if (nested && externalOnly) {
                // No handler will see this result. Leave even large projections untouched.
                return call.apply(proxy, args);
            }
            if (!nested) {
                isInDaoMethod_TL.set(true);
            }

            try {
                int next = 0;
                Object result = null;
                Object pending = null;
                boolean scanOnFailure = false;
                Throwable failure = null;
                Throwable afterFailure = null;

                try {
                    for (; next < handlers.size(); next++) {
                        final MethodHandler handler = handlers.get(next);

                        if (!nested || !handler.externalOnly) {
                            handler.callback.beforeInvoke(proxy, args, signature);
                        }
                    }

                    result = call.apply(proxy, args);
                    // afterInvoke can change both the arguments and the returned cells. Retain the
                    // original handles so rejection never frees a replacement supplied by a handler.
                    pending = pendingResource(result, args, resultKind);
                    // WHY only if an afterInvoke runs: every successful call scanned each cell of its rows
                    // to record handles that only a failing afterInvoke releases. Without one, nothing
                    // replaces a cell, so the rare failure left (an Error) can still scan the result itself.
                    if (pending instanceof final CapturedHandles handles) {
                        if (nested ? nestedAfterInvoke : externalAfterInvoke) {
                            handles.capture(result, resultKind);
                        } else {
                            scanOnFailure = true;
                        }
                    }
                } catch (final Throwable t) {
                    failure = next < handlers.size() ? logHandlerFailure(daoLogger, methodName, next, "beforeInvoke", t) : t;
                }

                for (int i = next - 1; i >= 0; i--) {
                    final MethodHandler handler = handlers.get(i);

                    if (nested && handler.externalOnly) {
                        continue;
                    }

                    try {
                        handler.callback.afterInvoke(result, proxy, args, signature);
                    } catch (final Throwable t) {
                        // Adding the invocation's own failure here could form a suppression cycle.
                        if (t != failure) {
                            afterFailure = keepPrimaryFailure(afterFailure, logHandlerFailure(daoLogger, methodName, i, "afterInvoke", t));
                        }
                    }
                }

                if (afterFailure != null) {
                    failure = keepPrimaryFailure(failure, afterFailure);
                }

                if (failure != null) {
                    throw scanOnFailure ? closeUndeliveredResult(result, args, resultKind, failure) : closeUndeliveredResource(pending, failure);
                }

                return result;
            } finally {
                if (!nested) {
                    isInDaoMethod_TL.remove();
                }
            }
        };
    }

    private static Throwable logHandlerFailure(final Logger daoLogger, final String methodName, final int index, final String phase, final Throwable failure) {
        try {
            if (daoLogger.isWarnEnabled()) {
                daoLogger.warn(failure, "Dao handler {} failed(method={}, handlerIndex={})", phase, methodName, index);
            }
        } catch (final Throwable loggingFailure) { // A failing appender must not prevent the other handlers from unwinding.
            return keepPrimaryFailure(failure, loggingFailure);
        }

        return failure;
    }

    private static Object pendingResource(final Object result, final Object[] args, final ResultShape resultKind) {
        final Object value = unwrapHolder(result);
        final Jdbc.OutParamResult outputs = procedureOutputs(value);
        if (resultKind.hasRows() && (value instanceof Dataset || value instanceof Collection<?> || value instanceof Map<?, ?> || value instanceof Object[]
                || value instanceof Tuple2<?, ?> && outputs != null)) {
            return new CapturedHandles(args);
        }

        if (resultKind != ResultShape.OTHER && JdbcUtil.isResultHandle(value)) {
            return isBoundHandle(value, args) ? null : value;
        }
        if (outputs == null && (!(value instanceof AutoCloseable) || !isSingleUseResultType(value.getClass()))) {
            return null;
        }

        if (args != null) {
            for (final Object arg : args) {
                final Object input = unwrapHolder(arg);
                if (outputs != null ? procedureOutputs(input) == outputs : input == value) {
                    return null; // A default method returned a resource still owned by the caller.
                }
            }
        }
        return outputs == null ? value : new CapturedHandles(args);
    }

    // A driver may return the very same handle it was given. Observe bindings instead
    // of calling bean getters twice or inspecting a mutable input after the call.
    static final class BoundInputs {
        // Use the existing argument array as the invocation token. Scalar queries
        // never need a BoundInputs object or its identity map.
        private static final ThreadLocal<Object> CURRENT = new ThreadLocal<>();
        private final Object[] args;
        private final java.util.IdentityHashMap<Object, Boolean> handles;
        private AbstractQuery<?, ?> streamSource;

        private BoundInputs(final Object[] args, final java.util.IdentityHashMap<Object, Boolean> handles) {
            this.args = args;
            this.handles = handles;
        }

        static boolean isFor(final Object[] args) {
            final Object current = CURRENT.get();
            return args != null && (current == args || current instanceof final BoundInputs inputs && inputs.args == args);
        }

        static boolean isCurrentInput(final Object value) {
            return CURRENT.get() instanceof final BoundInputs inputs && inputs.handles.containsKey(value);
        }

        static void markStreamSource(final Object[] args, final AbstractQuery<?, ?> source) {
            // Both a zero-argument proxy call and a detached stream have null arguments.
            // This is never evidence that they belong to the same invocation.
            if (args != null && CURRENT.get() instanceof final BoundInputs inputs && inputs.args == args) {
                inputs.streamSource = source;
            }
        }

        // A driver callback can create an unrelated stream on this same thread.
        // Only the query that bound the handles can pass them to its lazy reader.
        static BoundInputs forStream(final AbstractQuery<?, ?> source) {
            if (source != null && CURRENT.get() instanceof final BoundInputs inputs && inputs.streamSource == source) {
                // Do not retain the argument array, beans or query in the deferred scope.
                return new BoundInputs(null, inputs.handles);
            }
            return null;
        }

        static Object enter(final Object token) {
            final Object previous = CURRENT.get();
            if (previous != token) {
                CURRENT.set(token);
            }
            return previous;
        }

        static void restore(final Object previous) {
            // At top level the null value retains no arguments and lets the thread
            // reuse its ThreadLocal entry on the next query.
            CURRENT.set(previous);
        }

        static void observe(final Object arg) {
            final Object input = unwrapHolder(arg);
            if (JdbcUtil.isResultHandle(input)) {
                final Object current = CURRENT.get();
                if (current instanceof final BoundInputs inputs) {
                    inputs.handles.put(input, Boolean.TRUE);
                } else if (current instanceof final Object[] args) {
                    final BoundInputs inputs = new BoundInputs(args, new java.util.IdentityHashMap<>(2));
                    inputs.handles.put(input, Boolean.TRUE);
                    CURRENT.set(inputs);
                }
            }
        }
    }

    private static <P, R> Throwables.BiFunction<P, Object[], R, Throwable> withBoundInputs(final Throwables.BiFunction<P, Object[], R, Throwable> call) {
        return (proxy, args) -> {
            final Object previous = BoundInputs.enter(args);
            try {
                return call.apply(proxy, args);
            } finally {
                BoundInputs.restore(previous);
            }
        };
    }

    private static boolean isBoundHandle(final Object handle, final Object[] args) {
        if (BoundInputs.isFor(args)) {
            return BoundInputs.isCurrentInput(handle);
        }
        // A default method can return an argument without binding a statement.
        if (args != null) {
            for (final Object arg : args) {
                if (unwrapHolder(arg) == handle) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class CapturedHandles implements Predicate<Object> {
        private final Object[] args;
        private List<Object> values;
        private Throwable scanFailure;

        CapturedHandles(final Object[] args) {
            this.args = args;
        }

        void capture(final Object result, final ResultShape kind) throws Throwable {
            final Object value = unwrapHolder(result);
            // OUT cursors are mutable datasets even though the map of OUT values is immutable.
            final Jdbc.OutParamResult outputs = procedureOutputs(value);
            if (outputs != null) {
                for (final Object output : outputs.getOutParamValues().values()) {
                    if (output instanceof Dataset) {
                        visitQueryCells(output, ResultShape.CELLS, this);
                    } else {
                        test(output);
                    }
                }
            }
            if (kind.hasRows() && value != outputs) {
                visitQueryCells(value instanceof final Tuple2<?, ?> pair ? pair._1 : value, kind, this);
            }
            if (scanFailure != null) {
                throw scanFailure;
            }
        }

        // Recover the failing row or outer collection before handlers can replace its cells.
        // Retain references already captured and apply the same input checks on retry.
        void recover(final Object value, final ResultShape kind, final Throwable failure) {
            recordFailure(failure);
            try {
                if (!JdbcUtil.recoverRowCells(value, kind, this::test, row -> visitQueryCells(row, kind.elementShape(), this), this::recordFailure)) {
                    visitContents(value, kind, this);
                }
            } catch (final Throwable retryFailure) { // NOSONAR
                recordFailure(retryFailure);
            }
        }

        private void recordFailure(final Throwable failure) {
            scanFailure = keepPrimaryFailure(scanFailure, failure);
            if (scanFailure instanceof final VirtualMachineError fatal) {
                throw fatal;
            }
        }

        @Override
        public boolean test(final Object cell) {
            if (!JdbcUtil.isResultHandle(cell) || isBoundHandle(cell, args)) {
                return false;
            }
            if (values == null) {
                values = new ArrayList<>(2);
            }
            values.add(cell);
            return false; // Keep visiting after each match.
        }

        void release(final Throwable failure) {
            if (values != null) {
                JdbcUtil.releaseUndeliveredOutputs(values, failure);
            }
        }
    }

    private static Throwable closeUndeliveredResult(final Object result, final Object[] args, final ResultShape resultKind, final Throwable failure) {
        final Object pending = pendingResource(result, args, resultKind);
        if (pending instanceof final CapturedHandles handles) {
            try {
                handles.capture(result, resultKind);
            } catch (final Throwable scanFailure) { // NOSONAR
                return closeUndeliveredResource(pending, keepPrimaryFailure(failure, scanFailure));
            }
        }
        return closeUndeliveredResource(pending, failure);
    }

    private static Throwable closeUndeliveredResource(final Object pending, final Throwable failure) {
        // A query can finish successfully before a handler, transaction or cache callback fails.
        if (pending instanceof final CapturedHandles captured) {
            captured.release(failure);
        } else if (JdbcUtil.isResultHandle(pending)) {
            JdbcUtil.releaseUndeliveredHandle(pending, failure);
        } else if (pending instanceof final AutoCloseable resource) {
            try {
                resource.close();
            } catch (final Throwable closeFailure) { // NOSONAR
                return keepPrimaryFailure(failure, closeFailure);
            }
        }
        return failure;
    }

    /**
     * Applies the transaction and logging annotations and closes a live result if either fails. A
     * {@code MANDATORY} method can return a query before the nested commit fails while restoring the
     * outer isolation level. Until cleanup succeeds the caller has no way to close that query.
     */
    @SuppressWarnings("rawtypes")
    private static Throwables.BiFunction<DaoBase, Object[], ?, Throwable> withInvocationScope(final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body,
            final Transactional transaction, final SqlLogEnabled sqlLog, final PerfLog perfLog, final Logger daoLogger, final String methodName,
            final String fullMethodName, final boolean dataSourceOverridden, final ResultShape resultKind) {
        final Propagation propagation = transaction == null ? Propagation.SUPPORTS : transaction.propagation();
        final boolean logging = sqlLog != null || perfLog != null;

        if (propagation == Propagation.SUPPORTS && !logging) {
            return body;
        }

        final boolean opensTransaction = propagation == Propagation.REQUIRED || propagation == Propagation.MANDATORY || propagation == Propagation.REQUIRES_NEW;
        // Annotations belong to the method. Keep their immutable settings in the invoker and
        // save only the previous values on the stack, including during nested DAO calls.
        final SqlLogConfig scopedSql = sqlLog == null ? null : new SqlLogConfig(sqlLog.value(), sqlLog.maxSqlLogLength());
        final SqlLogConfig scopedPerf = perfLog == null ? null : new SqlLogConfig(perfLog.sqlPerfLogThresholdMillis(), perfLog.maxSqlLogLength());
        final long methodThreshold = perfLog == null ? -1 : perfLog.daoMethodPerfLogThresholdMillis();

        final Throwables.TriFunction<DaoBase, Object[], javax.sql.DataSource, Object, Throwable> invoke = (proxy, args, source) -> {
            final SqlLogConfig previousSql = scopedSql == null ? null : JdbcUtil.sqlLogConfig();
            final SqlLogConfig previousPerf = scopedPerf == null ? null : JdbcUtil.sqlPerfLogConfig();
            final long startTimeNanos = methodThreshold < 0 ? -1 : System.nanoTime();
            SqlTransaction tran = null;
            Object result = null;
            Throwable failure = null;

            try {
                if (scopedSql != null) {
                    JdbcUtil.setSqlLogConfig(scopedSql, true);
                }
                if (scopedPerf != null) {
                    JdbcUtil.setSqlLogConfig(scopedPerf, true);
                }

                if (opensTransaction) {
                    tran = JdbcUtil.beginTransaction(source, transaction.isolationLevel());
                }

                // WHY: pin the DataSource already resolved by withInvocationScope for transaction
                // begin/verify/suspend so a dynamically routed dataSource() cannot switch targets
                // inside the method body.
                result = withPinnedDataSourceIfPresent(proxy, dataSourceOverridden ? source : null, () -> body.apply(proxy, args));

                if (tran != null) {
                    tran.commit();
                }
            } catch (final Throwable e) { //NOSONAR - propagate after all cleanup
                failure = e;
            } finally {
                // Complete the transaction before timing the invocation and restoring the caller's settings.
                if (tran != null) {
                    try {
                        JdbcUtil.rollbackAfterTransactionCommand(tran, failure);
                    } catch (final Throwable e) { //NOSONAR
                        failure = e;
                    }
                }

                if (methodThreshold >= 0) {
                    failure = logDaoMethodPerf(daoLogger, methodName, methodThreshold, startTimeNanos, failure);
                }
                if (logging) {
                    failure = restoreSqlLogSettings(previousSql, previousPerf, failure);
                }
            }

            if (failure != null) {
                throw closeUndeliveredResult(result, args, resultKind, failure);
            }

            return result;
        };

        return switch (propagation) {
            case SUPPORTS -> (proxy, args) -> invoke.apply(proxy, args, null);
            case REQUIRED -> (proxy, args) -> invoke.apply(proxy, args, proxy.dataSource());
            case MANDATORY -> (proxy, args) -> {
                final javax.sql.DataSource source = proxy.dataSource();

                if (!JdbcUtil.isInTransaction(source)) {
                    throw new IllegalStateException(
                            "The method: " + fullMethodName + " with @Transactional(propagation = " + propagation + ") must be called in a transaction.");
                }

                return invoke.apply(proxy, args, source);
            };
            case REQUIRES_NEW -> (proxy, args) -> {
                final javax.sql.DataSource source = proxy.dataSource();
                return JdbcUtil.callOutsideTransaction(source, () -> invoke.apply(proxy, args, source));
            };
            case NOT_SUPPORTED, NEVER -> (proxy, args) -> {
                final javax.sql.DataSource source = proxy.dataSource();

                if (propagation == Propagation.NEVER && JdbcUtil.isInTransaction(source)) {
                    throw new IllegalStateException(
                            "The method: " + fullMethodName + " with @Transactional(propagation = " + propagation + ") can't be called in a transaction.");
                }

                return JdbcUtil.callOutsideTransaction(source, () -> invoke.apply(proxy, args, source));
            };
        };
    }

    /** Attempt both restores, even after a failed apply, transaction or performance log. */
    private static Throwable restoreSqlLogSettings(final SqlLogConfig previousSql, final SqlLogConfig previousPerf, final Throwable failure) {
        Throwable restoreFailure = null;

        if (previousPerf != null) {
            try {
                JdbcUtil.setSqlLogConfig(previousPerf, true);
            } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception
                // Both restores can rethrow the method's own exception. Including it in this
                // group can make it suppress itself indirectly when the other restore fails.
                if (e != failure) {
                    restoreFailure = e;
                }
            }
        }

        if (previousSql != null) {
            try {
                JdbcUtil.setSqlLogConfig(previousSql, true);
            } catch (final Throwable e) { // NOSONAR
                if (e != failure) {
                    restoreFailure = keepPrimaryFailure(restoreFailure, e);
                }
            }
        }

        return restoreFailure == null ? failure : keepPrimaryFailure(failure, restoreFailure);
    }

    /**
     * Resolves the table name used for generated CRUD SQL: the explicit {@code targetTableName} when non-empty,
     * otherwise the entity's declared table name, otherwise the entity class's simple name converted with
     * {@code namingPolicy}.
     *
     * @param entityClass the entity class whose simple name is converted when no explicit or declared table name exists
     * @param entityInfo the entity's bean metadata
     * @param namingPolicy the naming policy used to derive the table name from the class name
     * @param targetTableName the explicit table name override, or {@code null}/empty
     * @return the table name to use
     */
    private static String getTableName(final Class<?> entityClass, final BeanInfo entityInfo, final NamingPolicy namingPolicy, final String targetTableName) {
        if (Strings.isNotEmpty(targetTableName)) {
            return targetTableName;
        }

        return entityInfo.tableName.orElseGet(() -> namingPolicy.convert(ClassUtil.getSimpleClassName(entityClass)));
    }

    /** Resolve the built-in reader once when building the proxy. Condition and ID lookups use the same JDBC conversion. */
    private static Throwables.Function<AbstractQuery<?, ?>, Object, SQLException> scalarReader(final String methodName) {
        return switch (methodName) {
            case "queryForBoolean" -> AbstractQuery::queryForBoolean;
            case "queryForChar" -> AbstractQuery::queryForChar;
            case "queryForByte" -> AbstractQuery::queryForByte;
            case "queryForShort" -> AbstractQuery::queryForShort;
            case "queryForInt" -> AbstractQuery::queryForInt;
            case "queryForLong" -> AbstractQuery::queryForLong;
            case "queryForFloat" -> AbstractQuery::queryForFloat;
            case "queryForDouble" -> AbstractQuery::queryForDouble;
            case "queryForString" -> AbstractQuery::queryForString;
            case "queryForDate" -> AbstractQuery::queryForDate;
            case "queryForTime" -> AbstractQuery::queryForTime;
            case "queryForTimestamp" -> AbstractQuery::queryForTimestamp;
            case "queryForBytes" -> AbstractQuery::queryForBytes;
            default -> null;
        };
    }

    /** All page queries take a condition, size and cursor setter, optionally with a projection and an extractor. */
    private static boolean isPaginationSignature(final Class<?>[] parameterTypes) {
        if (parameterTypes.length < 3 || parameterTypes.length > 5) {
            return false;
        }

        final int start = parameterTypes[0] == Collection.class ? 1 : 0;
        final int count = parameterTypes.length - start;
        if (count != 3
                && !(count == 4 && (parameterTypes[start + 3] == Jdbc.ResultExtractor.class || parameterTypes[start + 3] == Jdbc.BiResultExtractor.class))) {
            return false;
        }

        return parameterTypes[start] == Condition.class && parameterTypes[start + 1] == int.class && parameterTypes[start + 2] == Jdbc.BiParametersSetter.class;
    }

    /** Shared lazy execution for all generated DAO stream overloads. */
    private record DaoStreams(boolean routed, QueryLimits limits, BiFunction<Collection<String>, Condition, SP> select) {
        <T> Stream<T> stream(final DaoBase<?, ?> proxy, final Collection<String> names, final Condition cond,
                final Throwables.Function<PreparedQuery, Stream<T>, SQLException> open) {
            final javax.sql.DataSource pinned = routed ? DaoUtil.pinnedDataSource(proxy) : null;
            final StatementExpressions expressions = new StatementExpressions(limits, limits.syntax() == null ? null : proxy, null);
            final Collection<String> columns = expressions.projection(names);
            // Columns that need no dialect are rendered unchanged by the deferred query as well.
            final boolean fixedColumns = !expressions.deferred;
            final Condition adjusted = expressions.adapt(cond);
            if (expressions.deferred) {
                // Resolving an ambiguous comment can open a metadata connection. Defer that work
                // too, but freeze the requested columns before the caller can change the collection.
                final List<String> projection = N.isEmpty(columns) ? null : new ArrayList<>(columns);
                if (projection != null && fixedColumns) {
                    // Previously a projection the builder rejects, such as a self-referencing sub-entity, failed only
                    // on the first read when the condition alone needed the dialect. Report it now, without reading
                    // the condition. A column that itself needs the dialect can only be checked once it is known.
                    select.apply(projection, Criteria.builder().build());
                }
                return onDemand(() -> {
                    final Holder<javax.sql.DataSource> route = routed ? Holder.of(pinned) : null;
                    final StatementExpressions resolved = new StatementExpressions(limits, proxy, route);
                    final SP sp = select.apply(resolved.projection(projection), resolved.adapt(adjusted));
                    return openStream(proxy, sp, route == null ? null : route.value(), open);
                });
            }

            final SP sp = select.apply(columns, adjusted);
            return onDemand(() -> openStream(proxy, sp, pinned, open));
        }

        private static <T> Stream<T> onDemand(final Supplier<Stream<T>> open) {
            // flatMap closes the JDBC stream at EOF, before appendIfEmpty can borrow the
            // same connection for a fallback. Stream.defer waits for the outer pipeline to close.
            return Stream.of(open).flatMap(Supplier::get);
        }

        private static <T> Stream<T> openStream(final DaoBase<?, ?> proxy, final SP sp, final javax.sql.DataSource route,
                final Throwables.Function<PreparedQuery, Stream<T>, SQLException> open) {
            try {
                final PreparedQuery query = route == null ? proxy.prepareQuery(sp.query())
                        : withPinnedDataSourceIfPresent(proxy, route, () -> proxy.prepareQuery(sp.query()));
                return open.apply(query.configureForStream().settParameters(sp.parameters(), collParamsSetter));
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        }
    }

    /** Connects the page extractor to its matching cursor setter after proxy dispatch has erased the page type. */
    private static <R> Stream<R> queryDaoPages(final DaoBase<?, ?> proxy, final SP sp, final int pageSize, final Jdbc.BiParametersSetter<?, ?> setter,
            final Throwables.Function<AbstractQuery<?, ?>, R, SQLException> execute, final Holder<javax.sql.DataSource> route) {
        // Every paginate overload accepts a cursor for the extractor's result type or a supertype. Only the first
        // page's null and this invocation's extracted pages are ever passed to that cursor.
        @SuppressWarnings("unchecked")
        final Jdbc.BiParametersSetter<? super PreparedQuery, ? super R> cursor = (Jdbc.BiParametersSetter<? super PreparedQuery, ? super R>) setter;

        // Reuse any transaction or metadata route, otherwise select one lazily on the first page.
        // Reapply it just during preparation, including for the terminating empty page.
        final Throwables.Supplier<PreparedQuery, SQLException> prepare = route == null ? () -> proxy.prepareQuery(sp.query()) : () -> {
            if (route.value() == null) {
                route.setValue(N.checkArgNotNull(proxy.dataSource(), cs.ds));
            }
            return withPinnedDataSourceIfPresent(proxy, route.value(), () -> proxy.prepareQuery(sp.query()));
        };

        // The shared loop already requests the page size. An intermediate large-result hint can fail
        // on a driver that accepts the smaller page. Keep the forward direction visible to the setter.
        // queryPages releases prepare and its route on exhaustion, failure or close.
        return JdbcUtil.queryPages(prepare, pageSize, (q, previous) -> {
            final PreparedQuery pageQuery = (PreparedQuery) q;
            pageQuery.configureDefaultFetchDirection();
            pageQuery.settParameters(sp.parameters(), collParamsSetter);
            cursor.accept(pageQuery, previous);
        }, execute);
    }

    /** Validates the outer ordering and returns any literal row limit for the page-size check. */
    private static RowClauses checkCondForPaginate(final DaoBase<?, ?> proxy, final Condition cond, final QueryLimits limits,
            final Holder<javax.sql.DataSource> route) throws IllegalArgumentException {
        N.checkArgNotNull(cond, "Condition for \"paginate\" cannot be null");

        final boolean ordered = cond instanceof OrderBy || cond instanceof final Criteria criteria && criteria.orderBy() != null;
        final SqlExpression literal = literalPredicate(cond);
        final String sql = literal != null ? literal.literal() : ordered ? null : cond.toString();
        final RowClauses clauses = sql == null ? RowClauses.NONE : limits.scan(proxy, sql, route, LiteralContext.PREDICATE);
        // SQL Server requires a structured order to render OFFSET/FETCH. An ORDER BY buried in GROUP BY or HAVING
        // cannot be promoted safely and must never turn pagination into an unbounded query.
        if (!ordered && (!clauses.ordered() || limits.requiresOrderBy() && literal == null)) {
            throw new IllegalArgumentException("Condition for \"paginate\" must have \"orderBy\"");
        }

        return clauses;
    }

    private static PreparedQuery prepareUpdate(final DaoBase<?, ?> proxy, final String sql, final Holder<javax.sql.DataSource> route) throws SQLException {
        return route == null || route.value() == null ? proxy.prepareQuery(sql)
                : withPinnedDataSourceIfPresent(proxy, route.value(), () -> proxy.prepareQuery(sql));
    }

    private static Collection<String> checkPropNamesToUpdate(final Collection<String> propNamesToUpdate, final BeanInfo entityInfo,
            final NamingPolicy namingPolicy) throws IllegalArgumentException {
        final Collection<String> targets = canonicalPropNames(propNamesToUpdate, entityInfo, cs.propNamesToUpdate, true);
        if (targets.size() > 1 && N.anyMatch(targets, name -> name.indexOf('=') >= 0)) {
            // Raw assignments bypass the property binder. Compare their simple left-hand sides as
            // the builder renders them. For @Column("fname") firstName, a raw first_name can name
            // a separate column even though either spelling in a property list would bind fname.
            final Map<String, String> columns = QueryUtil.propToColumnNameMap(entityInfo.clazz, namingPolicy);
            final Set<String> assigned = HashSet.newHashSet(targets.size());
            for (final String target : targets) {
                final int equals = target.indexOf('=');
                final String name = equals < 0 ? target : target.substring(0, equals).strip();
                final String mapped = columns.get(name);
                final String column = mapped != null ? mapped : SqlIdentifierUtil.isSimpleSqlIdentifier(name) ? namingPolicy.convert(name) : null;
                if (column != null) {
                    // WHY: Unquoted SQL identifiers fold case (so "code" and "CODE" target the same column),
                    // whereas delimited/quoted identifiers preserve case and can name distinct columns.
                    final boolean quoted = column.length() >= 2 && ((column.charAt(0) == '"' && column.charAt(column.length() - 1) == '"')
                            || (column.charAt(0) == '`' && column.charAt(column.length() - 1) == '`')
                            || (column.charAt(0) == '[' && column.charAt(column.length() - 1) == ']'));
                    final String normalizedColumn = quoted ? column : column.toLowerCase(Locale.ROOT);
                    if (!assigned.add(normalizedColumn)) {
                        throw new IllegalArgumentException("Duplicate write target '" + column + "' in " + cs.propNamesToUpdate);
                    }
                }
            }
        }
        return targets;
    }

    private static Collection<String> checkPropNamesToInsert(final Collection<String> propNamesToInsert, final String argName, final BeanInfo entityInfo)
            throws IllegalArgumentException {
        N.checkArgNotEmpty(propNamesToInsert, argName);
        return canonicalPropNames(propNamesToInsert, entityInfo, argName, false);
    }

    /**
     * Resolves write targets once, in binding order, before a batch can start a transaction. Bean metadata recognizes
     * spelling variants and column aliases that the SQL builder only maps from the canonical property name. Resolving
     * them here also lets us reject two spellings of the same assignment before the driver sees a duplicate column.
     */
    private static Collection<String> canonicalPropNames(final Collection<String> names, final BeanInfo entityInfo, final String argName,
            final boolean update) {
        if (names.size() == 1) {
            return List.of(writeTarget(names.iterator().next(), entityInfo, argName, update));
        }

        final Set<String> result = LinkedHashSet.newLinkedHashSet(names.size());

        for (final String name : names) {
            final String resolved = writeTarget(name, entityInfo, argName, update);
            if (!result.add(resolved)) {
                throw new IllegalArgumentException("Duplicate write target '" + resolved + "' in " + argName);
            }
        }

        return result;
    }

    private static String writeTarget(final String name, final BeanInfo entityInfo, final String argName, final boolean update) {
        if (update && name != null && isRawSetExpression(name)) {
            return name;
        }

        if (!update && Strings.isBlank(name)) {
            throw new IllegalArgumentException("'" + argName + "' cannot contain a null or blank element");
        }

        // Long column aliases can be present only in the column map. Read and write must
        // agree on the property before applying the dialect's naming policy, and non-column properties
        // (@Transient, @JoinedBy) must be rejected up front rather than failing in the database.
        final PropInfo property = DaoUtil.selectedProperty(entityInfo, name);
        if (property == null) {
            throw new IllegalArgumentException("No property found with name: " + name + " in class: " + ClassUtil.getCanonicalClassName(entityInfo.clazz));
        }
        return checkMappedColumn(property, name, entityInfo).name;
    }

    private static PropInfo checkMappedColumn(final PropInfo property, final String name, final BeanInfo entityInfo) {
        if (property.isTransient || !MAPPED_COLUMNS.get(entityInfo.clazz).contains(property.name)) {
            throw new IllegalArgumentException("Property '" + name + "' is not a mapped column of " + entityInfo.clazz.getName());
        }
        return property;
    }

    /**
     * Maps an UPDATE key independently of the value. A raw SQL expression still writes to the mapped column.
     * Unknown names can refer to database columns that have no corresponding bean property. A key naming a property that
     * is no mapped column ({@code @Transient}, {@code @JoinedBy}) is rejected, as by {@code update(entity, propNamesToUpdate)}.
     */
    private static Map<String, Object> typedUpdateProps(final Map<?, ?> updateProps, final BeanInfo entityInfo, final StatementExpressions expressions) {
        final Map<String, Object> result = N.newLinkedHashMap(updateProps.size());

        for (final Map.Entry<?, ?> entry : updateProps.entrySet()) {
            final String key = N.checkArgNotBlank((String) entry.getKey(), cs.propName);
            final PropInfo found = DaoUtil.selectedProperty(entityInfo, key);
            // WHY: such a key was rendered as the property's naming-policy column, so the statement failed in the database
            // (aborting an enclosing PostgreSQL transaction) or, where a column of that name exists, wrote a column the
            // entity declares unmapped; update(entity, propNamesToUpdate) rejects the same name up front.
            final PropInfo property = found == null ? null : checkMappedColumn(found, key, entityInfo);
            final String target = property == null ? expressions.normalize(key, true) : property.name;

            // A null value is still an assignment. Check for the key before replacing anything.
            if (result.containsKey(target)) {
                throw new IllegalArgumentException("Duplicate write target '" + target + "' in updateProps");
            }

            final Object value = entry.getValue();
            if (value instanceof final Condition expression) {
                // A SET value can itself be SQL. Preserve the same comment boundaries as in WHERE,
                // without changing the caller's map or turning bound operands into SQL text.
                result.put(target, expressions.adapt(expression));
            } else {
                result.put(target, property == null ? value : DaoUtil.TypedParameter.of(value, property));
            }
        }

        return result;
    }

    /**
     * Returns whether an element of the property names to update is a raw SET assignment such as
     * {@code "score = score + 5"}, which the query builder's {@code set(Collection)} renders as is, without a placeholder:
     * it has an {@code '='} outside quoted text, parentheses and brackets. An {@code '='} inside a delimited name or an
     * array index (e.g. {@code notes['a=b']}) belongs to the assignment target, which gets a placeholder. The builder reads
     * quoted text by its dialect's rules; this check reads it both with and without backslash escapes and requires the
     * {@code '='} in both readings, so an element it reports as raw is raw for the builder too. Any other element must name a
     * property, so a disagreement surfaces as an "unknown property" error rather than a misbound statement.
     *
     * @param propName an element of the property names to update; not {@code null}
     * @return {@code true} if the element is a raw SET assignment
     */
    static boolean isRawSetExpression(final String propName) {
        return propName.indexOf('=') >= 0 && hasTopLevelEquals(propName, false) && hasTopLevelEquals(propName, true);
    }

    /**
     * Returns whether {@code expr} has an {@code '='} outside quoted text, parentheses and brackets, with
     * non-whitespace characters on both sides.
     *
     * @param expr the expression to scan
     * @param backslashEscapes whether a backslash escapes the next character in a string literal
     * @return {@code true} if such a non-degenerate {@code '='} occurs; {@code false} also if a quote is not closed
     *         or either side is blank
     */
    private static boolean hasTopLevelEquals(final String expr, final boolean backslashEscapes) {
        int depth = 0;

        for (int i = 0, len = expr.length(); i < len; i++) {
            final char ch = expr.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                // Backslashes escape only in string literals (MySQL), not in backtick-quoted names.
                final boolean escapes = backslashEscapes && ch != '`';
                int j = i + 1;
                boolean closed = false;

                while (j < len) {
                    final char c = expr.charAt(j++);

                    if (escapes && c == '\\' && j < len) {
                        j++;
                    } else if (c == ch) {
                        if (j < len && expr.charAt(j) == ch) {
                            j++; // a doubled delimiter stands for the character itself
                        } else {
                            closed = true;
                            break;
                        }
                    }
                }

                if (!closed) {
                    return false;
                }

                i = j - 1;
            } else if (ch == '(' || ch == '[') {
                depth++;
            } else if ((ch == ')' || ch == ']') && depth > 0) {
                depth--;
            } else if (ch == '=' && depth == 0) {
                // WHY: Require non-whitespace text on both sides of '=' so degenerate inputs like "=", "= 1", or "a ="
                // are not treated as valid raw SET assignments.
                return hasNonWhitespace(expr, 0, i) && hasNonWhitespace(expr, i + 1, len);
            }
        }

        return false;
    }

    private static boolean hasNonWhitespace(final String s, final int fromInclusive, final int toExclusive) {
        for (int idx = fromInclusive; idx < toExclusive; idx++) {
            if (!Character.isWhitespace(s.charAt(idx))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Puts back the IDs that an insert generated in the application ({@link DaoConfig#callGenerateIdForInsertIfIdNotSet()},
     * {@link DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()}) before it failed, when the failure leaves none of its rows:
     * before any statement executed, or when its own transaction was rolled back (a single statement that has executed is
     * covered by {@link #restoreGeneratedIdsUnlessExecuted(Runnable, ExecutionMark, Throwable)}). Its entities must not keep the
     * IDs of rows that don't exist. IDs read back from the database are only assigned once the insert succeeded, and a later
     * rollback of an enclosing transaction is handled by the action registered with it.
     *
     * <p>A failure of the restore is attached to {@code failure} as suppressed (see
     * {@link #keepPrimaryFailure(Throwable, Throwable)}), unless it is a {@link VirtualMachineError} and {@code failure} is
     * not: that error is thrown instead, with {@code failure} attached to it as suppressed.</p>
     *
     * @param generatedIdRestorer restores the ID values captured before the IDs were generated; {@code null} if none were generated
     * @param failure the failure of the insert, to which a failure of the restore is attached
     * @throws VirtualMachineError a {@code VirtualMachineError} of the restore, when {@code failure} is not one
     */
    private static void restoreGeneratedIds(final Runnable generatedIdRestorer, final Throwable failure) {
        if (generatedIdRestorer == null) {
            return;
        }

        try {
            generatedIdRestorer.run();
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            // WHY Throwable: an undeclared checked exception of an ID getter or setter replaced the insert's own failure.
            // WHY keepPrimaryFailure: a VirtualMachineError of an ID accessor was attached as suppressed to the insert's
            // ordinary failure, so a caller catching that went on after a StackOverflowError or OutOfMemoryError.
            if (keepPrimaryFailure(failure, e) instanceof final VirtualMachineError vmError && vmError != failure) {
                throw vmError;
            }
        }
    }

    /**
     * Begins (or joins) the transaction of a multi-row insert call, which may already have generated IDs in the application. If
     * that fails, no row was inserted, so the generated IDs are put back (see {@link #restoreGeneratedIds(Runnable, Throwable)})
     * before the failure propagates.
     *
     * @param ds the data source to begin the transaction on
     * @param generatedIdRestorer restores the ID values captured before the IDs were generated; {@code null} if none were generated
     * @return the transaction
     */
    private static SqlTransaction beginInsertTransaction(final javax.sql.DataSource ds, final Runnable generatedIdRestorer) {
        try {
            return JdbcUtil.beginTransaction(ds);
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            // WHY Throwable: an undeclared checked exception (of the data source) left the generated IDs on the entities.
            restoreGeneratedIds(generatedIdRestorer, e);
            throw e;
        }
    }

    /**
     * Returns a custom INSERT's generated key as the method's declared type.
     * JDBC's key type (or the DAO's ID type for its own table) can differ from the declared return type.
     *
     * @param key the generated key as read; may be {@code null}
     * @param declaredType the method's declared key type; {@code null} if it cannot be resolved (the key is returned as is)
     * @return the key as the declared type
     */
    private static Object convertGeneratedKey(final Object key, final Class<?> declaredType) {
        return declaredType == null || key == null || ClassUtil.wrap(declaredType).isInstance(key) ? key : N.convert(key, declaredType);
    }

    /**
     * Reads keys for one custom INSERT invocation. The DAO's extractor and default-ID test
     * apply only to its own table. Another table's scalar key must not be wrapped as the DAO's composite ID, read through
     * an unrelated property's database type, or passed to a predicate that expects the DAO's ID class.
     */
    private static final class CustomInsertKeys implements Jdbc.BiRowMapper<Object> {
        private final Jdbc.BiRowMapper<Object> entityExtractor;
        private final Predicate<Object> entityDefaultIdTester;
        private final Class<?> declaredType;
        private final boolean discardOtherTableKeys;
        private boolean entityTable = true;
        private ParsedSql insertSql;

        CustomInsertKeys(final Jdbc.BiRowMapper<Object> entityExtractor, final Predicate<Object> entityDefaultIdTester, final Class<?> declaredType,
                final boolean discardOtherTableKeys) {
            this.entityExtractor = entityExtractor;
            this.entityDefaultIdTester = entityDefaultIdTester;
            this.declaredType = declaredType == void.class || declaredType == Void.class ? null : declaredType;
            this.discardOtherTableKeys = discardOtherTableKeys;
        }

        @Override
        public Object apply(final ResultSet rs, final List<String> columnLabels) throws SQLException {
            // Convert while reading the keys, before a multi-row batch's transaction commits.
            if (entityTable) {
                return entityExtractor.apply(rs, columnLabels);
            } else if (discardOtherTableKeys) {
                return null;
            }
            // Without a resolved primary key, RETURN_GENERATED_KEYS can expose several unrelated defaults. Converting
            // the first one can silently turn a timestamp into an ID; require the caller to choose columns explicitly.
            if (columnLabels.size() != 1) {
                throw new SQLException("Ambiguous generated-key columns for a custom INSERT into another table: " + columnLabels
                        + ". Use a query with explicit generated-key columns.");
            }
            return convertGeneratedKey(JdbcUtil.getColumnValue(rs, 1), declaredType);
        }

        boolean isDefault(final Object key) {
            return entityTable ? entityDefaultIdTester.test(key) : JdbcUtil.isDefaultIdPropValue(key);
        }

        /** Finish the whole batch before commit, including conversion of keys extracted using the DAO's ID type. */
        List<Object> finishBatch(final List<Object> ids, final boolean entityBatch) {
            if (JdbcUtil.isAllNullIds(ids, this::isDefault)) {
                return new ArrayList<>();
            }

            if (entityTable && !entityBatch && declaredType != null) {
                // These are private result lists. A failed conversion must still roll back every chunk.
                ids.replaceAll(key -> convertGeneratedKey(key, declaredType));
            }
            return ids;
        }
    }

    /** Resolve the element declared by Collection, including when a subclass fixes or wraps it. */
    private static Type batchRowType(final Type argument, final Map<TypeVariable<?>, Type> daoBindings) {
        Type rows = resolveBoundType(argument, daoBindings);
        // A method variable is absent from the DAO bindings, but its upper bound can still
        // declare the row type. Erasing R extends List<Part> would let a null entity reach JDBC.
        for (int depth = 0; rows instanceof final TypeVariable<?> variable && depth < 32; depth++) {
            rows = resolveBoundType(variable.getBounds()[0], daoBindings);
        }
        if (rows instanceof final ParameterizedType parameterized) {
            final Type raw = parameterized.getRawType();
            if (raw == Collection.class || raw == List.class || raw == Set.class) {
                return parameterized.getActualTypeArguments()[0];
            }
        } else if (!(rows instanceof final Class<?> cls) || cls.getTypeParameters().length != 0) {
            return null; // Raw or unresolved declaration. Classify by the rows at execution.
        }

        // The K of Parts<K> extends ArrayList<Part> describes no row. Conversely, the T of
        // Columns<T> extends ArrayList<T[]> describes just one column of each array row.
        final Map<TypeVariable<?>, Type> inherited = collectDaoTypeBindings(rows);
        return resolveBoundTypeDeeply(inherited.get(Collection.class.getTypeParameters()[0]), inherited);
    }

    /**
     * Resolves an INSERT argument or batch row to its runtime class. Parameterized types use their raw class,
     * and generic arrays use the array class of their resolved component. A type variable uses its binding at
     * any level, falling back to its first bound as in Java erasure. A wildcard uses its single upper bound,
     * or {@code null} for multiple upper bounds. An unbounded variable or wildcard resolves to {@code Object}.
     *
     * @param type the declared type
     * @param bindings type-variable bindings accumulated across the DAO interface hierarchy
     * @return the class, or {@code null} if it cannot be resolved
     */
    private static Class<?> classOf(final Type type, final Map<TypeVariable<?>, Type> bindings) {
        return classOf(type, bindings, 0);
    }

    private static Class<?> classOf(final Type type, final Map<TypeVariable<?>, Type> bindings, final int depth) {
        // WHY the bindings at every level: the bound of a wildcard (Collection<? extends T>) or of a method type variable
        // (<E extends T>) may be a type variable of a parameterized DAO super-interface; its declared bound (Object) made a
        // batch of such rows bound to the DAO entity unrecognised as an entity batch, so its null rows were inserted.
        final Type resolvedType = resolveBoundType(type, bindings);

        if (resolvedType instanceof final Class<?> cls) {
            return cls;
        } else if (resolvedType instanceof final ParameterizedType pt) {
            return pt.getRawType() instanceof final Class<?> rawCls ? rawCls : null;
        } else if (depth > 32) {
            // Cyclic bindings: stop at a depth no declared type reaches.
            return null;
        } else if (resolvedType instanceof final GenericArrayType array) {
            // Even when T is a method type variable, a row declared T[] cannot receive a
            // generated ID. Treating it as unknown requested keys for void batch INSERTs.
            final Class<?> component = classOf(array.getGenericComponentType(), bindings, depth + 1);
            return component == null ? null : component.arrayType();
        } else if (resolvedType instanceof final WildcardType wt) {
            final Type[] upperBounds = wt.getUpperBounds();

            return upperBounds.length == 1 ? classOf(upperBounds[0], bindings, depth + 1) : null;
        } else if (resolvedType instanceof final TypeVariable<?> tv) {
            final Type[] bounds = tv.getBounds();

            // WHY > 0 (not == 1): in Java a TypeVariable's erasure is always its first bound even when multiply-bounded.
            return bounds.length > 0 ? classOf(bounds[0], bindings, depth + 1) : null;
        }

        return null;
    }

    /**
     * Validates the entire batch before a generated key can be written back. With a wildcard or raw
     * collection, a map and an entity can both bind the SQL in separate chunks. Classifying by the first
     * row either skipped the entity's ID or tried to set a map's ID after the transaction had committed.
     * A null row remains valid for a non-entity batch if the statement can bind it.
     */
    private static boolean isEntityInsertBatch(final Collection<?> rows, final Class<?> entityClass, final boolean entitiesByDeclaration) {
        boolean hasEntities = entitiesByDeclaration;
        boolean hasOtherRows = false;

        for (final Object row : rows) {
            if (entityClass.isInstance(row)) {
                hasEntities = true;
            } else {
                hasOtherRows = true;
            }

            if (hasEntities && hasOtherRows) {
                throw new IllegalArgumentException("Every row of an entity INSERT batch must be a non-null " + entityClass.getName());
            }
        }

        return hasEntities;
    }

    /**
     * Puts back the IDs generated in the application for a single-statement insert that failed, unless the statement's
     * execution returned (reading the generated keys may still fail afterwards): with auto-commit the row, holding the
     * generated ID, may then already be committed, and inside an enclosing transaction its rollback puts the IDs back. A
     * failure thrown by the execution itself counts as not executed. A statement that runs in the call's own transaction
     * needs no such check: that transaction is rolled back.
     *
     * @param generatedIdRestorer restores the ID values captured before the IDs were generated; {@code null} if none were generated
     * @param executionMark marked once the statement's execution returned; {@code null} if no IDs were generated
     * @param failure the failure of the insert, to which a failure of the restore is attached
     */
    private static void restoreGeneratedIdsUnlessExecuted(final Runnable generatedIdRestorer, final ExecutionMark executionMark, final Throwable failure) {
        if (executionMark != null && !executionMark.executed) {
            restoreGeneratedIds(generatedIdRestorer, failure);
        }
    }

    /**
     * Marks that the execution of an insert statement returned (reading its generated keys may still fail afterwards); see
     * {@link #restoreGeneratedIdsUnlessExecuted(Runnable, ExecutionMark, Throwable)}.
     */
    private static final class ExecutionMark implements Runnable {
        private boolean executed;

        @Override
        public void run() {
            executed = true;
        }
    }

    private static final BiFunction<Annotation, Object, String> FRAGMENT_PARAM_MAPPER = (anno, param) -> N.stringOf(param);
    private static final BiFunction<Annotation, Object, String> SQL_FRAGMENT_LIST_PARAM_MAPPER = (anno, param) -> {
        if (param == null) {
            return "";
        }

        // Append verbatim, preserving quoted identifiers and avoiding a temporary list of rendered elements.
        final StringBuilder result = new StringBuilder();

        if (param instanceof final Collection<?> values) {
            String delimiter = "";

            for (final Object value : values) {
                result.append(delimiter).append(N.stringOf(value));
                delimiter = SK.COMMA_SPACE;
            }
        } else {
            for (int i = 0, len = Array.getLength(param); i < len; i++) {
                if (i > 0) {
                    result.append(SK.COMMA_SPACE);
                }

                result.append(N.stringOf(Array.get(param, i)));
            }
        }

        return result.toString();
    };

    private static final BiFunction<Annotation, Object, String> BIND_LIST_PARAM_MAPPER = (anno, param) -> {
        final int count = param == null ? 0 : param instanceof final Collection<?> values ? values.size() : Array.getLength(param);
        final BindList bindList = (BindList) anno;
        return count == 0 ? "" : Strings.repeat(SK.QUESTION_MARK, count, SK.COMMA_SPACE, bindList.prefixForNonEmpty(), bindList.suffixForNonEmpty());
    };

    /** Keep a placeholder and its argument together so the mapper cannot drift out of step with its index. */
    private record FragmentBinding(int paramIndex, Annotation annotation, String placeholder, BiFunction<Annotation, Object, String> mapper) {
        private static final FragmentBinding[] EMPTY = new FragmentBinding[0];

        String render(final Object[] args) {
            return mapper.apply(annotation, args[paramIndex]);
        }
    }

    /**
     * Positions of statement arguments in the method, with names and list flags in <em>statement</em> order.
     * A text fragment consumes no position. A {@link BindList} supplies both a fragment and a statement
     * argument, whose number of JDBC positions is known only at invocation.
     */
    private record QueryParameters(int[] indexes, String[] names, boolean[] bindLists, FragmentBinding[] fragments) {
        private static final QueryParameters EMPTY = new QueryParameters(new int[0], N.EMPTY_STRING_ARRAY, new boolean[0], FragmentBinding.EMPTY);

        static QueryParameters resolve(final Method method, final Class<?>[] types, final QueryInfo query, final String methodName) {
            final int length = types.length;
            if (length == 0) {
                return EMPTY;
            }

            rejectQueryCallbacks(types, query.queryOperation, methodName);

            // Reflection materializes every parameter's annotations on each call. Read them just once
            // and retain only what the selected setter and fragment renderers will actually use.
            final Annotation[][] annotations = method.getParameterAnnotations();
            final int[] indexes = new int[length];
            final String[] names = new String[length];
            final boolean[] bindLists = new boolean[length];
            FragmentBinding[] fragments = FragmentBinding.EMPTY;
            int size = 0;
            int fragmentCount = 0;

            for (int i = 0; i < length; i++) {
                Bind bindAnnotation = null;
                Annotation fragment = null;

                for (final Annotation annotation : annotations[i]) {
                    if (annotation instanceof final Bind bind) {
                        bindAnnotation = bind;
                    } else if (annotation instanceof SqlFragment || annotation instanceof SqlFragmentList || annotation instanceof BindList) {
                        if (fragment != null) {
                            throw new UnsupportedOperationException("Multiple SQL fragment annotations (@" + fragment.annotationType().getSimpleName() + ", @"
                                    + annotation.annotationType().getSimpleName() + ") cannot be combined on parameter[" + i + "] in method: " + methodName);
                        }
                        fragment = annotation;
                    }
                }

                if (fragment != null) {
                    // Otherwise a text fragment disappears from the list of bindings, silently discarding @Bind.
                    if (bindAnnotation != null) {
                        throw new UnsupportedOperationException("@Bind cannot be combined with @" + fragment.annotationType().getSimpleName() + " on parameter["
                                + i + "] in method: " + methodName);
                    }
                    if (fragmentCount == 0) {
                        fragments = new FragmentBinding[length];
                    }
                    fragments[fragmentCount++] = resolveFragmentBinding(method, i, types[i], fragment, query, methodName);

                    if (!(fragment instanceof BindList)) {
                        continue;
                    }
                    bindLists[size] = true;
                }

                String name = null;

                if (bindAnnotation != null) {
                    if (!query.isNamedQuery && !query.isProcedure) {
                        throw new UnsupportedOperationException("@Bind parameters are defined for non-named query in method: " + methodName);
                    }

                    name = bindAnnotation.value();

                    if (Strings.isEmpty(name)) {
                        final java.lang.reflect.Parameter parameter = method.getParameters()[i];

                        if (!parameter.isNamePresent()) {
                            throw new UnsupportedOperationException("Empty value in @Bind on parameter[" + i + "] in method: " + methodName
                                    + ". Specify a non-empty annotation value explicitly or compile with '-parameters'.");
                        }

                        name = parameter.getName();
                    } else if (!query.isBatch && Strings.isBlank(name)) {
                        throw new UnsupportedOperationException(
                                "In method: " + methodName + ", every @Bind on parameter[" + i + "] must specify a non-empty name");
                    }
                }

                names[size] = name;
                indexes[size++] = i;
            }

            if (fragmentCount != 0) {
                if (fragmentCount != length) {
                    fragments = Arrays.copyOf(fragments, fragmentCount);
                }
                validateFragments(fragments, query.sql, methodName);
            }

            validateBindNames(query, names, fragmentCount > 0, methodName);
            return size == length ? new QueryParameters(indexes, names, bindLists, fragments)
                    : new QueryParameters(Arrays.copyOf(indexes, size), Arrays.copyOf(names, size), Arrays.copyOf(bindLists, size), fragments);
        }
    }

    /**
     * Only names introduced by an actual SQL fragment can escape the static SQL check. A positional procedure call binds its
     * names through the driver; any other non-named query rejected {@code @Bind} in {@code QueryParameters.resolve}.
     */
    private static void validateBindNames(final QueryInfo query, final String[] names, final boolean hasFragments, final String methodName) {
        if (!query.isNamedQuery || (query.fragmentsContainNamedParameters && hasFragments)) {
            return;
        }

        List<String> missing = null;

        for (final String name : names) {
            if (name != null && !query.parsedSql.namedParameters().contains(name)) {
                if (missing == null) {
                    missing = new ArrayList<>();
                }
                missing.add(name);
            }
        }

        if (missing != null) {
            throw new IllegalArgumentException(
                    "Named parameters bound with names: " + missing + " are not found in the sql annotated in method: " + methodName);
        }
    }

    /**
     * Custom query callbacks are disabled. Preserve the more specific diagnostics for misplaced
     * callbacks and unsupported operations without building arrays of every non-callback index.
     */
    private static void rejectQueryCallbacks(final Class<?>[] types, final QueryOperation operation, final String methodName) {
        boolean filter = false;
        boolean setter = false;

        for (int i = 0; i < types.length; i++) {
            final Class<?> type = types[i];
            final boolean mapper = Jdbc.RowMapper.class.isAssignableFrom(type) || Jdbc.BiRowMapper.class.isAssignableFrom(type);
            final boolean extractor = Jdbc.ResultExtractor.class.isAssignableFrom(type) || Jdbc.BiResultExtractor.class.isAssignableFrom(type);

            if (mapper || extractor) {
                if (i != types.length - 1) {
                    throw new UnsupportedOperationException("RowMapper/ResultExtractor must be the last parameter but not in method: " + methodName);
                }
                if (filter && !mapper) {
                    break;
                }
                if (mapper && !(operation == QueryOperation.findFirst || operation == QueryOperation.findOnlyOne || operation == QueryOperation.list
                        || operation == QueryOperation.stream || operation == QueryOperation.listAll || operation == QueryOperation.DEFAULT)) {
                    throw new UnsupportedOperationException(
                            "Parameter 'RowMapper/BiRowMapper' is not supported by queryOperation = " + operation + " in method: " + methodName);
                }
                if (extractor && !(operation == QueryOperation.query || operation == QueryOperation.queryAll || operation == QueryOperation.streamAll
                        || operation == QueryOperation.DEFAULT)) {
                    throw new UnsupportedOperationException(
                            "Parameter 'ResultExtractor/BiResultExtractor' is not supported by queryOperation = " + operation + " in method: " + methodName);
                }

                throw new UnsupportedOperationException(
                        "Retrieving result/record by 'ResultExtractor/BiResultExtractor/RowMapper/BiRowMapper' is not enabled at present. Can't use it in method: "
                                + methodName);
            }

            if (Jdbc.RowFilter.class.isAssignableFrom(type) || Jdbc.BiRowFilter.class.isAssignableFrom(type)) {
                if (filter) {
                    throw new UnsupportedOperationException("Only one RowFilter/BiRowFilter parameter is supported in method: " + methodName);
                }
                filter = true;
            } else if (filter) {
                throw new UnsupportedOperationException(
                        "RowFilter/BiRowFilter must be the last parameter or just before RowMapper/ResultExtractor but not in method: " + methodName);
            } else if (Jdbc.ParametersSetter.class.isAssignableFrom(type) || Jdbc.BiParametersSetter.class.isAssignableFrom(type)
                    || Jdbc.TriParametersSetter.class.isAssignableFrom(type)) {
                setter = true;
            } else if (setter) {
                throw new UnsupportedOperationException(
                        "ParametersSetter/BiParametersSetter/TriParametersSetter must be the last parameter or just before RowFilter/BiRowFilter/RowMapper/ResultExtractor but not in method: "
                                + methodName);
            }
        }

        if (filter) {
            throw new UnsupportedOperationException(
                    "Parameter 'RowFilter/BiRowFilter' is not supported without last parameter to be 'RowMapper/BiRowMapper' in method: " + methodName);
        }
        if (setter) {
            throw new UnsupportedOperationException(
                    "Setting parameters by 'ParametersSetter/BiParametersSetter/TriParametersSetter' is not enabled at present. Can't use it in method: "
                            + methodName);
        }
    }

    /** Checks the template once at DAO creation, after all fragment names have been normalized. */
    private static void validateFragments(final FragmentBinding[] fragments, final String query, final String fullClassMethodName) {
        if (fragments.length > 1) {
            final Set<String> placeholders = HashSet.newHashSet(fragments.length);
            final List<String> duplicates = new ArrayList<>();

            for (final FragmentBinding binding : fragments) {
                if (!placeholders.add(binding.placeholder) && !duplicates.contains(binding.placeholder)) {
                    duplicates.add(binding.placeholder);
                }
            }

            if (!duplicates.isEmpty()) {
                throw new IllegalArgumentException(
                        "Multiple method parameters target the same SQL fragment placeholder in method: " + fullClassMethodName + ": " + duplicates);
            }
        }

        // A repeated @BindList expands at every occurrence but binds the values only once. Text fragments
        // (@SqlFragment and @SqlFragmentList) bind no parameters and may be repeated.
        for (final FragmentBinding binding : fragments) {
            if (binding.annotation instanceof BindList && Strings.countMatches(query, binding.placeholder) > 1) {
                throw new UnsupportedOperationException("The placeholder: " + binding.placeholder + " of the parameter annotated with @BindList in method: "
                        + fullClassMethodName + " appears more than once in the SQL. A @BindList placeholder can be referenced only once.");
            }
        }

        if (N.anyMatch(fragments, it -> !query.contains(it.placeholder))) {
            final List<Tuple2<Annotation, String>> missing = Stream.of(fragments)
                    .filter(it -> !query.contains(it.placeholder))
                    .map(it -> Tuple.of(it.annotation, it.placeholder))
                    .toList();
            throw new IllegalArgumentException("SqlFragments: " + missing + " are not found in sql annotated in method: " + fullClassMethodName);
        }
    }

    /** Selects a renderer only when the argument shape and query mode support the requested substitution. */
    private static FragmentBinding resolveFragmentBinding(final Method method, final int index, final Class<?> type, final Annotation annotation,
            final QueryInfo query, final String methodName) {
        final boolean many = type.isArray() || Collection.class.isAssignableFrom(type);
        final String name;
        final BiFunction<Annotation, Object, String> mapper;

        if (annotation instanceof final SqlFragment fragment) {
            if (many) {
                throw new UnsupportedOperationException("Array/Collection type of parameter[" + index
                        + "] must be annotated with @SqlFragmentList or @BindList, not @SqlFragment, in method: " + methodName);
            }
            name = fragment.value();
            mapper = FRAGMENT_PARAM_MAPPER;
        } else if (!many) {
            throw new UnsupportedOperationException("Type of parameter annotated with @" + annotation.annotationType().getSimpleName() + "(method: "
                    + methodName + ") must be Collection/Array.");
        } else if (annotation instanceof final SqlFragmentList list) {
            name = list.value();
            mapper = SQL_FRAGMENT_LIST_PARAM_MAPPER;
        } else {
            if (query.isNamedQuery || query.isProcedure) {
                throw new UnsupportedOperationException("@BindList on method: " + methodName + " is not supported for named or callable query.");
            }
            if (query.isBatch) {
                throw new UnsupportedOperationException("For batch operations(" + methodName
                        + "), @BindList parameters are not supported: the Collection parameter supplies the batch rows and cannot also be expanded into IN-clause placeholders");
            }
            if (query.isSingleParameter) {
                throw new UnsupportedOperationException(
                        "@BindList expands values and cannot be combined with collectionAsSingleParameter=true in method: " + methodName);
            }
            name = ((BindList) annotation).value();
            mapper = BIND_LIST_PARAM_MAPPER;
        }

        return new FragmentBinding(index, annotation, normalizeSqlFragmentPlaceholder(name, method, index, methodName, annotation.annotationType()), mapper);
    }

    /**
     * Derives the placeholder name for a SQL-fragment parameter: the configured annotation value when non-empty,
     * otherwise the Java parameter name (which requires compilation with {@code -parameters}). The result is
     * wrapped in braces ({@code {name}}) unless it already is.
     *
     * @param configuredName the annotation value, or empty to use the Java parameter name
     * @param method the DAO method
     * @param paramIndex the index of the annotated parameter
     * @param fullClassMethodName the fully qualified class and method name, used for error messages
     * @param annotationType the fragment annotation type, used for error messages
     * @return the placeholder name enclosed in braces
     * @throws UnsupportedOperationException if no name can be derived (empty value and parameter names not
     *         available), if the name is blank (whitespace only), or if it is already enclosed in braces with nothing but
     *         whitespace between them ({@code {}} or {@code { }})
     */
    private static String normalizeSqlFragmentPlaceholder(final String configuredName, final Method method, final int paramIndex,
            final String fullClassMethodName, final Class<? extends Annotation> annotationType) throws UnsupportedOperationException {
        String placeholderName = configuredName;

        if (Strings.isEmpty(placeholderName)) {
            final java.lang.reflect.Parameter parameter = method.getParameters()[paramIndex];

            if (!parameter.isNamePresent()) {
                throw new UnsupportedOperationException("Empty value in @" + annotationType.getSimpleName() + " on parameter[" + paramIndex + "] in method: "
                        + fullClassMethodName + ". Specify annotation value explicitly or compile with '-parameters'.");
            }

            placeholderName = parameter.getName();
        }

        // WHY isBlank (and the brace check below): a whitespace-only value, or braces around nothing ("{}", "{ }"), names no
        // parameter but was accepted as the placeholder: it failed DAO creation as "not found in sql", or, when the SQL held
        // those very characters (e.g. PostgreSQL's empty array literal '{}'), had the argument spliced into them.
        if (Strings.isBlank(placeholderName)) {
            throw new UnsupportedOperationException(
                    "Empty placeholder name in @" + annotationType.getSimpleName() + " on parameter[" + paramIndex + "] in method: " + fullClassMethodName);
        }

        if (placeholderName.charAt(0) == '{' && placeholderName.charAt(placeholderName.length() - 1) == '}') {
            if (placeholderName.length() <= 2 || Strings.isBlank(placeholderName.substring(1, placeholderName.length() - 1))) {
                throw new UnsupportedOperationException(
                        "Empty placeholder name in @" + annotationType.getSimpleName() + " on parameter[" + paramIndex + "] in method: " + fullClassMethodName);
            }

            return placeholderName;
        }

        return "{" + placeholderName + "}";
    }

    /** Only the library's CRUD declarations define the position of the ID. A user interface can reorder or fix its type arguments. */
    private static Class<?> resolveIdClass(final List<Class<?>> interfaces, final Map<TypeVariable<?>, Type> bindings, final String daoClassName) {
        for (final Class<?> type : interfaces) {
            if (DaoUtil.isCrudDaoOperationDeclaringClass(type) && DaoUtil.isCrudReadOps(type)) {
                // Substitute K inside K[] before validating the ID. Erasing an unbound K to
                // Object would also let a raw DAO claim it accepts every reference array.
                final Type idType = resolveBoundTypeDeeply(type.getTypeParameters()[1], bindings);
                final Type raw = idType instanceof final ParameterizedType parameterized ? parameterized.getRawType() : idType;

                if (raw instanceof final Class<?> cls && Map.class.isAssignableFrom(cls)) {
                    throw new IllegalArgumentException("The 'ID' type of Dao interface: " + daoClassName + " can't be a Map: " + idType
                            + ". Use EntityId or an id bean/record class for a composite id");
                }

                if (idType instanceof final Class<?> idClass) {
                    return idClass;
                }

                break;
            }
        }

        throw new IllegalArgumentException("Failed to resolve entity/id generic type parameters for DAO interface: " + daoClassName);
    }

    private static void validateIdClass(final BeanInfo entityInfo, final Class<?> idClass, final List<String> idFields, final String daoClassName) {
        final Class<?> entityClass = entityInfo.clazz;
        if (idFields.isEmpty()) {
            throw new IllegalArgumentException("To support CRUD operations by extending CrudDao interface, the entity class: " + entityClass
                    + " must have at least one field annotated with @Id");
        }

        if (idFields.size() == 1) {
            // A public field may have no getter, and an inherited T getId() is erased to its bound.
            // Resolve those through the concrete entity mapping, as the JDBC reader does.
            final String id = idFields.getFirst();
            final Method getter = Beans.getPropGetter(entityClass, id);
            final Class<?> idPropType = getter != null && getter.getGenericReturnType() instanceof final Class<?> concrete ? concrete
                    : entityInfo.getPropInfo(id).clazz;

            if (!ClassUtil.wrap(idClass).isAssignableFrom(ClassUtil.wrap(idPropType))) {
                throw new IllegalArgumentException(
                        "The 'ID' type declared in Dao: " + daoClassName + " is not assignable from the id property type: " + idPropType);
            }

            // A GregorianCalendar or AtomicBoolean still binds one value even though it has bean accessors.
            N.checkArgument(!EntityId.class.isAssignableFrom(idClass) && (!Beans.isBeanClass(idClass) || DaoUtil.isScalarIdWithAccessors(idClass)),
                    "Id type/class cannot be EntityId/Map or Entity for single id");
        } else if (idClass != EntityId.class && idClass != Seid.class) {
            // WHY Seid.class: Seid is the framework's concrete EntityId implementation for composite IDs and
            // does not expose the entity's @Id fields as JavaBean properties.
            if (!Beans.isBeanClass(idClass) && !Beans.isRecordClass(idClass)) {
                throw new IllegalArgumentException("To support composite ids, the 'ID' type must be EntityId/Entity/Record. It can't be: " + idClass);
            }

            // All by-ID operations access these properties by name.
            final BeanInfo idInfo = ParserUtil.getBeanInfo(idClass);

            for (final String id : idFields) {
                if (idInfo.getPropInfo(id) == null) {
                    throw new IllegalArgumentException(
                            "The composite 'ID' class: " + ClassUtil.getCanonicalClassName(idClass) + " declared in Dao: " + daoClassName + " has no property: "
                                    + id + " (an id property of entity class: " + ClassUtil.getCanonicalClassName(entityClass) + ")");
                }
            }
        }
    }

    /**
     * Resolves type arguments declared by intermediate DAO interfaces, handlers and batch collections.
     */
    private static Map<TypeVariable<?>, Type> collectDaoTypeBindings(final Type type) {
        final Map<TypeVariable<?>, Type> collected = new HashMap<>();
        collectDaoTypeBindings(type, Map.of(), collected, new HashSet<>());
        return collected.isEmpty() ? Map.of() : Map.copyOf(collected);
    }

    private static void collectDaoTypeBindings(final Type type, final Map<TypeVariable<?>, Type> inheritedBindings, final Map<TypeVariable<?>, Type> collected,
            final Set<Class<?>> visited) {
        final Type raw = type instanceof final ParameterizedType parameterized ? parameterized.getRawType() : type;
        // Java forbids inheriting the same interface with different type arguments. Follow each
        // branch of a diamond once, including deep combinations of checked and unchecked DAOs.
        if (!(raw instanceof final Class<?> rawType) || !visited.add(rawType)) {
            return;
        }

        final Map<TypeVariable<?>, Type> bindings;

        if (type instanceof final ParameterizedType parameterizedType) {
            bindings = new HashMap<>(inheritedBindings);

            // A non-static handler can inherit its proxy type from the enclosing class.
            // In Scope<UserDao>.Local, Local itself has no type arguments.
            for (Type declaration = parameterizedType; declaration instanceof final ParameterizedType part
                    && part.getRawType() instanceof final Class<?> declaringClass; declaration = part.getOwnerType()) {
                final TypeVariable<?>[] typeParameters = declaringClass.getTypeParameters();
                final Type[] actualTypeArguments = part.getActualTypeArguments();

                for (int i = 0; i < Math.min(typeParameters.length, actualTypeArguments.length); i++) {
                    final Type resolved = resolveBoundType(actualTypeArguments[i], inheritedBindings);
                    bindings.put(typeParameters[i], resolved);
                    collected.putIfAbsent(typeParameters[i], resolved);
                }
            }
        } else {
            bindings = inheritedBindings;
        }

        final Type superclass = rawType.getGenericSuperclass();
        if (superclass != null && superclass != Object.class) {
            collectDaoTypeBindings(superclass, bindings, collected, visited);
        }

        for (final Type genericInterface : rawType.getGenericInterfaces()) {
            collectDaoTypeBindings(genericInterface, bindings, collected, visited);
        }
    }

    /**
     * Builds the method-name filter for type-level {@code @Handler}, {@code @PerfLog}, {@code @SqlLogEnabled},
     * {@code @CacheResult} and {@code @RefreshCache} annotations. Each entry can match a case-insensitive prefix
     * or a regular expression. Entries are tested in order until the first match. Each regular expression is
     * compiled on first use and reused for other methods of the DAO.
     *
     * <p>Lazy compilation matters because a valid prefix can be an invalid expression. For example, with
     * {@code filter = {".*", "get("}} every method matches the first entry, so {@code createDao} succeeds.
     * An invalid expression raises {@code PatternSyntaxException} each time a method needs to evaluate it.</p>
     */
    private static Predicate<String> compileMethodNameFilter(final String[] filters) {
        if (N.isEmpty(filters)) {
            return Fn.alwaysFalse();
        }

        final List<String> entries = new ArrayList<>(filters.length);

        for (final String filter : filters) {
            if (Strings.isNotEmpty(filter)) {
                entries.add(filter);
            }
        }

        if (entries.isEmpty()) {
            return Fn.alwaysFalse();
        }

        // These filters are evaluated only while this thread builds the method invokers.
        final Pattern[] patterns = new Pattern[entries.size()];
        final boolean[] literalOnly = new boolean[entries.size()];

        for (int i = 0, len = entries.size(); i < len; i++) {
            literalOnly[i] = isLiteralOnlyFilter(entries.get(i));
        }

        return methodName -> {
            for (int i = 0, len = entries.size(); i < len; i++) {
                final String entry = entries.get(i);

                if (Strings.startsWithIgnoreCase(methodName, entry)) {
                    return true;
                }

                // WHY: A literal-only filter (no regex metacharacters) can only full-match methodName when
                // methodName.equals(entry), which already implies startsWithIgnoreCase(methodName, entry) == true.
                if (literalOnly[i]) {
                    continue;
                }

                Pattern pattern = patterns[i];

                if (pattern == null) {
                    pattern = Pattern.compile(entry);
                    patterns[i] = pattern;
                }

                if (pattern.matcher(methodName).matches()) {
                    return true;
                }
            }

            return false;
        };
    }

    private static boolean isLiteralOnlyFilter(final String entry) {
        // WHY exclude '$': although '$' is valid in Java identifiers, in java.util.regex.Pattern it is the
        // end-of-input anchor (e.g. "save$" matches "save"), so any filter containing '$' must compile as a regex.
        for (int i = 0, len = entry.length(); i < len; i++) {
            final char c = entry.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_')) {
                return false;
            }
        }

        return true;
    }

    /**
     * Erased/bound method signature key (name + resolved parameter types) used to deduplicate overridden
     * super-interface methods while keeping distinct overloads separate.
     */
    private record MethodSignatureKey(String name, List<Class<?>> paramTypes) {
        static MethodSignatureKey of(final Method method, final Map<TypeVariable<?>, Type> daoTypeBindings) {
            return new MethodSignatureKey(method.getName(), List.of(effectiveMethodParameterTypes(method, daoTypeBindings)));
        }

        static MethodSignatureKey erased(final Method method) {
            return new MethodSignatureKey(method.getName(), List.of(method.getParameterTypes()));
        }
    }

    private static boolean isMoreSpecificOverride(final Method candidate, final Method existing) {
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

        final boolean candidateBuiltIn = DaoUtil.isDaoOperationDeclaringClass(candidateDecl) || DaoUtil.isCrudDaoOperationDeclaringClass(candidateDecl)
                || DaoUtil.isJoinEntityHelperDeclaringClass(candidateDecl);
        final boolean existingBuiltIn = DaoUtil.isDaoOperationDeclaringClass(existingDecl) || DaoUtil.isCrudDaoOperationDeclaringClass(existingDecl)
                || DaoUtil.isJoinEntityHelperDeclaringClass(existingDecl);
        if (candidateBuiltIn != existingBuiltIn) {
            return candidateBuiltIn;
        }

        return false;
    }

    private static boolean isConcretePrefixTargetBean(final Class<?> candidate, final Class<?> entityClass) {
        return (entityClass.isAssignableFrom(candidate) || candidate.isAssignableFrom(entityClass)) && !candidate.isInterface()
                && !Modifier.isAbstract(candidate.getModifiers()) && Beans.isBeanClass(candidate);
    }

    // An ID in both SET and WHERE receives a renamed parameter such as :id_2 in the trailing WHERE clause.
    // Restore the property names by position so SET and WHERE share one read and one stream replay per row.
    private static Jdbc.BiParametersSetter<NamedQuery, Object> renamedIdSetter(final ParsedSql parsedSql, final List<String> idPropNames) {
        final List<String> paramNames = parsedSql.namedParameters();
        final int idParamStart = paramNames.size() - idPropNames.size();

        if (idParamStart < 0 || paramNames.subList(idParamStart, paramNames.size()).equals(idPropNames)) {
            return null;
        }

        final List<String> properties = new ArrayList<>(paramNames.size());
        properties.addAll(paramNames.subList(0, idParamStart));
        properties.addAll(idPropNames);
        return (query, entity) -> query.setBeanParameters(entity, properties);
    }

    private static ParsedSql parseNamedInsertSql(final String namedInsertSql) {
        final ParsedSql parsedSql = ParsedSql.parse(namedInsertSql);
        if (parsedSql.namedParameters().size() != parsedSql.parameterCount()) {
            throw new IllegalArgumentException("The SQL '" + namedInsertSql + "' contains unnamed positional parameters; use named parameters (:name)");
        }
        return parsedSql;
    }

    // A declaration wins even when disabled. Otherwise use the first matching type-level policy.
    private static <A extends Annotation> A methodAnnotation(final A declared, final String methodName, final List<Tuple2<A, Predicate<String>>> defaults) {
        if (declared != null) {
            return declared;
        }

        for (int i = 0, size = defaults.size(); i < size; i++) {
            final Tuple2<A, Predicate<String>> entry = defaults.get(i);

            if (entry._2.test(methodName)) {
                return entry._1;
            }
        }

        return null;
    }

    /**
     * Follows a chain of type-variable bindings to the concrete bound type, guarding against cyclic bindings.
     * A type that is not a type variable, or whose variable is unbound, is returned unchanged.
     *
     * @param type the type to resolve
     * @param bindings the accumulated type-variable bindings
     * @return the resolved type
     */
    private static Type resolveBoundType(final Type type, final Map<TypeVariable<?>, Type> bindings) {
        if (!(type instanceof final TypeVariable<?> variable) || bindings.isEmpty()) {
            return type;
        }

        // Nearly every DAO binding points straight to a class or parameterized type.
        Type resolvedType = bindings.get(variable);
        if (!(resolvedType instanceof TypeVariable<?>) || resolvedType == type) {
            return resolvedType == null ? type : resolvedType;
        }

        final Set<Type> visitedTypes = new HashSet<>();
        visitedTypes.add(type);

        while (resolvedType instanceof final TypeVariable<?> typeVariable && visitedTypes.add(resolvedType)) {
            final Type boundType = bindings.get(typeVariable);

            if (boundType == null || boundType == resolvedType) {
                break;
            }

            resolvedType = boundType;
        }

        return resolvedType;
    }

    /**
     * Like {@link #resolveBoundType}, but also substitutes the bound type variables nested in the type arguments of a
     * parameterized type (and its owner), in the component type of a generic array and in the bounds of a wildcard, so
     * {@code List<T>} declared on a generic intermediate DAO interface becomes {@code List<Animal>} (and
     * {@code List<? extends T>} becomes {@code List<? extends Animal>}) for a DAO binding {@code T} to {@code Animal}.
     * Unbound type variables are left as they are; a type with nothing to substitute is returned itself.
     *
     * @param type the type to resolve
     * @param bindings the accumulated type-variable bindings
     * @return the resolved type
     */
    static Type resolveBoundTypeDeeply(final Type type, final Map<TypeVariable<?>, Type> bindings) {
        return bindings.isEmpty() ? type : resolveBoundTypeDeeply(type, bindings, 0);
    }

    private static Type jsonCacheReturnType(final Method method, final Map<TypeVariable<?>, Type> bindings, final BeanInfo entityInfo, final String idName) {
        final Type resolved = resolveBoundTypeDeeply(method.getGenericReturnType(), bindings);
        if (!(resolved instanceof final ParameterizedType result)) {
            return resolved;
        }

        final MappedByKey mapped = method.getAnnotation(MappedByKey.class);
        if (mapped == null && !method.isAnnotationPresent(MergedById.class)) {
            return resolved;
        }

        // These queries always materialize the DAO entity. A declared supertype can lose the
        // entity's properties or be abstract, and a Number key can turn a Long into an Integer.
        final Type[] arguments = result.getActualTypeArguments();
        if (mapped != null) {
            final String name = Strings.isEmpty(mapped.value()) ? idName : mapped.value();
            final Class<?> key = ClassUtil.wrap(entityInfo.getPropInfo(name).clazz);
            if (!(arguments[0] instanceof final ParameterizedType parameterized && parameterized.getRawType() == key)) {
                arguments[0] = key;
            }
            arguments[1] = entityInfo.clazz;
        } else {
            arguments[0] = entityInfo.clazz;
        }

        return new ResolvedParameterizedType(result.getRawType(), arguments, result.getOwnerType());
    }

    /**
     * Returns the classes that the type variables occurring in {@code type} (also nested in type arguments, owner types,
     * generic array components and the upper bounds of wildcards) are bound to by {@code bindings}, as
     * {@link #resolveBoundTypeDeeply} substitutes them: the class a type variable is bound to, or, for a type variable
     * bound to a parameterized type or generic array ({@code R = List<Animal>}), the classes among its type arguments and
     * component types, at any depth, and the raw class of each parameterized type there that the JSON parser reads as a
     * bean or has no type for ({@code Box<String>}, {@code Comparable<Long>}); not the raw class of a collection or map
     * type (see {@link #boundContainerTypes}) or of another type the parser reads itself ({@code Map.Entry<String, Long>}).
     * {@code Object} is never one of them. A type variable that is unbound, or bound to a wildcard, contributes no class.
     *
     * @param type the type to inspect
     * @param bindings the accumulated type-variable bindings
     * @return the bound classes, possibly empty
     */
    static Set<Class<?>> boundTypeVariableClasses(final Type type, final Map<TypeVariable<?>, Type> bindings) {
        if (bindings.isEmpty()) {
            return java.util.Collections.emptySet();
        }

        final Set<Class<?>> result = new HashSet<>();
        collectBoundTypeVariableClasses(type, bindings, result, null, 0, false);

        return result.isEmpty() ? java.util.Collections.emptySet() : result;
    }

    /**
     * Returns the parameterized collection and map types that the type variables occurring in {@code type} are bound to
     * by {@code bindings} ({@code Map<String, Object>} for {@code T} bound to it, and the {@code List<Animal>} nested in a
     * binding {@code Map<String, List<Animal>>} as well), each as {@link #resolveBoundTypeDeeply} and
     * {@link #eraseUninstantiableBoundBeanClasses} leave it in the method's return type, keyed by the JSON type declared
     * for such a position, and by that of a wildcard bounded by it (the {@code ? extends T} of a
     * {@code List<? extends T>}). The JSON cache copy rebuilds an element of such a position as the container class the
     * elements share, with these type arguments (see {@link #boundRuntimeTypeOr}).
     *
     * @param type the type to inspect
     * @param bindings the accumulated type-variable bindings
     * @param boundClasses the classes bound to the type variables of {@code type} (see {@link #boundTypeVariableClasses})
     * @return the bound container types by their JSON type, possibly empty
     */
    static Map<com.landawn.abacus.type.Type<?>, ParameterizedType> boundContainerTypes(final Type type, final Map<TypeVariable<?>, Type> bindings,
            final Set<Class<?>> boundClasses) {
        if (bindings.isEmpty()) {
            return java.util.Collections.emptyMap();
        }

        final List<ParameterizedType> containerBindings = new ArrayList<>();
        collectBoundTypeVariableClasses(type, bindings, new HashSet<>(), containerBindings, 0, false);

        return resolveBoundContainerTypes(containerBindings, bindings, boundClasses);
    }

    private static Map<com.landawn.abacus.type.Type<?>, ParameterizedType> resolveBoundContainerTypes(final List<ParameterizedType> containerBindings,
            final Map<TypeVariable<?>, Type> bindings, final Set<Class<?>> boundClasses) {
        if (containerBindings.isEmpty()) {
            return java.util.Collections.emptyMap();
        }

        final Map<com.landawn.abacus.type.Type<?>, ParameterizedType> result = new HashMap<>();

        for (final ParameterizedType containerBinding : containerBindings) {
            if (eraseUninstantiableBoundBeanClasses(resolveBoundTypeDeeply(containerBinding, bindings),
                    boundClasses) instanceof final ParameterizedType declaredContainerType) {
                result.put(com.landawn.abacus.type.Type.of(declaredContainerType), declaredContainerType);
                // A wildcard bounded by the type is read as the type: without this key, the LinkedHashMap rows of a
                // List<? extends T>, which 4.10.0 (leaving the wildcard unresolved) typed by their class, came back as HashMaps.
                result.put(com.landawn.abacus.type.Type.of(new ResolvedWildcardType(new Type[] { declaredContainerType }, new Type[0])), declaredContainerType);
            }
        }

        return result;
    }

    /**
     * Adds the classes of {@link #boundTypeVariableClasses} found in {@code type} to {@code result}, and the parameterized
     * collection and map types of {@link #boundContainerTypes} to {@code containerBindings} if that is not {@code null};
     * {@code inBinding} tells whether {@code type} is (part of) the type a type variable is bound to, whose classes and
     * container types are the ones collected.
     */
    private static void collectBoundTypeVariableClasses(final Type type, final Map<TypeVariable<?>, Type> bindings, final Set<Class<?>> result,
            final List<ParameterizedType> containerBindings, final int depth, final boolean inBinding) {
        // Same depth guard as resolveBoundTypeDeeply, against a binding that refers back to its own variable.
        if (depth > 32) {
            return;
        }

        if (type instanceof TypeVariable<?>) {
            final Type resolvedType = resolveBoundType(type, bindings);

            if (resolvedType != type) {
                collectBoundTypeVariableClasses(resolvedType, bindings, result, containerBindings, depth + 1, true);
            }
        } else if (type instanceof final Class<?> cls) {
            // WHY not Object (the Object of a binding Map<String, Object>, the bound of a Comparable<?>, or T = Object): in the
            // bound classes it stands for an erased bound class (see isRuntimeTypedJsonPosition), so every Object position
            // below the root was copied by runtime class, unlike the same position declared directly (a bean among the
            // values of a row came back as itself instead of a Map), and each of its values was inspected on every copy.
            if (inBinding && cls != Object.class) {
                result.add(cls);
            }
        } else if (type instanceof final ParameterizedType parameterizedType) {
            // WHY the type arguments of a binding: 4.10.0 left a return type R (or Map<String, R>) with R = List<Animal>
            // unresolved, as it left a List<T>, so the Animal of that binding yields to a uniform runtime subclass too (see
            // boundRuntimeTypeOr). Not the raw class: a List position typed as the runtime ArrayList would lose its
            // element type. A bound collection or map type is recorded with its type arguments instead, so that it can yield
            // to the container class its elements share without losing them: read as the declared Map<String, Object>, rows
            // that were LinkedHashMaps came back as HashMaps, in another column order than the uncached call had returned.
            if (inBinding && parameterizedType.getRawType() instanceof final Class<?> rawClass) {
                if (Collection.class.isAssignableFrom(rawClass) || Map.class.isAssignableFrom(rawClass)) {
                    if (containerBindings != null) {
                        containerBindings.add(parameterizedType);
                    }
                } else if (Beans.isBeanClass(rawClass) || N.typeOf(rawClass).isObject()) {
                    // WHY the raw class of a generic bean (Box<String>, an abstract ABox<String>) or of an interface the parser
                    // has no type for (Comparable<Long>, HasValue<String>): 4.10.0 left T unresolved and read uniform elements
                    // as their runtime class. Without it, the bound type was not erased where the parser cannot build it, nor
                    // yielded to a shared subclass: every call failed for an abstract class or an interface ("No all
                    // arguments constructor found", "Unsupported class"), and cache hits cut a FancyBox down to a Box. Not
                    // that of another type the parser reads itself (Map.Entry<String, Long>, Pair<String, Long>): typed by
                    // the raw runtime class, its Long values would come back as Integers.
                    result.add(rawClass);
                }
            }

            for (final Type typeArg : parameterizedType.getActualTypeArguments()) {
                collectBoundTypeVariableClasses(typeArg, bindings, result, containerBindings, depth + 1, inBinding);
            }

            if (parameterizedType.getOwnerType() instanceof ParameterizedType) {
                collectBoundTypeVariableClasses(parameterizedType.getOwnerType(), bindings, result, containerBindings, depth + 1, inBinding);
            }
        } else if (type instanceof final GenericArrayType genericArrayType) {
            collectBoundTypeVariableClasses(genericArrayType.getGenericComponentType(), bindings, result, containerBindings, depth + 1, inBinding);
        } else if (type instanceof final WildcardType wildcardType) {
            // The T of a List<? extends T> is bound as the T of a List<T> is.
            for (final Type upperBound : wildcardType.getUpperBounds()) {
                collectBoundTypeVariableClasses(upperBound, bindings, result, containerBindings, depth + 1, inBinding);
            }
        }
    }

    /**
     * What the DAO binds the type variables in the return type of a method of a generic intermediate interface to, as far
     * as the JSON cache copy of the method's results needs it.
     *
     * @param classes the classes bound to the type variables (see {@link #boundTypeVariableClasses}), and {@code Object}
     *        if it stands for one of them in the declared type (see {@link #eraseUninstantiableBoundBeanClasses})
     * @param containerTypes the parameterized collection and map types bound to the type variables, by their JSON type
     *        (see {@link #boundContainerTypes})
     */
    private record JsonBoundTypes(Set<Class<?>> classes, Map<com.landawn.abacus.type.Type<?>, ParameterizedType> containerTypes) {
        /** A return type without bound type variables. */
        static final JsonBoundTypes NONE = new JsonBoundTypes(java.util.Collections.emptySet(), java.util.Collections.emptyMap());

        boolean isEmpty() {
            return classes.isEmpty() && containerTypes.isEmpty();
        }
    }

    /**
     * Replaces, in the type arguments of {@code type} at any depth (also in the component types of generic arrays and the
     * upper bounds of wildcards there), each class of {@code boundClasses} that the JSON parser reads as a bean but cannot
     * instantiate (an abstract class or an interface with bean properties), also with type arguments
     * ({@code ABox<String>}), by {@code Object}, so that position is typed from the runtime result (see
     * {@link #resolvedOrRuntimeType}). An array of such a class, or of an interface or abstract class of
     * {@code boundClasses} that the parser has no type for (also with type arguments, {@code HasValue<String>[]}), becomes
     * an {@code Object} array of the same depth. A wildcard that {@link #resolveBoundTypeDeeply} bounded by a bean class of
     * {@code boundClasses}, with or without type arguments ({@code ? extends T}), becomes {@code Object} too, also for a
     * concrete class: it declares that subclasses are expected.
     *
     * <p>WHY: 4.10.0 left a {@code List<T>} declared on a generic intermediate interface unresolved, copying uniform
     * elements as their runtime class and others untyped (as Maps). Typed as an abstract {@code T}, a list of different
     * subclasses (and any element nested deeper, such as in a {@code Map<String, List<T>>}) would fail every call of the
     * method, the first, uncached one included ("No all arguments constructor found in class ..."). Left untyped, each such
     * element is copied as its own class (see {@link #holdsRuntimeTypedJsonBean}) rather than as a Map.</p>
     *
     * @param type the return type resolved by {@link #resolveBoundTypeDeeply}
     * @param boundClasses the classes bound to its type variables (see {@link #boundTypeVariableClasses})
     * @return {@code type}, or a copy with those type arguments replaced
     */
    static Type eraseUninstantiableBoundBeanClasses(final Type type, final Set<Class<?>> boundClasses) {
        // A class at the top is no type argument.
        return boundClasses.isEmpty() || type instanceof Class ? type : eraseUninstantiableBoundBeanClasses(type, boundClasses, 0);
    }

    private static Type eraseUninstantiableBoundBeanClasses(final Type type, final Set<Class<?>> boundClasses, final int depth) {
        // Same depth guard as resolveBoundTypeDeeply.
        if (depth > 32) {
            return type;
        }

        if (type instanceof final Class<?> cls) {
            Class<?> componentClass = cls;
            int dimensions = 0;

            while (componentClass.isArray()) {
                componentClass = componentClass.getComponentType();
                dimensions++;
            }

            // WHY arrays: resolveBoundTypeDeeply turns the T[] of a List<T[]> or Map<String, T[]> into the array class of the
            // bound class, which was not erased, so the parser was told to build the abstract class and every call of the
            // method failed, the first, uncached one included. 4.10.0 left T[] unresolved and read it as an Object[]. An
            // array of an interface the parser has no type for failed likewise: its elements, read untyped (as Maps),
            // cannot be stored in it. (Not in an array, such a class marks a position copied by runtime class, see
            // isRuntimeTypedJsonPosition.)
            if (!((boundClasses.contains(componentClass) || boundClasses.contains(cls))
                    && (componentClass.isInterface() || Modifier.isAbstract(componentClass.getModifiers()))
                    && (Beans.isBeanClass(componentClass) || (dimensions > 0 && N.typeOf(componentClass).isObject())))) {
                return cls;
            }

            Class<?> erasedClass = Object.class;

            for (int i = 0; i < dimensions; i++) {
                erasedClass = erasedClass.arrayType();
            }

            return erasedClass;
        } else if (type instanceof final ParameterizedType parameterizedType) {
            // WHY a parameterized type of such a class (T = ABox<String>, with ABox abstract): it was read as that class, so
            // every call of the method failed, the first, uncached one included; 4.10.0 left T unresolved. Not at the top,
            // as for a class: a result declared as T is copied as its runtime class.
            if (depth > 0 && parameterizedType.getRawType() instanceof final Class<?> rawClass && boundClasses.contains(rawClass)
                    && (rawClass.isInterface() || Modifier.isAbstract(rawClass.getModifiers())) && Beans.isBeanClass(rawClass)) {
                return Object.class;
            }

            final Type[] typeArgs = parameterizedType.getActualTypeArguments();
            boolean changed = false;

            for (int i = 0; i < typeArgs.length; i++) {
                final Type erased = eraseUninstantiableBoundBeanClasses(typeArgs[i], boundClasses, depth + 1);

                if (erased != typeArgs[i]) {
                    typeArgs[i] = erased;
                    changed = true;
                }
            }

            return changed ? new ResolvedParameterizedType(parameterizedType.getRawType(), typeArgs, parameterizedType.getOwnerType()) : parameterizedType;
        } else if (type instanceof final GenericArrayType genericArrayType) {
            final Type componentType = genericArrayType.getGenericComponentType();
            // WHY: an array of a parameterized interface or abstract class the parser has no type for (the T[] of a List<T[]>
            // with T = HasValue<String>) failed every call, as one of such a class does (see above): its elements, read
            // untyped (as Maps), cannot be stored in it. 4.10.0 read it as an Object[].
            final Type erasedComponentType = componentType instanceof final ParameterizedType parameterizedComponentType
                    && parameterizedComponentType.getRawType() instanceof final Class<?> rawComponentClass && boundClasses.contains(rawComponentClass)
                    && (rawComponentClass.isInterface() || Modifier.isAbstract(rawComponentClass.getModifiers())) && N.typeOf(rawComponentClass).isObject()
                            ? Object.class
                            : eraseUninstantiableBoundBeanClasses(componentType, boundClasses, depth + 1);

            if (erasedComponentType == componentType) {
                return genericArrayType;
            }

            return erasedComponentType instanceof final Class<?> componentClass ? componentClass.arrayType()
                    : new ResolvedGenericArrayType(erasedComponentType);
        } else if (type instanceof final WildcardType wildcardType && wildcardType.getLowerBounds().length == 0 && wildcardType.getUpperBounds().length == 1) {
            final Type upperBound = wildcardType.getUpperBounds()[0];
            // A generic bean class bound with its type arguments (T = Box<String>) counts as the class.
            final Type upperBoundClass = upperBound instanceof final ParameterizedType parameterizedUpperBound ? parameterizedUpperBound.getRawType()
                    : upperBound;

            // WHY: the List<? extends T> of a Map<String, List<? extends T>> stayed unresolved, so its beans came back as Maps,
            // which a caller reading them as T could not use (ClassCastException). Typed as a concrete T, elements of
            // different subclasses would be cut down to T, also those of a top-level List<? extends T>, which are copied as
            // their own classes. Only for a wildcard whose type variable was substituted: one declared with a concrete class
            // is read as declared.
            if (wildcardType instanceof ResolvedWildcardType && upperBoundClass instanceof final Class<?> boundClass && !boundClass.isArray()
                    && boundClasses.contains(boundClass) && Beans.isBeanClass(boundClass)) {
                return Object.class;
            }

            final Type erasedUpperBound = eraseUninstantiableBoundBeanClasses(upperBound, boundClasses, depth + 1);

            return erasedUpperBound == upperBound ? wildcardType
                    : Object.class.equals(erasedUpperBound) ? Object.class : new ResolvedWildcardType(new Type[] { erasedUpperBound }, new Type[0]);
        }

        return type;
    }

    private static Type[] resolveArguments(final Type[] types, final Map<TypeVariable<?>, Type> bindings, final int depth) {
        Type[] result = types;
        for (int i = 0; i < types.length; i++) {
            final Type resolved = resolveBoundTypeDeeply(types[i], bindings, depth + 1);
            if (resolved != types[i]) {
                // Keep the original array available to its owner. Most signatures need no substitutions.
                if (result == types) {
                    result = Arrays.copyOf(types, types.length, Type[].class);
                }
                result[i] = resolved;
            }
        }
        return result;
    }

    private static Type resolveBoundTypeDeeply(final Type type, final Map<TypeVariable<?>, Type> bindings, final int depth) {
        final Type resolvedType = resolveBoundType(type, bindings);

        // A binding that refers back to its own variable through a type argument would recurse forever: stop at a depth no
        // declared return type reaches and keep that part unresolved.
        if (depth > 32) {
            return resolvedType;
        }

        if (resolvedType instanceof final ParameterizedType parameterizedType) {
            final Type[] typeArgs = parameterizedType.getActualTypeArguments();
            final Type[] resolvedTypeArgs = resolveArguments(typeArgs, bindings, depth);

            final Type ownerType = parameterizedType.getOwnerType();
            final Type resolvedOwnerType = ownerType == null ? null : resolveBoundTypeDeeply(ownerType, bindings, depth + 1);

            return resolvedTypeArgs != typeArgs || resolvedOwnerType != ownerType
                    ? new ResolvedParameterizedType(parameterizedType.getRawType(), resolvedTypeArgs, resolvedOwnerType)
                    : parameterizedType;
        } else if (resolvedType instanceof final GenericArrayType genericArrayType) {
            final Type componentType = genericArrayType.getGenericComponentType();
            final Type resolvedComponentType = resolveBoundTypeDeeply(componentType, bindings, depth + 1);

            if (resolvedComponentType == componentType) {
                return genericArrayType;
            }

            return resolvedComponentType instanceof final Class<?> componentClass ? componentClass.arrayType()
                    : new ResolvedGenericArrayType(resolvedComponentType);
        } else if (resolvedType instanceof final WildcardType wildcardType) {
            // WHY: a wildcard kept its type variable, so the T of a Map<String, List<? extends T>> was never bound for the
            // JSON cache copy (see eraseUninstantiableBoundBeanClasses).
            final Type[] upperBounds = wildcardType.getUpperBounds();
            final Type[] lowerBounds = wildcardType.getLowerBounds();
            final Type[] resolvedUpperBounds = resolveArguments(upperBounds, bindings, depth);
            final Type[] resolvedLowerBounds = resolveArguments(lowerBounds, bindings, depth);
            return resolvedUpperBounds == upperBounds && resolvedLowerBounds == lowerBounds ? wildcardType
                    : new ResolvedWildcardType(resolvedUpperBounds, resolvedLowerBounds);
        }

        return resolvedType;
    }

    /**
     * A {@link ParameterizedType} whose type arguments were substituted by {@link #resolveBoundTypeDeeply}; equal to any
     * {@code ParameterizedType} with the same raw type, owner type and type arguments, as the JDK's implementation is.
     */
    private static final class ResolvedParameterizedType implements ParameterizedType {
        private final Type rawType;
        private final Type[] actualTypeArguments;
        private final Type ownerType;

        ResolvedParameterizedType(final Type rawType, final Type[] actualTypeArguments, final Type ownerType) {
            this.rawType = rawType;
            this.actualTypeArguments = actualTypeArguments;
            this.ownerType = ownerType;
        }

        @Override
        public Type[] getActualTypeArguments() {
            return actualTypeArguments.clone();
        }

        @Override
        public Type getRawType() {
            return rawType;
        }

        @Override
        public Type getOwnerType() {
            return ownerType;
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof final ParameterizedType other && rawType.equals(other.getRawType()) && Objects.equals(ownerType, other.getOwnerType())
                    && Arrays.equals(actualTypeArguments, other.getActualTypeArguments());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(actualTypeArguments) ^ Objects.hashCode(ownerType) ^ rawType.hashCode();
        }

        @Override
        public String toString() {
            // WHY: formatted as the JDK's ParameterizedTypeImpl does, so the resolved owner's type arguments are named
            // ("Outer<String>$Inner<Long>"); rawType.getTypeName() alone dropped them ("Outer$Inner<Long>").
            final StringBuilder sb = new StringBuilder();

            if (ownerType != null) {
                sb.append(ownerType.getTypeName()).append('$');

                if (rawType instanceof final Class<?> rawClass) {
                    if (ownerType instanceof final ParameterizedType parameterizedOwner
                            && parameterizedOwner.getRawType() instanceof final Class<?> ownerClass) {
                        // The simple name of the nested type: its binary name without the owner's prefix.
                        sb.append(rawClass.getName().replace(ownerClass.getName() + "$", ""));
                    } else {
                        sb.append(rawClass.getSimpleName());
                    }
                } else {
                    sb.append(rawType.getTypeName());
                }
            } else {
                sb.append(rawType instanceof final Class<?> rawClass ? rawClass.getName() : rawType.getTypeName());
            }

            if (actualTypeArguments.length > 0) {
                sb.append('<');

                for (int i = 0; i < actualTypeArguments.length; i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }

                    sb.append(actualTypeArguments[i].getTypeName());
                }

                sb.append('>');
            }

            return sb.toString();
        }
    }

    /**
     * A {@link GenericArrayType} whose component type was substituted by {@link #resolveBoundTypeDeeply}; equal to any
     * {@code GenericArrayType} with the same component type, as the JDK's implementation is.
     * WHY a class: a lambda had the identity {@code equals}/{@code hashCode} and a lambda class name as its
     * {@code toString()}/{@code getTypeName()}, so a resolved {@code List<T[]>} equaled no JDK {@code List<Map<String, Long>[]>}
     * and was named {@code List<DaoImpl$$Lambda...>} (e.g. in diagnostics); {@code Type.of(...)} reads the component type
     * structurally and was not affected.
     */
    private static final class ResolvedGenericArrayType implements GenericArrayType {
        private final Type genericComponentType;

        ResolvedGenericArrayType(final Type genericComponentType) {
            this.genericComponentType = genericComponentType;
        }

        @Override
        public Type getGenericComponentType() {
            return genericComponentType;
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof final GenericArrayType other && genericComponentType.equals(other.getGenericComponentType());
        }

        @Override
        public int hashCode() {
            return genericComponentType.hashCode();
        }

        @Override
        public String toString() {
            return genericComponentType.getTypeName() + "[]";
        }
    }

    /**
     * A {@link WildcardType} whose bounds were substituted by {@link #resolveBoundTypeDeeply}; equal to any
     * {@code WildcardType} with the same bounds, and named as the JDK's implementation is.
     */
    private static final class ResolvedWildcardType implements WildcardType {
        private final Type[] upperBounds;
        private final Type[] lowerBounds;

        ResolvedWildcardType(final Type[] upperBounds, final Type[] lowerBounds) {
            this.upperBounds = upperBounds;
            this.lowerBounds = lowerBounds;
        }

        @Override
        public Type[] getUpperBounds() {
            return upperBounds.clone();
        }

        @Override
        public Type[] getLowerBounds() {
            return lowerBounds.clone();
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof final WildcardType other && Arrays.equals(lowerBounds, other.getLowerBounds())
                    && Arrays.equals(upperBounds, other.getUpperBounds());
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(lowerBounds) ^ Arrays.hashCode(upperBounds);
        }

        @Override
        public String toString() {
            final Type[] bounds;
            final StringBuilder sb = new StringBuilder();

            if (lowerBounds.length > 0) {
                bounds = lowerBounds;
                sb.append("? super ");
            } else if (upperBounds.length > 0 && !Object.class.equals(upperBounds[0])) {
                bounds = upperBounds;
                sb.append("? extends ");
            } else {
                return "?";
            }

            for (int i = 0; i < bounds.length; i++) {
                if (i > 0) {
                    sb.append(" & ");
                }

                sb.append(bounds[i].getTypeName());
            }

            return sb.toString();
        }
    }

    /**
     * Cache of DAOs resolved for join operations, keyed by {@link JoinEntityDaoCacheKey} (referenced entity class
     * plus data source identity and whether deletion support is required).
     */
    @SuppressWarnings("rawtypes")
    private static final Map<JoinEntityDaoCacheKey, DaoBase> joinEntityDaoPool = new ConcurrentHashMap<>();

    private static final int MAX_JOIN_DAO_MISSES = 256;

    // Guarded by this map's monitor. A registration invalidates misses, never a caller-specific fallback. TRUE records a
    // miss; FALSE only records that the miss was warned about, while a routed candidate requires every lookup to rescan.
    // Keys reference both the class and data source weakly (see JoinEntityDaoCacheKey.weakCopy).
    private static final Map<JoinEntityDaoCacheKey, Boolean> joinEntityDaoMisses = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<JoinEntityDaoCacheKey, Boolean> eldest) {
            return size() > MAX_JOIN_DAO_MISSES;
        }
    };

    private static long daoRegistrationVersion;

    /**
     * Creates a dynamic proxy implementation of the specified DAO interface backed by the given {@link javax.sql.DataSource}.
     *
     * <p>This is the core factory method for DAO proxy creation. It processes the supported annotations
     * (e.g., {@code @Query}, {@code @Transactional}, {@code @CacheResult}, {@code @RefreshCache}, {@code @Handler},
     * {@code @PerfLog}, {@code @SqlLogEnabled}) declared on the DAO interface and its methods, and builds an
     * {@link InvocationHandler} that intercepts each method call to execute the corresponding SQL operation.</p>
     *
     * <p>Created DAO instances are cached by a collision-safe composite key containing the interface class,
     * target table name, and the reference identity of the data source, DSL dialect, SQL mapper, DAO cache,
     * and executor. Subsequent calls with the same object references return the cached instance while it stays in
     * the bounded pool ({@link #daoPool}); an evicted proxy keeps working, and a later call creates a new one.</p>
     *
     * <p>In addition to method-level annotations, the method also processes type-level configuration:</p>
     * <ul>
     *   <li>{@code @SqlSource} annotations to load external SQL mapper files, retaining each statement's
     *       timeout, fetch-size, and batch-size attributes</li>
     *   <li>{@code @SqlScript} annotated fields for embedded SQL definitions</li>
     *   <li>{@code @DaoConfig} for configuration options like {@code addLimitForSingleQuery}</li>
     *   <li>{@code @Handler} and {@code @Handlers} for custom method handlers</li>
     *   <li>{@code @PerfLog} for performance logging of DAO method invocations</li>
     *   <li>{@code @SqlLogEnabled} for SQL statement logging control</li>
     * </ul>
     * <p>Handlers unwind in reverse order after a successful {@code beforeInvoke}. If the method or a handler fails,
     * the first failure retains subsequent cleanup failures as suppressed exceptions. A {@link VirtualMachineError}
     * takes precedence over other failures. If a handler prevents delivery of a query or stream, the proxy closes it
     * unless it was passed directly by the caller.</p>
     *
     * @param <TD> the DAO interface type, must extend {@link DaoBase}
     * @param daoInterface the DAO interface class to create a proxy for; must be an interface
     * @param targetTableName the database table name to use, or {@code null}/{@code ""} to derive from the entity class
     * @param ds the {@link javax.sql.DataSource} providing database connections
     * @param dsl the {@link Dsl} dialect used to generate CRUD SQL; must not be {@code null}
     * @param sqlMapper an optional {@link SqlMapper} containing pre-defined SQL statements keyed by ID; may be {@code null}.
     *        The DAO works on a copy merged with the {@code @SqlSource} and {@code @SqlScript} definitions, so later
     *        changes to {@code sqlMapper} are not seen by the DAO
     * @param inputDaoCache an optional {@link Jdbc.DaoCache} for caching query results of methods annotated with
     *        {@code @CacheResult} (and invalidated by {@code @RefreshCache}). When {@code null}, the cache is
     *        derived from the class-level {@code @Cache} annotation (using its {@code impl()}, {@code capacity()}
     *        and {@code evictDelayMillis()}) if present, otherwise a {@link Jdbc.DefaultDaoCache} with
     *        {@link JdbcUtil#DEFAULT_CACHE_CAPACITY default capacity} and
     *        {@link JdbcUtil#DEFAULT_CACHE_EVICT_DELAY default evict delay} is used. Such a cache is created only when
     *        the DAO declares {@code @Cache} or at least one method has an effective, enabled {@code @CacheResult},
     *        and only after every other validation has passed, so a rejected DAO creates none. Note: result caching is
     *        currently only supported for cacheable DAOs — {@code NonUpdateDao}/{@code ReadOnlyDao} and their
     *        {@code Unchecked} variants — supplying a non-{@code null} {@code inputDaoCache} (or declaring
     *        {@code @Cache}) on a DAO that supports update/delete operations will fail with
     *        {@link UnsupportedOperationException}
     * @param executor an optional {@link Executor} for asynchronous operations; if {@code null}, the default async executor is used
     * @return a proxy instance implementing the specified DAO interface
     * @throws IllegalArgumentException if {@code daoInterface} is {@code null}, is not an interface or does not extend
     *         {@link DaoBase}, if {@code ds} is {@code null}, if {@code dsl} is {@code null}, if {@code dsl}'s SQL policy is neither {@code null}
     *         nor {@link SqlPolicy#PARAMETERIZED_SQL}, if no {@code inputDaoCache} is supplied and the {@code @Cache}
     *         implementation does not declare an {@code (int, long)} constructor, if the same SQL id is defined more
     *         than once across {@code sqlMapper}, {@code @SqlSource} files and {@code @SqlScript} fields, if an SQL id
     *         is not a valid Java identifier, if an XML SQL mapper file referenced by {@code @SqlSource} cannot be found
     *         or holds an invalid SQL definition, if a {@code @SqlScript} field or a {@link Jdbc.Handler} field of the DAO
     *         interface is {@code null}, if the DAO interface has invalid annotation configurations or
     *         generic type arguments (e.g. a {@code Map} 'ID' type, or a composite 'ID' bean/record class lacking one of the
     *         entity's id properties), if it extends a join-entity helper without the corresponding DAO interface (a
     *         join-delete-capable helper without {@code Dao}, a CRUD join helper without a CRUD read DAO), or if it extends
     *         a read-only (or non-update) DAO interface together with a write-capable one ({@code Dao}/{@code NonUpdateDao}
     *         or a CRUD/{@code Unchecked} variant) whose operations it forbids
     * @throws UncheckedIOException if an XML SQL mapper file referenced by {@code @SqlSource} cannot be read
     * @throws ParsingException if an XML SQL mapper file referenced by {@code @SqlSource} is not well-formed XML or
     *         does not have {@code <sqlMapper>} as its root element
     * @throws UnsupportedOperationException if a DAO method uses an unsupported annotation configuration, an
     *         incompatible return type for the declared {@link QueryOperation}, or a feature not yet enabled
     *         (e.g., cache on a non-cacheable interface that supports update/delete operations, or a
     *         {@code RowMapper}/{@code ResultExtractor} parameter on a custom {@code @Query} method), if a parameter
     *         carries more than one SQL fragment annotation ({@code @SqlFragment}, {@code @SqlFragmentList},
     *         {@code @BindList}), if a method with {@code injectCurrentTimeParameters} enabled and named SQL (including a
     *         named procedure call; a procedure call with positional {@code ?} parameters is not checked) binds a reserved system-time parameter
     *         ({@code @Bind("now")}, {@code @Bind("sysTime")} or {@code @Bind("sysDate")}), if
     *         {@code @Cache} declares a negative {@code capacity} or {@code evictDelayMillis}, or if an enabled
     *         {@code @RefreshCache} has no enabled {@code @CacheResult} to refresh
     * @throws IllegalStateException if generated join SQL for a {@code @JoinedBy} property lacks a clause required to
     *         build the join query plans
     */
    @SuppressWarnings("rawtypes")
    static <TD extends DaoBase> TD createDao(final Class<TD> daoInterface, final String targetTableName, final javax.sql.DataSource ds, final Dsl dsl,
            final SqlMapper sqlMapper, final Jdbc.DaoCache inputDaoCache, final Executor executor)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, UnsupportedOperationException, IllegalStateException {
        return getOrCreateDao(daoInterface, targetTableName, ds, dsl, dsl, sqlMapper, inputDaoCache, executor);
    }

    /**
     * Standard parameterized dialects share their canonical DSL with the default factory and creation options.
     * For a custom dialect, {@code Dsl.forDialect} creates a new object on every call. Use the dialect configuration
     * as the bounded proxy pool's key so a second, unbounded DSL pool need not retain its handler or tokenizer.
     */
    @SuppressWarnings("rawtypes")
    static <TD extends DaoBase> TD createDaoForDialect(final Class<TD> daoInterface, final javax.sql.DataSource ds, final SqlDialect dialect,
            final Executor executor) {
        final Dsl dsl = Dsl.forDialect(dialect);
        final Object dslKey = dsl == Dsl.PSC || dsl == Dsl.PAC || dsl == Dsl.PLC || dsl == Dsl.PSB ? dsl : dialect;
        return getOrCreateDao(daoInterface, null, ds, dsl, dslKey, null, null, executor);
    }

    /**
     * Built-in DAO methods declare property names as {@code Collection<String>} but the proxy receives an {@code Object[]}.
     * Keep the erased cast at that boundary so builders and validators can read the original collection without a copy.
     */
    @SuppressWarnings("unchecked")
    private static Collection<String> propertyNamesArgument(final Object argument) {
        return (Collection<String>) argument;
    }

    @SuppressWarnings({ "rawtypes", "null", "resource" })
    private static <TD extends DaoBase> TD getOrCreateDao(final Class<TD> daoInterface, final String targetTableName, final javax.sql.DataSource ds,
            final Dsl dsl, final Object dslKey, final SqlMapper sqlMapper, final Jdbc.DaoCache inputDaoCache, final Executor executor) {
        N.checkArgNotNull(daoInterface, cs.daoInterface);
        N.checkArgument(daoInterface.isInterface(), "'daoInterface' must be an interface. It can't be {}", daoInterface);
        if (!DaoBase.class.isAssignableFrom(daoInterface)) {
            if (DaoUtil.isJoinEntityReadOps(daoInterface)) {
                throw new IllegalArgumentException("Dao interface: " + ClassUtil.getCanonicalClassName(daoInterface)
                        + " extending JoinEntityHelper/CrudJoinEntityHelper must also extend a corresponding read Dao interface"
                        + " (e.g. Dao/CrudDao or ReadOnlyDao/ReadOnlyCrudDao)");
            }

            throw new IllegalArgumentException("'daoInterface' must extend DaoBase. It can't be " + daoInterface);
        }
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotNull(dsl, cs.dsl);
        N.checkArgument(dsl.sqlDialect().sqlPolicy() == null || dsl.sqlDialect().sqlPolicy() == SqlPolicy.PARAMETERIZED_SQL,
                "'dsl.sqlDialect.sqlPolicy' must be null or SqlPolicy.PARAMETERIZED_SQL. It can't be {}", dsl.sqlDialect().sqlPolicy());

        final Logger daoLogger = LoggerFactory.getLogger(daoInterface);
        final String daoClassName = ClassUtil.getCanonicalClassName(daoInterface);
        final DaoCacheKey daoCacheKey = new DaoCacheKey(daoInterface, targetTableName, ds, dslKey, sqlMapper, inputDaoCache, executor);

        final PooledDao pooledDaoInstance = daoPool.get(daoCacheKey);

        if (pooledDaoInstance != null) {
            markRecentlyUsed(pooledDaoInstance);

            JdbcUtil.logSafely(() -> {
                if (daoLogger.isDebugEnabled()) {
                    daoLogger.debug("Reusing cached Dao proxy(interface={}, targetTableName={}, dataSourceId={})", daoClassName, targetTableName,
                            System.identityHashCode(ds));
                }
            });

            return daoInterface.cast(pooledDaoInstance.dao);
        }

        // Identity of this proxy in DAO result-cache keys (see JdbcUtil.createCacheKey). Unique per proxy, so it also tells
        // apart proxies of the same interface created for different DataSources or SQL mappers that share one cache.
        final String daoId = daoInterface.getSimpleName() + "@" + daoIdSequence.incrementAndGet();

        JdbcUtil.logSafely(() -> {
            if (daoLogger.isDebugEnabled()) {
                daoLogger.debug("Creating Dao proxy(interface={}, targetTableName={}, dataSourceId={}, dsl={}, sqlMapperId={}, daoCacheId={}, executorId={})",
                        daoClassName, targetTableName, System.identityHashCode(ds), System.identityHashCode(dsl),
                        sqlMapper == null ? null : System.identityHashCode(sqlMapper), inputDaoCache == null ? null : System.identityHashCode(inputDaoCache),
                        executor == null ? null : System.identityHashCode(executor));
            }
        });

        @SuppressWarnings("UnnecessaryLocalVariable")
        final javax.sql.DataSource primaryDataSource = ds;
        // The data source the DAO's statements run on, for the checks of the transaction they run in (the result caches kept
        // out of it, the generated IDs it puts back): a DAO interface may override dataSource() with a default method, which
        // the statements honour (they run on proxy.dataSource()); otherwise the DAO's own, without a call through the proxy.
        // Join DAO selection also uses this data source: selecting by the construction-time source could route child
        // reads and deletes to another database when the source DAO overrides dataSource().
        // WHY: those checks used the DAO's own data source while the statements ran on the overriding one.
        final boolean dataSourceOverridden = isDataSourceOverridden(daoInterface);
        final boolean targetEntityClassOverridden = isTargetEntityClassOverridden(daoInterface);
        final Function<DaoBase, javax.sql.DataSource> workDataSourceOf = dataSourceOverridden ? proxy -> {
            final javax.sql.DataSource pinned = DaoUtil.pinnedDataSource(proxy);
            return pinned != null ? pinned : proxy.dataSource();
        } : proxy -> primaryDataSource;
        final CacheIdentityTokens<javax.sql.DataSource> routedCacheIds = dataSourceOverridden ? new CacheIdentityTokens<>(daoId) : null;

        final boolean isUncheckedDao = DaoUtil.isUncheckedReadOps(daoInterface);
        final boolean isCrudDao = DaoUtil.isCrudReadOps(daoInterface);
        final boolean joinEntityReads = DaoUtil.isJoinEntityReadOps(daoInterface);
        final boolean cacheableDao = DaoUtil.isCacheable(daoInterface);
        // Restriction level for centralizing the prepareQuery/prepareNamedQuery SQL-kind gate (formerly per-method overrides in ReadOnlyDao/NonUpdateDao).
        final boolean isReadOnlyDao = ReadOnlyDao.class.isAssignableFrom(daoInterface);
        final boolean isNonUpdateDao = !isReadOnlyDao && NonUpdateDao.class.isAssignableFrom(daoInterface);

        // A restriction level combined with a capability it forbids would otherwise let the restriction win silently: raw SQL
        // gated to SELECT (or SELECT/INSERT) and the built-in INSERT SQL not generated, while the write methods stay on the type.
        if ((isReadOnlyDao && (Dao.class.isAssignableFrom(daoInterface) || NonUpdateDao.class.isAssignableFrom(daoInterface)))
                || (isNonUpdateDao && Dao.class.isAssignableFrom(daoInterface))) {
            throw new IllegalArgumentException(
                    "Dao interface: " + daoClassName + " extends both " + (isReadOnlyDao ? "ReadOnlyDao (read-only)" : "NonUpdateDao (no update/delete)")
                            + " and " + (Dao.class.isAssignableFrom(daoInterface) ? "Dao" : "NonUpdateDao")
                            + ", whose write operations it forbids. Extend only the interfaces of one restriction level");
        }

        final List<Class<?>> allInterfaces = Stream.of(ClassUtil.getAllInterfaces(daoInterface)).prepend(daoInterface).toList();

        final SqlMapper newSqlMapper = sqlMapper == null ? new SqlMapper() : sqlMapper.copy();

        DaoConfig daoConfigAnno = null;
        for (final Class<?> itf : allInterfaces) {
            if (daoConfigAnno == null) {
                daoConfigAnno = itf.getAnnotation(DaoConfig.class);
            }

            final SqlSource source = itf.getAnnotation(SqlSource.class);
            final String path = source == null ? "" : source.value().trim();
            if (path.isEmpty()) {
                continue;
            }

            final SqlMapper loaded = SqlMapper.loadFrom(path);
            for (final String key : loaded.ids()) {
                if (newSqlMapper.get(key) != null) {
                    throw new IllegalArgumentException("Duplicated sql keys: " + key + " defined in SqlMapper for Dao class: " + daoClassName);
                }
                newSqlMapper.add(key, loaded.get(key), loaded.attributes(key));
            }
        }

        final boolean addLimitForSingleQuery = daoConfigAnno != null && daoConfigAnno.addLimitForSingleQuery();
        final boolean callGenerateIdForInsert = daoConfigAnno != null && daoConfigAnno.callGenerateIdForInsertIfIdNotSet();
        final boolean callGenerateIdForInsertWithSql = daoConfigAnno != null && daoConfigAnno.callGenerateIdForInsertWithSqlIfIdNotSet();
        final boolean fetchColumnByEntityClassForDatasetQuery = daoConfigAnno == null || daoConfigAnno.fetchColumnByEntityClassForDatasetQuery();

        // distinct(): a nested interface that is also one of allInterfaces (e.g. UserDao extends Sqls, Sqls.Admin) yields its
        // fields twice, which were then rejected as two fields with the same id.
        final List<Field> daoFields = Stream.of(allInterfaces)
                .flatMapArray(Class::getDeclaredFields)
                .append(Stream.of(allInterfaces).flatMapArray(Class::getDeclaredClasses).flatMapArray(Class::getDeclaredFields))
                .distinct()
                .toList();
        final Map<String, String> sqlScriptMap = Stream.of(daoFields)
                .filter(it -> it.isAnnotationPresent(SqlScript.class))
                .onEach(it -> N.checkArgument(Modifier.isStatic(it.getModifiers()) && Modifier.isFinal(it.getModifiers()) && String.class.equals(it.getType()),
                        "Field annotated with @SqlScript must be static&final String. but {} is not in Dao class {}.", it, daoInterface))
                .onEach(it -> ClassUtil.setAccessibleQuietly(it, true))
                .map(it -> Tuple.of(it.getAnnotation(SqlScript.class), it))
                .map(it -> Tuple.of(Strings.isEmpty(it._1.id()) ? it._2.getName() : it._1.id(), it._2))
                .onEach(it -> N.checkArgument(Strings.isNotEmpty(it._1) && !Strings.containsWhitespace(it._1),
                        "Sql id {} is empty or contains whitespace characters defined by field in Dao class {}.", it._1, daoInterface))
                .distinctBy(it -> it._1, (a, b) -> {
                    throw new IllegalArgumentException(
                            "Two fields annotated with @SqlScript have the same id (or name): " + a + "," + b + " in Dao class: " + daoClassName);
                })
                .toMap(it -> it._1, Fn.ff(it -> {
                    final String script = (String) it._2.get(null);

                    // WHY: a null script failed later, in ParsedSql.parse, with a message naming neither the field nor the DAO.
                    if (script == null) {
                        throw new IllegalArgumentException("Field annotated with @SqlScript must not be null: " + it._2 + " in Dao class " + daoInterface);
                    }

                    return script;
                }));

        if (N.notEmpty(sqlScriptMap)) {
            JdbcUtil.logSafely(() -> {
                if (daoLogger.isInfoEnabled()) {
                    daoLogger.info("Embedded SQL scripts defined for Dao interface(interface={}, count={})", daoClassName, sqlScriptMap.size());
                }

                if (daoLogger.isDebugEnabled()) {
                    sqlScriptMap.forEach((key, value) -> daoLogger.debug("Embedded SQL script(interface={}, id={}, sql={})", daoClassName, key, value));
                }
            });
        }

        if (!N.disjoint(newSqlMapper.ids(), sqlScriptMap.keySet())) {
            throw new IllegalArgumentException("Duplicated sql keys: " + N.commonSet(newSqlMapper.ids(), sqlScriptMap.keySet())
                    + " defined by both SqlMapper and SqlScript for Dao interface: " + daoClassName);
        }

        for (final Map.Entry<String, String> entry : sqlScriptMap.entrySet()) {
            newSqlMapper.add(entry.getKey(), ParsedSql.parse(entry.getValue()));
        }

        if (Stream.of(newSqlMapper.ids()).anyMatch(key -> !RegExUtil.JAVA_IDENTIFIER_MATCHER.matcher(key).matches())) {
            throw new IllegalArgumentException(
                    "Invalid query identifiers for DAO interface: " + daoClassName + ". Query IDs don't match Java identifier specification: "
                            + Stream.of(newSqlMapper.ids()).filter(key -> !RegExUtil.JAVA_IDENTIFIER_MATCHER.matcher(key).matches()).toList());
        }

        final Map<TypeVariable<?>, Type> daoTypeBindings = collectDaoTypeBindings(daoInterface);
        final Class<?> idClass = isCrudDao ? resolveIdClass(allInterfaces, daoTypeBindings, daoClassName) : null;
        final Type entityType = resolveBoundType(DaoBase.class.getTypeParameters()[0], daoTypeBindings);

        if (!(entityType instanceof final Class<?> entityClass)) {
            throw new IllegalArgumentException("Failed to resolve entity generic type parameter for DAO interface: " + daoClassName);
        }

        if (!Beans.isBeanClass(entityClass)) {
            throw new IllegalArgumentException(
                    "Entity Type parameter of Dao interface must be an entity class with getter/setter methods. Can't be: " + entityClass);
        }

        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        if (joinEntityReads && entityInfo.propInfoList.stream().noneMatch(it -> it.isSubEntity)) {
            throw new IllegalArgumentException(
                    "Dao interface: " + daoClassName + " extends JoinEntityHelper, but the entity class: " + entityClass + " has no sub-entity properties.");
        }

        final List<String> idPropNameList = QueryUtil.idPropNames(entityClass);
        if (isCrudDao) {
            validateIdClass(entityInfo, idClass, idPropNameList, daoClassName);
        }

        // WHY deduplicate + alias: previously every super-interface method AND javac synthetic bridge method got its
        // own invoker entry. That crashed abstract parent template methods overridden in child DAOs, broke covariant
        // @Query overrides invoked via super-interface references, caused bridge double-interception (breaking
        // externalCallsOnly), and let shadowed methods poison hasCacheResult or duplicate MethodHandler.resolve.
        final List<Method> allDeclaredMethods = Stream.of(allInterfaces)
                .reversed()
                .distinct()
                .flatMapArray(Class::getDeclaredMethods)
                .filter(m -> Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()))
                .toList();

        final Map<MethodSignatureKey, Method> effectiveByKey = new LinkedHashMap<>();
        final Map<MethodSignatureKey, List<Method>> aliasesByKey = new HashMap<>();
        final List<Method> bridgeAndSyntheticMethods = new ArrayList<>();

        for (final Method candidate : allDeclaredMethods) {
            if (candidate.isBridge() || candidate.isSynthetic()) {
                bridgeAndSyntheticMethods.add(candidate);
                continue;
            }

            final MethodSignatureKey key = MethodSignatureKey.of(candidate, daoTypeBindings);
            final Method existing = effectiveByKey.get(key);

            if (existing == null) {
                effectiveByKey.put(key, candidate);
            } else if (isMoreSpecificOverride(candidate, existing)) {
                effectiveByKey.put(key, candidate);
                aliasesByKey.computeIfAbsent(key, k -> new ArrayList<>(2)).add(existing);
            } else {
                aliasesByKey.computeIfAbsent(key, k -> new ArrayList<>(2)).add(candidate);
            }
        }

        final Map<MethodSignatureKey, Method> winnerByErasedKey = HashMap.newHashMap(allDeclaredMethods.size());
        final Map<Method, List<Method>> aliasesByWinner = new java.util.IdentityHashMap<>();
        // Names of the methods the application declares itself: overrides, re-declarations and custom queries.
        final Set<String> applicationMethodNames = new HashSet<>();

        for (final Method winner : effectiveByKey.values()) {
            winnerByErasedKey.put(MethodSignatureKey.erased(winner), winner);
            final Class<?> winnerClass = winner.getDeclaringClass();
            if (!DaoUtil.isDaoOperationDeclaringClass(winnerClass) && !DaoUtil.isCrudDaoOperationDeclaringClass(winnerClass)
                    && !DaoUtil.isJoinEntityHelperDeclaringClass(winnerClass)) {
                applicationMethodNames.add(winner.getName());
            }
        }

        for (final Map.Entry<MethodSignatureKey, Method> entry : effectiveByKey.entrySet()) {
            final Method winner = entry.getValue();
            final List<Method> aliases = aliasesByKey.get(entry.getKey());

            if (aliases != null) {
                aliasesByWinner.put(winner, aliases);
                for (final Method shadowed : aliases) {
                    winnerByErasedKey.putIfAbsent(MethodSignatureKey.erased(shadowed), winner);
                }
            }
        }

        for (final Method bridge : bridgeAndSyntheticMethods) {
            Method target = effectiveByKey.get(MethodSignatureKey.of(bridge, daoTypeBindings));
            if (target == null) {
                target = winnerByErasedKey.get(MethodSignatureKey.erased(bridge));
            }
            if (target == null) {
                final Class<?> bridgeDecl = bridge.getDeclaringClass();
                final Class<?>[] bridgeParams = bridge.getParameterTypes();
                Method matched = null;

                for (final Method candidate : effectiveByKey.values()) {
                    if (candidate.getDeclaringClass() == bridgeDecl && candidate.getName().equals(bridge.getName())
                            && candidate.getParameterCount() == bridgeParams.length && bridge.getReturnType().isAssignableFrom(candidate.getReturnType())) {
                        final Class<?>[] candParams = candidate.getParameterTypes();
                        boolean compatible = true;

                        for (int p = 0; p < bridgeParams.length; p++) {
                            if (!bridgeParams[p].isAssignableFrom(candParams[p])) {
                                compatible = false;
                                break;
                            }
                        }

                        if (compatible) {
                            if (matched != null) {
                                matched = null;
                                break;
                            }
                            matched = candidate;
                        }
                    }
                }

                target = matched;
            }

            if (target != null) {
                aliasesByWinner.computeIfAbsent(target, k -> new ArrayList<>(2)).add(bridge);
            }
        }

        final Collection<Method> sqlMethods = effectiveByKey.values();

        final Map<Method, Throwables.BiFunction<DaoBase, Object[], ?, Throwable>> methodInvokerMap = HashMap.newHashMap(allDeclaredMethods.size());

        final SqlDialect sqlDialect = dsl.sqlDialect();
        // SQL Server renders LIMIT as OFFSET/FETCH, whose grammar requires ORDER BY: best-effort
        // framework limits (addLimitForSingleQuery) must be skipped when the condition has no ORDER BY.
        final boolean limitRequiresOrderBy = sqlDialect.productInfo() != null && sqlDialect.productInfo().isSQLServer();
        final NamingPolicy namingPolicy = sqlDialect.namingPolicy() == null ? NamingPolicy.SNAKE_CASE : sqlDialect.namingPolicy();
        final QueryLimits limits = new QueryLimits(addLimitForSingleQuery, limitRequiresOrderBy,
                sqlDialect.productInfo() == null ? null : RowSyntax.of(sqlDialect.productInfo(), DialectSource.CONFIGURED),
                sqlDialect.productInfo() == null ? new AtomicReference<>() : null,
                namingPolicy == NamingPolicy.SCREAMING_SNAKE_CASE ? LiteralContext.UPPER_COLUMN : LiteralContext.COLUMN);
        final Dsl parameterizedDsl = parameterizedDsl(dsl);
        final Dsl namedDsl = namedDsl(dsl);

        final String tableName = getTableName(entityClass, entityInfo, namingPolicy, targetTableName);
        final int tableGeneration = CacheGenerations.slotOf(tableName);
        final String cacheTableKey = tableCacheKey(tableName);
        final boolean hasJoinedByProperties = entityInfo.propInfoList.stream().anyMatch(propInfo -> propInfo.isAnnotationPresent(JoinedBy.class));
        final Collection<String> defaultSelectPropNames = hasJoinedByProperties ? JdbcUtil.getSelectPropNames(entityClass) : null;
        final Collection<String> defaultInsertPropNames = hasJoinedByProperties && !isReadOnlyDao ? JdbcUtil.getInsertPropNames(entityClass) : null;

        final boolean isEntityId = idClass != null && EntityId.class.isAssignableFrom(idClass);
        final BeanInfo idBeanInfo = idPropNameList.size() > 1 && (Beans.isBeanClass(idClass) || Beans.isRecordClass(idClass)) ? ParserUtil.getBeanInfo(idClass)
                : null;

        final Function<Condition, SqlBuilder.SP> selectFromSqlBuilderFunc = cond -> hasJoinedByProperties
                ? parameterizedDsl.select(defaultSelectPropNames).from(tableName, entityClass).append(cond).build()
                : parameterizedDsl.select(entityClass).from(tableName).append(cond).build();

        // count(Condition) counts the records the condition matches. Its LIMIT/OFFSET and ORDER BY would otherwise apply to
        // the single aggregate row: an OFFSET skips that row (so the count became 0), and ORDER BY next to an aggregate is
        // rejected by strict databases. Both are dropped unless GROUP BY is present (one row per group, so they are meaningful).
        // The same applies to such clauses trailing a literal expression used as (or as the WHERE of) the condition.
        final BiFunction<DaoBase<?, ?>, Condition, Condition> countCondFunc = (proxy, cond) -> {
            if (cond instanceof Limit || cond instanceof OrderBy) {
                return Criteria.builder().build();
            } else if (cond instanceof final Criteria criteria) {
                if (criteria.groupBy() != null) {
                    return cond;
                }

                final SqlExpression whereExpr = literalPredicate(criteria);
                final SqlExpression strippedWhereExpr = whereExpr == null ? null : limits.forCount(proxy, whereExpr);

                if (criteria.limit() == null && criteria.orderBy() == null && strippedWhereExpr == whereExpr) {
                    return cond;
                }

                final Criteria.Builder builder = Criteria.builder().selectModifier(criteria.selectModifier());

                for (final Condition clause : criteria.conditions()) {
                    if (clause instanceof Limit || clause instanceof OrderBy) {
                        continue;
                    } else if (whereExpr != null && clause instanceof Where) {
                        if (strippedWhereExpr != null) {
                            builder.add(strippedWhereExpr == whereExpr ? clause : Filters.where(strippedWhereExpr));
                        }
                    } else {
                        builder.add(clause);
                    }
                }

                return builder.build();
            }

            final SqlExpression expr = literalPredicate(cond);
            if (expr == null) {
                return cond;
            }
            final SqlExpression stripped = limits.forCount(proxy, expr);
            return stripped == expr ? cond : stripped == null ? Criteria.builder().build() : withPredicate(cond, stripped);
        };

        final BiFunction<String, Condition, SP> singleQuerySqlBuilderFunc = (name,
                cond) -> MappedSelect.column(parameterizedDsl, entityInfo, name).from(tableName, entityClass).append(cond).build();

        final BiFunction<String, Condition, SP> singleQueryByIdSqlBuilderFunc = (name,
                cond) -> MappedSelect.column(namedDsl, entityInfo, name).from(tableName, entityClass).append(cond).build();

        // A join or batch lookup can recognize an ID by its column spelling. Render the same mapped
        // property here so the source SELECT actually reads the column the row mapper expects.
        final Function<SqlBuilder, SqlBuilder> selectFrom = sb -> sb.from(tableName, entityClass);
        final BiFunction<Collection<String>, Condition, SP> selectSqlBuilderFunc = (names, cond) -> N.isEmpty(names) ? selectFromSqlBuilderFunc.apply(cond)
                : MappedSelect.build(parameterizedDsl, entityInfo, names, selectFrom, sb -> sb.append(cond).build());
        final DaoStreams streams = new DaoStreams(dataSourceOverridden, limits, selectSqlBuilderFunc);

        final BiFunction<Collection<String>, Condition, SP> namedSelectSqlBuilderFunc = (names, cond) -> N.isEmpty(names)
                ? (hasJoinedByProperties ? namedDsl.select(defaultSelectPropNames).from(tableName, entityClass) : namedDsl.select(entityClass).from(tableName))
                        .append(cond)
                        .build()
                : MappedSelect.build(namedDsl, entityInfo, names, selectFrom, sb -> sb.append(cond).build());

        final Function<Collection<String>, SqlBuilder> namedInsertSqlBuilderFunc = propNamesToInsert -> N.isEmpty(propNamesToInsert)
                ? (hasJoinedByProperties ? namedDsl.insert(defaultInsertPropNames).into(tableName, entityClass) : namedDsl.insert(entityClass).into(tableName))
                : namedDsl.insert(propNamesToInsert).into(tableName, entityClass);

        final BiFunction<String, Class<?>, SqlBuilder> parameterizedUpdateFunc = parameterizedDsl::update;

        final BiFunction<String, Class<?>, SqlBuilder> parameterizedDeleteFromFunc = parameterizedDsl::deleteFrom;

        final BiFunction<String, Class<?>, SqlBuilder> namedUpdateFunc = namedDsl::update;

        final boolean isNoId = idPropNameList.isEmpty();
        final Set<String> idPropNameSet = N.newHashSet(idPropNameList);
        final String oneIdPropName = isNoId ? null : idPropNameList.getFirst();
        final PropInfo idPropInfo = isNoId ? null : entityInfo.getPropInfo(oneIdPropName);
        final boolean isOneId = idPropNameList.size() == 1;
        final Condition idCond = !isCrudDao ? null : isOneId ? Filters.eq(oneIdPropName) : Filters.and(Stream.of(idPropNameList).map(Filters::eq).toList());
        // A bean/record id is matched on the id properties only, as idParamSetter (getOrNull/exists/deleteById) and batchGet do:
        // Filters.allEqual(id) used every property of the id object, so e.g. with the entity class as the ID type its non-id
        // properties joined the WHERE clause of update(Map, id) and the row was missed. Like idParamSetter, the id values are
        // bound with the id properties' types (the entity's for a single id or an EntityId, the ID class's own for a bean/record
        // id, exactly as idParamSetter does), so an id with a custom @Type (e.g. an enum stored as its ordinal) matches.
        final Function<Object, Condition> id2CondFunc = isNoId || idClass == null ? null
                : (isOneId ? id -> Filters.eq(oneIdPropName, DaoUtil.TypedParameter.of(id, idPropInfo))
                        : (isEntityId ? id -> Filters.and(Stream.of(idPropNameList)
                                .map(idName -> Filters.eq(idName, DaoUtil.TypedParameter.of(((EntityId) id).get(idName), entityInfo.getPropInfo(idName))))
                                .toList()) : id -> Filters.and(Stream.of(idPropNameList).map(idName -> {
                                    final PropInfo propInfo = idBeanInfo.getPropInfo(idName);

                                    return Filters.eq(idName, DaoUtil.TypedParameter.of(propInfo.getPropValue(id), propInfo));
                                }).toList())));

        // Only CRUD facades issue by-ID statements. A read-only view may not even have an insertable column.
        final ParsedSql namedGetByIdSQL = isCrudDao ? ParsedSql.parse(namedSelectSqlBuilderFunc.apply(null, idCond).query()) : null;
        final ParsedSql namedExistsByIdSQL = isCrudDao ? ParsedSql.parse(namedDsl.select(_1).from(tableName, entityClass).where(idCond).build().query()) : null;
        final ParsedSql namedInsertWithIdSQL;
        final ParsedSql namedInsertWithoutIdSQL;

        if (isReadOnlyDao) {
            namedInsertWithIdSQL = null;
            namedInsertWithoutIdSQL = null;
        } else {
            namedInsertWithIdSQL = ParsedSql.parse(namedInsertSqlBuilderFunc.apply(null).build().query());
            final Collection<String> withoutId = isNoId ? List.of() : JdbcUtil.getInsertPropNames(entityClass, idPropNameSet);

            namedInsertWithoutIdSQL = withoutId.isEmpty() ? namedInsertWithIdSQL
                    : ParsedSql.parse(hasJoinedByProperties ? namedInsertSqlBuilderFunc.apply(withoutId).build().query()
                            : namedDsl.insert(entityClass, idPropNameSet).into(tableName).build().query());
        }

        final ParsedSql namedUpdateByIdSQL;
        final ParsedSql namedDeleteByIdSQL;

        if (isCrudDao && !isReadOnlyDao && !isNonUpdateDao) {
            final Collection<String> toUpdate = JdbcUtil.getUpdatePropNames(entityClass, idPropNameSet);
            namedUpdateByIdSQL = toUpdate.isEmpty() ? null
                    : ParsedSql.parse(namedDsl.update(tableName, entityClass).set(toUpdate).where(idCond).build().query());
            namedDeleteByIdSQL = ParsedSql.parse(namedDsl.deleteFrom(tableName, entityClass).where(idCond).build().query());
        } else {
            namedUpdateByIdSQL = null;
            namedDeleteByIdSQL = null;
        }

        final ImmutableMap<String, String> propColumnNameMap = QueryUtil.propToColumnNameMap(entityClass, namingPolicy);

        final String[] generatedKeyColumnNames = isNoId ? N.EMPTY_STRING_ARRAY
                : (isOneId ? Array.of(propColumnNameMap.get(oneIdPropName))
                        : Stream.of(idPropNameList).map(propColumnNameMap::get).toArray(IntFunctions.ofStringArray()));

        // A non-CRUD DAO declares no ID type, so a composite ID is represented as an EntityId: building it as an
        // instance of the (missing) ID class would fail in save/batchSave with a NullPointerException.
        final boolean isCompositeIdAsEntityId = isEntityId || (idClass == null && !isNoId && !isOneId);

        final Tuple3<Jdbc.BiRowMapper<Object>, Function<Object, Object>, BiConsumer<Object, Object>> tp3 = JdbcUtil.getIdGeneratorGetterSetter(daoInterface,
                entityClass, namingPolicy, isCompositeIdAsEntityId && idClass == null ? EntityId.class : idClass);

        final Holder<Jdbc.BiRowMapper<Object>> idExtractorHolder = new Holder<>();
        final Jdbc.BiRowMapper<Object> idExtractor = tp3._1;
        final Function<Object, Object> idGetter = tp3._2;
        final BiConsumer<Object, Object> idSetter = tp3._3;

        final Predicate<Object> hasDefaultId = defaultIdProperties(entityInfo, idPropNameList);
        final Predicate<Object> isDefaultIdTester;
        if (isNoId) {
            isDefaultIdTester = id -> true;
        } else if (isOneId || isCompositeIdAsEntityId) {
            isDefaultIdTester = JdbcUtil::isDefaultIdPropValue;
        } else if (idBeanInfo != null) {
            // A partial generated key is an EntityId, even when the complete key is a bean or record.
            final Predicate<Object> allComponentsDefault = defaultIdProperties(idBeanInfo, idPropNameList);
            isDefaultIdTester = id -> id == null || (id instanceof EntityId ? JdbcUtil.isDefaultIdPropValue(id) : allComponentsDefault.test(id));
        } else {
            isDefaultIdTester = id -> {
                throw new IllegalStateException("ID class " + idClass + " is not a bean class and cannot be used for composite ID");
            };
        }

        final EntityInserts entityInserts = isCrudDao && !isReadOnlyDao
                ? new EntityInserts(entityInfo, idPropNameList, idGetter, idSetter, hasDefaultId, isDefaultIdTester, generatedKeyColumnNames,
                        namedInsertWithIdSQL, namedInsertWithoutIdSQL, daoLogger, dataSourceOverridden)
                : null;

        final Jdbc.BiParametersSetter<NamedQuery, Object> idParamSetter = isOneId ? (pq, id) -> pq.setObject(oneIdPropName, id, idPropInfo.dbType)
                : (isEntityId ? (pq, id) -> {
                    N.checkArgNotNull(id, cs.id);

                    final EntityId entityId = (EntityId) id;
                    PropInfo propInfo = null;

                    for (final String idName : idPropNameList) {
                        propInfo = entityInfo.getPropInfo(idName);
                        pq.setObject(idName, entityId.get(idName), propInfo.dbType);
                    }
                } : (pq, id) -> {
                    if (idBeanInfo == null) {
                        throw new IllegalStateException("ID class " + idClass + " is not a bean class and cannot be used for composite ID");
                    }

                    N.checkArgNotNull(id, cs.id);

                    PropInfo propInfo = null;

                    for (final String idName : idPropNameList) {
                        propInfo = idBeanInfo.getPropInfo(idName);
                        pq.setObject(idName, propInfo.getPropValue(id), propInfo.dbType);
                    }
                });

        final Jdbc.BiParametersSetter<NamedQuery, Object> idParamSetterByEntity = isOneId ? (pq, entity) -> {
            N.checkArgNotNull(entity, cs.entity);
            pq.setObject(oneIdPropName, idPropInfo.getPropValue(entity), idPropInfo.dbType);
        } : (pq, entity) -> pq.settParameters(entity, objParamsSetter);

        // Every type-level @CacheResult/@RefreshCache/@SqlLogEnabled/@PerfLog, in interface order (the DAO interface first):
        // a method uses the first one whose filter matches its name (see compileMethodNameFilter for the regex compilation).
        final List<Tuple2<CacheResult, Predicate<String>>> daoClassCacheResultAnnos = new ArrayList<>(1);
        final List<Tuple2<RefreshCache, Predicate<String>>> daoClassRefreshCacheAnnos = new ArrayList<>(1);
        final List<Tuple2<SqlLogEnabled, Predicate<String>>> daoClassSqlLogAnnos = new ArrayList<>(1);
        final List<Tuple2<PerfLog, Predicate<String>>> daoClassPerfLogAnnos = new ArrayList<>(1);
        com.landawn.abacus.jdbc.annotation.Cache tmpDaoClassCacheAnno = null;

        for (final Class<?> itf : allInterfaces) {
            for (final Annotation anno : itf.getAnnotations()) {
                if (anno instanceof final CacheResult cr) {
                    daoClassCacheResultAnnos.add(Tuple.of(cr, compileMethodNameFilter(cr.filter())));
                } else if (anno instanceof final RefreshCache rc) {
                    daoClassRefreshCacheAnnos.add(Tuple.of(rc, compileMethodNameFilter(rc.filter())));
                } else if (anno instanceof final SqlLogEnabled sl) {
                    daoClassSqlLogAnnos.add(Tuple.of(sl, compileMethodNameFilter(sl.filter())));
                } else if (anno instanceof final PerfLog pl) {
                    daoClassPerfLogAnnos.add(Tuple.of(pl, compileMethodNameFilter(pl.filter())));
                } else if (tmpDaoClassCacheAnno == null && anno instanceof final com.landawn.abacus.jdbc.annotation.Cache ca) {
                    tmpDaoClassCacheAnno = ca;
                }
            }
        }

        boolean hasCacheResult = false;
        boolean hasRefreshCache = false;

        final List<Tuple2<Handler, Predicate<String>>> daoClassHandlerList = Stream.of(allInterfaces)
                .reversed()
                .flatMapArray(type -> type.getAnnotationsByType(Handler.class))
                .map(h -> Tuple.of(h, compileMethodNameFilter(h.filter())))
                .toList();
        // Whether application code can receive the arguments of a nested call to the named method: its own
        // override or re-declaration (and the method-level handlers on it), or a class-level handler that also
        // runs for nested calls.
        final Predicate<String> nestedCallObserved = name -> applicationMethodNames.contains(name)
                || N.anyMatch(daoClassHandlerList, entry -> !entry._1.externalCallsOnly() && entry._2.test(name));

        final Map<String, LocalHandler> daoClassHandlerMap = Stream.of(daoFields)
                .filter(it -> Jdbc.Handler.class.isAssignableFrom(it.getType()))
                .onEach(it -> N.checkArgument(Modifier.isStatic(it.getModifiers()) && Modifier.isFinal(it.getModifiers()),
                        "Handler Fields defined in Dao declared classes must be static&final Handler. but {} is not in Dao class {}.", it, daoInterface))
                .onEach(it -> ClassUtil.setAccessibleQuietly(it, true))
                .distinctBy(Field::getName, (a, b) -> {
                    throw new IllegalArgumentException("Two Handler fields have the same id (or name): " + a + "," + b + " in Dao class: " + daoClassName);
                })
                .toMap(Field::getName, Fn.ff(it -> {
                    final Jdbc.Handler<?> handler = (Jdbc.Handler<?>) it.get(null);

                    // WHY: a null field was registered as the handler of its name, so a @Handler(qualifier) naming it failed with
                    // the misleading "No handler found/registered", and one no method named was accepted silently.
                    if (handler == null) {
                        throw new IllegalArgumentException("Handler field must not be null: " + it + " in Dao class " + daoInterface);
                    }

                    return new LocalHandler(handler, Fn.memoize(() -> handlerProxyType(it.getGenericType())));
                }));

        final com.landawn.abacus.jdbc.annotation.Cache daoClassCacheAnno = tmpDaoClassCacheAnno;

        if (!cacheableDao
                && (!daoClassCacheResultAnnos.isEmpty() || !daoClassRefreshCacheAnnos.isEmpty() || inputDaoCache != null || daoClassCacheAnno != null)) {
            throw new UnsupportedOperationException(
                    "Cache is only supported for Cacheable DAOs (NonUpdate/ReadOnly and their Unchecked variants), not supported for Dao interface: "
                            + daoClassName);
        }

        final int capacity = daoClassCacheAnno == null ? JdbcUtil.DEFAULT_CACHE_CAPACITY : daoClassCacheAnno.capacity();
        final long evictDelay = daoClassCacheAnno == null ? JdbcUtil.DEFAULT_CACHE_EVICT_DELAY : daoClassCacheAnno.evictDelayMillis();

        if (daoClassCacheAnno != null && (capacity < 0 || evictDelay < 0)) {
            throw new UnsupportedOperationException("Invalid ('capacity', 'evictDelayMillis'): (" + capacity + ", " + evictDelay
                    + ") (both must be >= 0) in annotation 'Cache' on Dao interface: " + daoClassName);
        }

        // Resolve a custom implementation's (int, long) constructor up front so a missing one still fails DAO initialization
        // here; the cache itself is created only after every other validation has passed (see daoCacheRef).
        final Constructor<? extends Jdbc.DaoCache> daoCacheConstructor = inputDaoCache == null && daoClassCacheAnno != null
                ? ClassUtil.getDeclaredConstructor(daoClassCacheAnno.impl(), int.class, long.class)
                : null;

        if (inputDaoCache == null && daoClassCacheAnno != null && daoCacheConstructor == null) {
            throw new IllegalArgumentException("Cache implementation: " + ClassUtil.getCanonicalClassName(daoClassCacheAnno.impl())
                    + " must declare a constructor (int capacity, long evictDelay) for annotation 'Cache' on Dao interface: " + daoClassName);
        }

        // The default cache rejects zero only on put. Validate before an otherwise successful read
        // can fail, while letting an explicitly supplied map or custom implementation ignore expiration.
        final boolean usesDefaultCache = inputDaoCache != null ? inputDaoCache instanceof Jdbc.DefaultDaoCache
                : daoCacheConstructor == null || daoCacheConstructor.getDeclaringClass() == Jdbc.DefaultDaoCache.class;
        final long minCacheTime = usesDefaultCache ? 1L : 0L;

        // Method invokers read the cache from here on use. A cache created by this method is set only once the DAO can no
        // longer be rejected (right before the proxy is published): creating it up front leaked its pool's shutdown hook and
        // eviction task whenever a later validation rejected the DAO, since nothing could ever close that cache.
        final AtomicReference<Jdbc.DaoCache> daoCacheRef = new AtomicReference<>(inputDaoCache);

        final Set<Method> nonDBOperationSet = new HashSet<>();

        final Map<String, JoinInfo> joinBeanInfo = joinEntityReads ? JoinInfo.getEntityJoinInfo(daoInterface, entityClass, tableName) : null;

        if (joinEntityReads && N.isEmpty(joinBeanInfo)) {
            throw new IllegalArgumentException(
                    "Entity class: " + ClassUtil.getCanonicalClassName(entityClass) + " must have at least one join entity property for its Dao interface: "
                            + ClassUtil.getCanonicalClassName(daoInterface) + " which extends JoinEntityHelper interface");
        }

        // (A JoinEntityHelper without DaoBase never gets here: createDao rejects a non-DaoBase interface up front.)
        if ((DaoUtil.isCrudJoinEntityReadOps(daoInterface) && !isCrudDao)
                || (DaoUtil.isJoinEntityDeleteOps(daoInterface) && !Dao.class.isAssignableFrom(daoInterface))) {
            throw new IllegalArgumentException("Dao interface: " + ClassUtil.getCanonicalClassName(daoInterface)
                    + " extending JoinEntityHelper/CrudJoinEntityHelper must also extend a corresponding read/write Dao interface"
                    + " (e.g. Dao/CrudDao for delete-capable helpers, or ReadOnlyDao/ReadOnlyCrudDao for read-only helpers)");
        }

        // The result extractor creates a fresh row extractor per ResultSet, so both query overloads
        // and pagination can share it even when their projections differ.
        final Jdbc.ResultExtractor<Dataset> entityDatasetExtractor = Jdbc.ResultExtractor.toDataset(entityClass);

        // Handler construction can resolve a Spring bean or depend on the caller's thread context.
        // Finish all method setup on this thread before publishing the read-only dispatch tables.
        for (final Method method : sqlMethods) {
            final Class<?> declaringClass = method.getDeclaringClass();
            final MethodMetadata metadata = MethodMetadata.forMethod(method);
            final boolean isNonDBOperation = metadata.nonDBOperation;
            final String methodName = method.getName();
            final String simpleClassMethodName = metadata.simpleName;
            final String fullClassMethodName = metadata.fullName;
            final List<Method> methodAliases = aliasesByWinner.get(method);
            final Query queryAnno = method.getAnnotation(Query.class);

            // Built-in dispatch matches erased signatures. Custom @Query parameters need their bound types for
            // bean and collection binding, even if the declaring interface is in the same package as the built-ins.
            // If a sub-interface re-declares a built-in DAO method abstractly without @Query (e.g. to attach
            // @CacheResult/@Transactional/@Handler), dispatch it through the built-in super-interface declaration.
            Method builtInAlias = null;
            final boolean directDaoOp = DaoUtil.isDaoOperationDeclaringClass(declaringClass);
            final boolean directCrudOp = DaoUtil.isCrudDaoOperationDeclaringClass(declaringClass);
            final boolean directJoinOp = DaoUtil.isJoinEntityHelperDeclaringClass(declaringClass);

            if (!directDaoOp && !directCrudOp && !directJoinOp && queryAnno == null && methodAliases != null) {
                for (final Method alias : methodAliases) {
                    if (!alias.isBridge() && !alias.isSynthetic()) {
                        final Class<?> aliasDecl = alias.getDeclaringClass();
                        if (DaoUtil.isDaoOperationDeclaringClass(aliasDecl) || DaoUtil.isCrudDaoOperationDeclaringClass(aliasDecl)
                                || DaoUtil.isJoinEntityHelperDeclaringClass(aliasDecl)) {
                            if (builtInAlias == null || isMoreSpecificOverride(alias, builtInAlias)) {
                                builtInAlias = alias;
                            }
                        }
                    }
                }
            }

            // An application default can call the built-in body directly through Interface.super.
            // Preserve its own dispatch and transaction policy, but apply the inherited cache rules.
            final Method builtInMethod = metadata.defaultHandle == null ? builtInAlias : null;
            final Class<?> effectiveDeclaringClass = builtInMethod != null ? builtInMethod.getDeclaringClass() : declaringClass;
            final boolean daoOperation = directDaoOp || (builtInMethod != null && DaoUtil.isDaoOperationDeclaringClass(effectiveDeclaringClass));
            final boolean crudOperation = directCrudOp || (builtInMethod != null && DaoUtil.isCrudDaoOperationDeclaringClass(effectiveDeclaringClass));
            final boolean joinOperation = directJoinOp || (builtInMethod != null && DaoUtil.isJoinEntityHelperDeclaringClass(effectiveDeclaringClass));
            final MethodHandle effectiveDefaultHandle = metadata.defaultHandle != null ? metadata.defaultHandle
                    : (builtInMethod != null ? MethodMetadata.forMethod(builtInMethod).defaultHandle : null);
            final Class<?>[] paramTypes = builtInMethod != null ? builtInMethod.getParameterTypes()
                    : (daoOperation || crudOperation || joinOperation ? method.getParameterTypes() : effectiveMethodParameterTypes(method, daoTypeBindings));
            final Class<?> returnType = method.getReturnType();
            // CRUD results still need the bound type for result caching and JSON copies.
            final Class<?> effectiveReturnType = daoOperation ? returnType : effectiveMethodReturnType(method, daoTypeBindings);
            // the collection type returned for an Iterable/ImmutableCollection return type of a custom query method
            final Class<?> queryReturnType = resolveQueryReturnType(effectiveReturnType);
            final int paramLen = paramTypes.length;
            QueryInfo resolvedQueryInfo = null;
            boolean batchHasFragmentLists = false;

            final FetchColumnByEntityClass fetchColumn = method.getAnnotation(FetchColumnByEntityClass.class);

            if (fetchColumn != null) {
                N.checkArgument(Dataset.class.isAssignableFrom(effectiveReturnType),
                        "@FetchColumnByEntityClass is not supported for method: {} because its return type is not Dataset", fullClassMethodName);
            }

            final boolean fetchColumnByEntityClass = fetchColumn == null ? fetchColumnByEntityClassForDatasetQuery : fetchColumn.value();
            final Jdbc.ResultExtractor<Dataset> datasetExtractor = fetchColumnByEntityClass ? entityDatasetExtractor : Jdbc.ResultExtractor.TO_DATASET;
            List<String> sqlList = null;

            if (queryAnno != null && ((N.len(queryAnno.value()) > 1 || N.len(queryAnno.id()) > 1)
                    || (!Modifier.isAbstract(method.getModifiers()) && (paramLen > 0 && paramTypes[paramLen - 1].equals(String[].class))))) {
                sqlList = new ArrayList<>(Stream.of(queryAnno.value()).map(Fn.strip()).filter(Fn.notEmpty()).map(it -> {
                    final ParsedSql mapped = newSqlMapper.get(it);
                    return mapped == null ? it : mappedSql(mapped);
                }).toList());

                for (final String id : queryAnno.id()) {
                    if (!RegExUtil.JAVA_IDENTIFIER_MATCHER.matcher(id).matches()) {
                        throw new IllegalArgumentException("Invalid query identifier. Query ID doesn't match Java identifier specification: " + id);
                    }

                    final ParsedSql mapped = newSqlMapper.get(id);
                    if (mapped == null || Strings.isEmpty(mapped.parameterizedSql())) {
                        throw new IllegalArgumentException("No predefined SQL found by id: " + id);
                    }

                    sqlList.add(mappedSql(mapped));
                }

                sqlList.replaceAll(DaoImpl::normalizeQuerySql);
            }

            final String[] sqls = N.isEmpty(sqlList) ? N.EMPTY_STRING_ARRAY : sqlList.toArray(new String[0]);

            if (N.notEmpty(sqls)) {
                if (Modifier.isAbstract(method.getModifiers())) {
                    throw new UnsupportedOperationException(
                            "Annotation @Query with multiple values or ids is only supported by interface methods with default implementation, not supported by abstract method: "
                                    + fullClassMethodName);
                }

                if (paramLen == 0 || !paramTypes[paramLen - 1].equals(String[].class)) {
                    throw new UnsupportedOperationException(
                            "To support multiple values or ids binding by @Query, the type of last parameter must be: String... sqls. It can't be: "
                                    + (paramLen == 0 ? "<no parameter>" : paramTypes[paramLen - 1]) + " in method: " + fullClassMethodName);
                }
            }

            Throwables.BiFunction<DaoBase, Object[], ?, Throwable> call = null;

            // Centralized SQL-kind gate for read-only / non-update DAOs: the prepareQuery/prepareNamedQuery (and
            // *ForLargeResult) overloads whose first argument is a raw SQL String or ParsedSql must be restricted to
            // SELECT (read-only) or SELECT/INSERT (non-update). This replaces the per-method overrides that used to live
            // in ReadOnlyDao/NonUpdateDao. The Condition/Collection-based prepare builders always produce SELECTs and are
            // intentionally excluded. 1 = read-only gate, 2 = non-update gate, 0 = no gate.
            final int prepareSqlGate = (isReadOnlyDao || isNonUpdateDao) && paramLen >= 1
                    && (methodName.equals("prepareQuery") || methodName.equals("prepareNamedQuery") || methodName.equals("prepareQueryForLargeResult")
                            || methodName.equals("prepareNamedQueryForLargeResult"))
                    && (paramTypes[0].equals(String.class) || paramTypes[0].equals(ParsedSql.class)) ? (isReadOnlyDao ? 1 : 2) : 0;
            final boolean prepareSqlIsParsed = prepareSqlGate != 0 && paramTypes[0].equals(ParsedSql.class);
            // The gated overloads declare their SQL parameter as 'namedSql' on prepareNamedQuery/prepareNamedQueryForLargeResult
            // and as 'sql' on prepareQuery/prepareQueryForLargeResult, so name it the same way JdbcUtil does.
            final boolean prepareSqlIsNamed = methodName.equals("prepareNamedQuery") || methodName.equals("prepareNamedQueryForLargeResult");
            final String prepareSqlArgName = prepareSqlGate == 0 ? null : (prepareSqlIsNamed ? cs.namedSql : cs.sql);

            final boolean isBuiltInDatasetQuery = effectiveDefaultHandle == null && daoOperation && methodName.equals("query")
                    && ((paramLen == 1 && paramTypes[0].equals(Condition.class))
                            || (paramLen == 2 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)));

            if (effectiveDefaultHandle != null || daoOperation || crudOperation || joinOperation) {
                // WHY: Result-mapping annotations only apply to proxy-executed custom @Query SELECT methods—except
                // @FetchColumnByEntityClass, which is also honored on abstract re-declarations of built-in
                // Dataset-returning query(Condition) and query(Collection<String>, Condition) methods. Rejecting
                // them on default methods and all other built-in re-declarations prevents silent misconfiguration.
                final String methodKind = effectiveDefaultHandle != null ? "default" : "built-in";

                if (fetchColumn != null && !isBuiltInDatasetQuery) {
                    throw new IllegalArgumentException("@FetchColumnByEntityClass is not supported on " + methodKind + " method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(MappedByKey.class)) {
                    throw new IllegalArgumentException("@MappedByKey is not supported on " + methodKind + " method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(MergedById.class)) {
                    throw new IllegalArgumentException("@MergedById is not supported on " + methodKind + " method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(PrefixFieldMapping.class)) {
                    throw new IllegalArgumentException("@PrefixFieldMapping is not supported on " + methodKind + " method: " + fullClassMethodName);
                }
            }

            if (effectiveDefaultHandle != null) {
                final MethodHandle methodHandle = effectiveDefaultHandle;

                call = (proxy, args) -> {
                    if (prepareSqlGate != 0) {
                        final String sqlToCheck;

                        if (prepareSqlIsParsed) {
                            N.checkArgNotNull(args[0], prepareSqlArgName);
                            sqlToCheck = ((ParsedSql) args[0]).originalSql();
                        } else {
                            // Validated before the SQL-kind check so null/empty SQL fails with the same IAE
                            // a full DAO would throw, not a misleading "Only SELECT ..." UOE. Named SQL is parsed by
                            // a full DAO (ParsedSql), which rejects blank SQL too; plain SQL is only checked for
                            // emptiness there (a blank statement reaches the driver), so blank plain SQL stays a
                            // non-SELECT statement here.
                            sqlToCheck = prepareSqlIsNamed ? N.checkArgNotBlank((String) args[0], prepareSqlArgName)
                                    : N.checkArgNotEmpty((String) args[0], prepareSqlArgName);
                        }

                        if (prepareSqlGate == 1) {
                            if (!SqlParser.isReadOnlyQuery(sqlToCheck)) {
                                throw new UnsupportedOperationException("Only SELECT queries are supported in a read-only DAO");
                            }
                        } else if (!SqlParser.isReadOrInsertQuery(sqlToCheck)) {
                            throw new UnsupportedOperationException("Only SELECT and INSERT queries are supported in a non-update DAO");
                        }
                    }

                    Object[] invocationArgs = args == null ? N.EMPTY_OBJECT_ARRAY : args;

                    if (N.notEmpty(sqls)) {
                        if (N.notEmpty((String[]) invocationArgs[paramLen - 1])) {
                            throw new IllegalArgumentException(
                                    "The last parameter(String[]) of method annotated by @Query must be empty, don't specify it. It will be auto-filled by sqls from annotation @Query on the method: "
                                            + fullClassMethodName);
                        }

                        // Clone both the args array and the sqls array so neither shared handler/cache observers nor
                        // subsequent invocations can observe mutations to the injected SQL varargs array.
                        invocationArgs = invocationArgs.clone();
                        invocationArgs[paramLen - 1] = sqls.clone();
                    }

                    return methodHandle.invokeExact((Object) proxy, invocationArgs);
                };

                if (builtInMethod != null) {
                    call = wrapUndeclaredSQLException(method, call);
                }
            } else if (methodName.equals("executor") && Executor.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> executor == null ? JdbcUtil.asyncExecutor.getExecutor() : executor;
            } else if (methodName.equals("targetEntityClass") && Class.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> entityClass;
            } else if (methodName.equals("targetTableName") && String.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> tableName;
            } else if (methodName.equals("targetDaoInterface") && Class.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> daoInterface;
            } else if (methodName.equals("dataSource") && javax.sql.DataSource.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> primaryDataSource;
            } else if (methodName.equals("dsl") && Dsl.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> dsl;
            } else if (methodName.equals("sqlMapper") && SqlMapper.class.isAssignableFrom(returnType) && paramLen == 0) {
                call = (proxy, args) -> newSqlMapper;
            } else if (queryAnno == null && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[0]) && Condition.class.isAssignableFrom(paramTypes[1])
                    && ((returnType == PreparedQuery.class && methodName.equals("prepareQuery"))
                            || (returnType == NamedQuery.class && methodName.equals("prepareNamedQuery")))) {
                // An annotated overload owns its SQL. A mismatched return type could lose the
                // open query when the proxy casts its result. Only handle the built-in signatures.
                final boolean named = returnType == NamedQuery.class;
                final BiFunction<Collection<String>, Condition, SP> select = named ? namedSelectSqlBuilderFunc : selectSqlBuilderFunc;
                call = wrapUndeclaredSQLException(method, (proxy, args) -> {
                    final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                    final Condition cond = N.checkArgNotNull((Condition) args[1], cs.cond);
                    final SP sp = select.apply(selectPropNames, cond);
                    return named ? proxy.prepareNamedQuery(sp.query()).settParameters(sp.parameters(), collParamsSetter)
                            : proxy.prepareQuery(sp.query()).settParameters(sp.parameters(), collParamsSetter);
                });
                call = withLiteralSyntax(call, methodName, paramTypes, limits, dataSourceOverridden);
            } else {
                final boolean isStreamReturn = Stream.class.isAssignableFrom(effectiveReturnType);
                final Class<?>[] exceptions = method.getExceptionTypes();
                final boolean throwsSQLException = N.anyMatch(exceptions, e -> e.isAssignableFrom(SQLException.class));
                // Exception/Throwable already permits SQLException. Count only a separate declaration of its unchecked counterpart.
                final boolean throwsUncheckedSQLException = N.anyMatch(exceptions,
                        e -> e.isAssignableFrom(UncheckedSQLException.class) && !e.isAssignableFrom(SQLException.class));
                final Throwables.Function<AbstractQuery<?, ?>, Object, SQLException> reader = (daoOperation || crudOperation) && paramLen == 2
                        && paramTypes[0] == String.class ? scalarReader(methodName) : null;

                if (daoOperation) {
                    if (methodName.equals("save") && paramLen == 1) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            N.checkArgNotNull(entity, cs.entity);

                            final ParsedSql namedInsertSql = hasDefaultId.test(entity) ? namedInsertWithoutIdSQL : namedInsertWithIdSQL;

                            proxy.prepareNamedQuery(namedInsertSql).settParameters(entity, objParamsSetter).update();

                            return null;
                        };
                    } else if (methodName.equals("save") && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];

                            N.checkArgNotNull(entity, cs.entity);
                            // The names as the properties are named, for the builder below (see canonicalPropNames).
                            final Collection<String> propNamesToSave = checkPropNamesToInsert(propertyNamesArgument(args[1]), cs.propNamesToSave, entityInfo);

                            final String namedInsertSql = namedInsertSqlBuilderFunc.apply(propNamesToSave).build().query();

                            proxy.prepareNamedQuery(namedInsertSql).settParameters(entity, objParamsSetter).update();

                            return null;
                        };
                    } else if (methodName.equals("save") && paramLen == 2 && String.class.equals(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final String namedInsertSql = (String) args[0];
                            final Object entity = args[1];
                            // Not blank, as prepareNamedQuery rejects it: the same exception for a null entity too.
                            N.checkArgNotBlank(namedInsertSql, cs.namedInsertSql);
                            N.checkArgNotNull(entity, cs.entity);

                            proxy.prepareNamedQuery(namedInsertSql).settParameters(entity, objParamsSetter).update();

                            return null;
                        };
                    } else if (methodName.equals("batchSave") && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[0])
                            && int.class.equals(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final int batchSize = (Integer) args[1];
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return null;
                            }

                            boolean hasDefaultIdEntity = false;
                            boolean hasExplicitIdEntity = false;

                            // WHY every element is checked before the first write (also in the other batchSave overloads): a null
                            // element was rejected only where the ID getter or the binding of its chunk reached it, which for
                            // entities mixing default and explicit IDs, or without an ID, was inside the transaction scope, after
                            // the earlier runs (chunks) had been sent.
                            for (final Object entity : entities) {
                                N.checkArgNotNull(entity, cs.entity);

                                if (!isNoId) {
                                    if (hasDefaultId.test(entity)) {
                                        hasDefaultIdEntity = true;
                                    } else {
                                        hasExplicitIdEntity = true;
                                    }
                                }
                            }

                            if (!isNoId && hasDefaultIdEntity && hasExplicitIdEntity) {
                                return inBatchTransaction(proxy, () -> {
                                    executeMixedBatch(entities, batchSize, hasDefaultId, () -> proxy.prepareNamedQuery(namedInsertWithoutIdSQL),
                                            () -> proxy.prepareNamedQuery(namedInsertWithIdSQL),
                                            (query, chunk) -> query.addBatchParameters(chunk).batchUpdate(), null);
                                    return null;
                                });
                            }

                            final ParsedSql namedInsertSql = isNoId || !hasExplicitIdEntity ? namedInsertWithoutIdSQL : namedInsertWithIdSQL;

                            executeNamedBatchSave(proxy, () -> proxy.prepareNamedQuery(namedInsertSql), entities, batchSize);

                            return null;
                        };
                    } else if (methodName.equals("batchSave") && paramLen == 3 && Collection.class.isAssignableFrom(paramTypes[0])
                            && Collection.class.isAssignableFrom(paramTypes[1]) && int.class.equals(paramTypes[2])) {
                        call = (proxy, args) -> {
                            // The names as the properties are named, for the builder below (see canonicalPropNames).
                            final Collection<String> propNamesToSave = checkPropNamesToInsert(propertyNamesArgument(args[1]), cs.propNamesToSave, entityInfo);

                            final int batchSize = (Integer) args[2];
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return null;
                            }

                            // As in batchSave(entities, batchSize): a null element was rejected only when its chunk was bound, after
                            // the earlier chunks had been sent (an INSERT with a single parameter saved it as a NULL row instead).
                            for (final Object entity : entities) {
                                N.checkArgNotNull(entity, cs.entity);
                            }

                            final String namedInsertSql = namedInsertSqlBuilderFunc.apply(propNamesToSave).build().query();

                            executeNamedBatchSave(proxy, () -> proxy.prepareNamedQuery(namedInsertSql), entities, batchSize);

                            return null;
                        };
                    } else if (methodName.equals("batchSave") && paramLen == 3 && String.class.equals(paramTypes[0])
                            && Collection.class.isAssignableFrom(paramTypes[1]) && int.class.equals(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final String namedInsertSql = (String) args[0];
                            final int batchSize = (Integer) args[2];
                            // WHY not blank: named SQL is parsed, which rejects blank SQL with an IllegalArgumentException; checked
                            // only for emptiness, whitespace-only SQL failed the SQL-kind check below with a misleading
                            // UnsupportedOperationException on a non-update DAO, and was accepted for an empty collection.
                            N.checkArgNotBlank(namedInsertSql, cs.namedInsertSql);
                            N.checkArgPositive(batchSize, cs.batchSize);

                            // Checked here as batchInsert(namedInsertSql, ...) does, before the empty-collection return: the proxy's
                            // SQL-kind gate in prepareNamedQuery below is reached only for a non-empty collection.
                            if (isNonUpdateDao && !SqlParser.isReadOrInsertQuery(namedInsertSql)) {
                                throw new UnsupportedOperationException("Only SELECT and INSERT queries are supported in a non-update DAO");
                            }

                            // Parse and validate named-parameter syntax before the empty-collection return so malformed
                            // or unnamed positional SQL fails consistently regardless of batch size.
                            final ParsedSql parsedSql = parseNamedInsertSql(namedInsertSql);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[1]);
                            if (N.isEmpty(entities)) {
                                return null;
                            }

                            // As in batchSave(entities, batchSize): a null element was rejected only when its chunk was bound, after
                            // the earlier chunks had been sent (an INSERT with a single parameter saved it as a NULL row instead).
                            for (final Object entity : entities) {
                                N.checkArgNotNull(entity, cs.entity);
                            }

                            executeNamedBatchSave(proxy, () -> proxy.prepareNamedQuery(parsedSql), entities, batchSize);

                            return null;
                        };
                    } else if (methodName.equals("exists") && paramLen == 1 && Condition.class.isAssignableFrom(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = singleQuerySqlBuilderFunc.apply(_1, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).exists();
                        };
                    } else if (methodName.equals("count") && paramLen == 1 && Condition.class.isAssignableFrom(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final SP sp = singleQuerySqlBuilderFunc.apply(SK.COUNT_ALL, countCondFunc.apply(proxy, cond));
                            return Math.toIntExact(proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .queryForLong()
                                    .orElseZero());
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 1 && paramTypes[0].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(entityClass);
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(rowMapper);
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(rowMapper);
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 2 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            N.checkArgNotNull(cond, cs.cond);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(entityClass);
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 3 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(rowMapper);
                        };
                    } else if (methodName.equals("findFirst") && paramLen == 3 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter).findFirst(rowMapper);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 1 && paramTypes[0].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .findOnlyOne(entityClass);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(2).settParameters(sp.parameters(), collParamsSetter).findOnlyOne(rowMapper);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectFromSqlBuilderFunc.apply(limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(2).settParameters(sp.parameters(), collParamsSetter).findOnlyOne(rowMapper);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 2 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            N.checkArgNotNull(cond, cs.cond);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .findOnlyOne(entityClass);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 3 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(2).settParameters(sp.parameters(), collParamsSetter).findOnlyOne(rowMapper);
                        };
                    } else if (methodName.equals("findOnlyOne") && paramLen == 3 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, limitedCond);
                            return proxy.prepareQuery(sp.query()).setFetchSizeHint(2).settParameters(sp.parameters(), collParamsSetter).findOnlyOne(rowMapper);
                        };
                    } else if (reader != null && paramTypes[1] == Condition.class) {
                        call = (proxy, args) -> {
                            final String property = N.checkArgNotBlank((String) args[0], cs.singleSelectPropName);
                            final Condition cond = N.checkArgNotNull((Condition) args[1], cs.cond);
                            final SP sp = singleQuerySqlBuilderFunc.apply(property, limits.single(proxy, cond, 1));
                            return reader.apply(proxy.prepareQuery(sp.query()).setFetchSizeHint(1).settParameters(sp.parameters(), collParamsSetter));
                        };
                    } else if (methodName.equals("queryForSingleValue") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .queryForSingleValue(targetValueType);
                        };
                    } else if (methodName.equals("queryForSingleNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .queryForSingleNonNull(targetValueType);
                        };
                    } else if (methodName.equals("queryForSingleNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 1);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query((Jdbc.ResultExtractor<Optional<?>>) rs -> rs.next() ? Optional.of(rowMapper.apply(rs)) : Optional.empty());
                        };
                    } else if (methodName.equals("queryForUniqueValue") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .queryForUniqueValue(targetValueType);
                        };
                    } else if (methodName.equals("queryForUniqueNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .queryForUniqueNonNull(targetValueType);
                        };
                    } else if (methodName.equals("queryForUniqueNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, cond, 2);
                            final SP sp = singleQuerySqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query((Jdbc.ResultExtractor<Optional<?>>) rs -> {
                                        if (rs.next()) {
                                            final Object val = rowMapper.apply(rs);

                                            if (rs.next()) {
                                                throw new DuplicateResultException("More than one record found for query: " + sp.query());
                                            }

                                            return Optional.of(val);
                                        }

                                        return Optional.empty();
                                    });
                        };
                    } else if (isBuiltInDatasetQuery) {
                        call = (proxy, args) -> {
                            final Condition cond = N.checkArgNotNull((Condition) args[paramLen - 1], cs.cond);
                            final SP sp = paramLen == 1 ? selectFromSqlBuilderFunc.apply(cond)
                                    : selectSqlBuilderFunc.apply(propertyNamesArgument(args[0]), cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query(datasetExtractor);
                        };
                    } else if (methodName.equals("query") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.ResultExtractor.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.ResultExtractor<?> resultExtractor = (Jdbc.ResultExtractor<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(resultExtractor, cs.resultExtractor);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query(resultExtractor);
                        };
                    } else if (methodName.equals("query") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.ResultExtractor.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.ResultExtractor<?> resultExtractor = (Jdbc.ResultExtractor<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(resultExtractor, cs.resultExtractor);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query(resultExtractor);
                        };
                    } else if (methodName.equals("query") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiResultExtractor.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiResultExtractor<?> resultExtractor = (Jdbc.BiResultExtractor<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(resultExtractor, cs.resultExtractor);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query(resultExtractor);
                        };
                    } else if (methodName.equals("query") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiResultExtractor.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiResultExtractor<?> resultExtractor = (Jdbc.BiResultExtractor<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(resultExtractor, cs.resultExtractor);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .query(resultExtractor);
                        };
                    } else if (methodName.equals("paginate") && isPaginationSignature(paramTypes)) {
                        final int start = paramTypes[0] == Collection.class ? 1 : 0;
                        final Class<?> extractorType = paramLen == start + 3 ? null : paramTypes[start + 3];

                        call = (proxy, args) -> {
                            final Condition original = (Condition) args[start];
                            // The condition is the first page argument. Report it before the page size and setter, as
                            // documented, even though its ORDER BY check must wait until those arguments are valid.
                            N.checkArgNotNull(original, "Condition for \"paginate\" cannot be null");
                            final int pageSize = N.checkArgPositive((Integer) args[start + 1], cs.pageSize);
                            final Jdbc.BiParametersSetter<?, ?> paramSetter = N.checkArgNotNull((Jdbc.BiParametersSetter<?, ?>) args[start + 2],
                                    cs.paramSetter);
                            final Throwables.Function<AbstractQuery<?, ?>, ?, SQLException> execute;

                            if (extractorType == null) {
                                execute = q -> q.query(datasetExtractor);
                            } else if (extractorType == Jdbc.ResultExtractor.class) {
                                final Jdbc.ResultExtractor<?> extractor = N.checkArgNotNull((Jdbc.ResultExtractor<?>) args[start + 3], cs.resultExtractor);
                                execute = q -> q.query(extractor);
                            } else {
                                final Jdbc.BiResultExtractor<?> extractor = N.checkArgNotNull((Jdbc.BiResultExtractor<?>) args[start + 3], cs.resultExtractor);
                                execute = q -> q.query(extractor);
                            }

                            final Holder<javax.sql.DataSource> route = dataSourceOverridden ? Holder.of(DaoUtil.pinnedDataSource(proxy)) : null;
                            final StatementExpressions expressions = new StatementExpressions(limits, proxy, route);
                            final Condition cond = expressions.adapt(original, true);
                            final RowClauses clauses = checkCondForPaginate(proxy, cond, limits, route);
                            final Condition limitedCond = handleLimit(cond, pageSize, limitRequiresOrderBy, clauses);
                            final SP sp = start == 0 ? selectFromSqlBuilderFunc.apply(limitedCond)
                                    : selectSqlBuilderFunc.apply(expressions.projection(propertyNamesArgument(args[0])), limitedCond);
                            return queryDaoPages(proxy, sp, pageSize, paramSetter, execute, route);
                        };
                    } else if (methodName.equals("list") && paramLen == 1 && paramTypes[0].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(entityClass);
                        };
                    } else if (methodName.equals("list") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 3 && paramTypes[0].equals(Condition.class) && paramTypes[1].equals(Jdbc.RowFilter.class)
                            && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .list(rowFilter, rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 3 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowFilter.class) && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .list(rowFilter, rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 2 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            N.checkArgNotNull(cond, cs.cond);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(entityClass);
                        };
                    } else if (methodName.equals("list") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).list(rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowFilter.class) && paramTypes[3].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[2];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .list(rowFilter, rowMapper);
                        };
                    } else if (methodName.equals("list") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowFilter.class) && paramTypes[3].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[2];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            return proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .list(rowFilter, rowMapper);
                        };
                    } else if (methodName.equals("stream") && paramLen == 1 && paramTypes[0].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            return streams.stream(proxy, null, cond, query -> query.stream(entityClass));
                        };
                    } else if (methodName.equals("stream") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, null, cond, query -> query.stream(rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, null, cond, query -> query.stream(rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 3 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowFilter.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, null, cond, query -> query.stream(rowFilter, rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 3 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowFilter.class) && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, null, cond, query -> query.stream(rowFilter, rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 2 && paramTypes[0].equals(Collection.class)
                            && paramTypes[1].equals(Condition.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            N.checkArgNotNull(cond, cs.cond);

                            return streams.stream(proxy, selectPropNames, cond, query -> query.stream(entityClass));
                        };
                    } else if (methodName.equals("stream") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, selectPropNames, cond, query -> query.stream(rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, selectPropNames, cond, query -> query.stream(rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowFilter.class) && paramTypes[3].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[2];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, selectPropNames, cond, query -> query.stream(rowFilter, rowMapper));
                        };
                    } else if (methodName.equals("stream") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowFilter.class) && paramTypes[3].equals(Jdbc.BiRowMapper.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[2];
                            final Jdbc.BiRowMapper<?> rowMapper = (Jdbc.BiRowMapper<?>) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            return streams.stream(proxy, selectPropNames, cond, query -> query.stream(rowFilter, rowMapper));
                        };
                    } else if (methodName.equals("forEach") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowConsumer rowConsumer = (Jdbc.RowConsumer) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).forEach(rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 2 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowConsumer rowConsumer = (Jdbc.BiRowConsumer) args[1];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).forEach(rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 3 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.RowFilter.class) && paramTypes[2].equals(Jdbc.RowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[1];
                            final Jdbc.RowConsumer rowConsumer = (Jdbc.RowConsumer) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .forEach(rowFilter, rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 3 && paramTypes[0].equals(Condition.class)
                            && paramTypes[1].equals(Jdbc.BiRowFilter.class) && paramTypes[2].equals(Jdbc.BiRowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[1];
                            final Jdbc.BiRowConsumer rowConsumer = (Jdbc.BiRowConsumer) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectFromSqlBuilderFunc.apply(cond);
                            proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .forEach(rowFilter, rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowConsumer rowConsumer = (Jdbc.RowConsumer) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).forEach(rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 3 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowConsumer rowConsumer = (Jdbc.BiRowConsumer) args[2];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            proxy.prepareQuery(sp.query()).configureForLargeResult().settParameters(sp.parameters(), collParamsSetter).forEach(rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.RowFilter.class) && paramTypes[3].equals(Jdbc.RowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.RowFilter rowFilter = (Jdbc.RowFilter) args[2];
                            final Jdbc.RowConsumer rowConsumer = (Jdbc.RowConsumer) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);
                            proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .forEach(rowFilter, rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("forEach") && paramLen == 4 && paramTypes[0].equals(Collection.class) && paramTypes[1].equals(Condition.class)
                            && paramTypes[2].equals(Jdbc.BiRowFilter.class) && paramTypes[3].equals(Jdbc.BiRowConsumer.class)) {
                        call = (proxy, args) -> {
                            final Collection<String> selectPropNames = propertyNamesArgument(args[0]);
                            final Condition cond = (Condition) args[1];
                            final Jdbc.BiRowFilter rowFilter = (Jdbc.BiRowFilter) args[2];
                            final Jdbc.BiRowConsumer rowConsumer = (Jdbc.BiRowConsumer) args[3];
                            N.checkArgNotNull(cond, cs.cond);
                            N.checkArgNotNull(rowFilter, cs.rowFilter);
                            N.checkArgNotNull(rowConsumer, cs.rowConsumer);

                            final SP sp = selectSqlBuilderFunc.apply(selectPropNames, cond);

                            proxy.prepareQuery(sp.query())
                                    .configureForLargeResult()
                                    .settParameters(sp.parameters(), collParamsSetter)
                                    .forEach(rowFilter, rowConsumer);
                            return null;
                        };
                    } else if (methodName.equals("update") && paramLen == 2 && Map.class.equals(paramTypes[0])
                            && Condition.class.isAssignableFrom(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final Map<?, ?> updateProps = (Map<?, ?>) args[0];
                            final Condition cond = (Condition) args[1];

                            N.checkArgNotEmpty(updateProps, cs.updateProps);
                            N.checkArgNotNull(cond, cs.cond);

                            final Holder<javax.sql.DataSource> route = limits.metadataRoute(dataSourceOverridden);
                            // Build the assignments first. A validation failure must not strand a pooled SQL buffer.
                            final Map<String, Object> props = typedUpdateProps(updateProps, entityInfo, new StatementExpressions(limits, proxy, route));
                            final SP sp = parameterizedUpdateFunc.apply(tableName, entityClass).set(props).append(cond).build();
                            return prepareUpdate(proxy, sp.query(), route).settParameters(sp.parameters(), collParamsSetter).update();
                        };
                    } else if (methodName.equals("update") && paramLen == 3 && !Map.class.equals(paramTypes[0])
                            && Collection.class.isAssignableFrom(paramTypes[1]) && Condition.class.isAssignableFrom(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            final Collection<String> givenPropNamesToUpdate = propertyNamesArgument(args[1]);
                            final Condition cond = (Condition) args[2];

                            N.checkArgNotNull(entity, cs.entity);
                            N.checkArgNotEmpty(givenPropNamesToUpdate, cs.propNamesToUpdate);
                            N.checkArgNotNull(cond, cs.cond);
                            final Collection<String> propNamesToUpdate = checkPropNamesToUpdate(givenPropNamesToUpdate, entityInfo, namingPolicy);
                            final Holder<javax.sql.DataSource> route = limits.metadataRoute(dataSourceOverridden);
                            final Collection<String> assignments = new StatementExpressions(limits, proxy, route).assignments(propNamesToUpdate);
                            final SP sp = parameterizedUpdateFunc.apply(tableName, entityClass).set(assignments).append(cond).build();

                            final Jdbc.BiParametersSetter<PreparedQuery, Object> parametersSetter = (pq, p) -> {
                                final PositionalBindings bindings = new PositionalBindings(pq, 1);

                                for (final String propName : propNamesToUpdate) {
                                    // Raw assignments such as "version = version + 1" emit no placeholder.
                                    if (isRawSetExpression(propName)) {
                                        continue;
                                    }
                                    final PropInfo propInfo = entityInfo.getPropInfo(propName);
                                    final Object propValue = propInfo.getPropValue(p);
                                    // As the other bean binders: a stream held by a property without a type handler of its own
                                    // (Object, Closeable, a type variable, ...) is bound as a stream, by the built-in stream or
                                    // reader type; its ObjectType bound it with setObject.
                                    bindings.add(propValue, NamedQuery.resolveBeanPropDbType(propInfo, propValue));
                                }

                                bindConditionParameters(bindings, sp.parameters());
                            };

                            return prepareUpdate(proxy, sp.query(), route).settParameters(entity, parametersSetter).update();
                        };
                    } else if (methodName.equals("delete") && paramLen == 1 && Condition.class.isAssignableFrom(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Condition cond = (Condition) args[0];
                            N.checkArgNotNull(cond, cs.cond);

                            final SP sp = parameterizedDeleteFromFunc.apply(tableName, entityClass).append(cond).build();
                            return proxy.prepareQuery(sp.query()).settParameters(sp.parameters(), collParamsSetter).update();
                        };
                    } else {
                        call = (proxy, args) -> {
                            throw new UnsupportedOperationException("Unsupported operation: " + method);
                        };
                    }
                    call = withLiteralSyntax(call, methodName, paramTypes, limits, dataSourceOverridden);
                } else if (crudOperation) {
                    if (methodName.equals("insert") && paramLen == 1) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            N.checkArgNotNull(entity, cs.entity);

                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            return entityInserts.insert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entity, null, callGenerateIdForInsert);
                        };
                    } else if (methodName.equals("insert") && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            N.checkArgNotNull(entity, cs.entity);
                            // The names as the properties are named, for the builder and the ID-property test below (see
                            // canonicalPropNames).
                            final Collection<String> propNamesToInsert = checkPropNamesToInsert(propertyNamesArgument(args[1]), cs.propNamesToInsert,
                                    entityInfo);

                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            final ParsedSql sql = ParsedSql.parse(namedInsertSqlBuilderFunc.apply(propNamesToInsert).build().query());
                            return entityInserts.insert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entity, sql,
                                    callGenerateIdForInsert && !N.disjoint(propNamesToInsert, idPropNameSet));
                        };
                    } else if (methodName.equals("insert") && paramLen == 2 && String.class.equals(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final String namedInsertSql = (String) args[0];
                            final Object entity = args[1];
                            // WHY not blank: named SQL is parsed, which rejects blank SQL with an IllegalArgumentException; checked
                            // only for emptiness, whitespace-only SQL failed the SQL-kind check below with a misleading
                            // UnsupportedOperationException on a non-update DAO.
                            N.checkArgNotBlank(namedInsertSql, cs.namedInsertSql);
                            N.checkArgNotNull(entity, cs.entity);

                            // The SQL is prepared through JdbcUtil (a non-update DAO's type has no generated-keys prepare overload),
                            // past the proxy's SQL-kind gate that save(namedInsertSql, entity) goes through: a NonUpdateCrudDao ran
                            // an UPDATE or DELETE passed here. Checked the same way as that gate.
                            if (isNonUpdateDao && !SqlParser.isReadOrInsertQuery(namedInsertSql)) {
                                throw new UnsupportedOperationException("Only SELECT and INSERT queries are supported in a non-update DAO");
                            }

                            // As for batchInsert, reject positional markers before a generator can consume an ID.
                            final ParsedSql parsedSql = parseNamedInsertSql(namedInsertSql);
                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            return entityInserts.insert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entity, parsedSql, callGenerateIdForInsertWithSql);
                        };
                    } else if (methodName.equals("batchInsert") && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[0])
                            && int.class.equals(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final int batchSize = (Integer) args[1];
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return new ArrayList<>();
                            }

                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            return entityInserts.batchInsert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entities, batchSize, null,
                                    callGenerateIdForInsert);
                        };
                    } else if (methodName.equals("batchInsert") && paramLen == 3 && Collection.class.isAssignableFrom(paramTypes[0])
                            && Collection.class.isAssignableFrom(paramTypes[1]) && int.class.equals(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final int batchSize = (Integer) args[2];
                            // The names as the properties are named, for the builder and the ID-property test below (see
                            // canonicalPropNames); resolved once for the whole batch.
                            final Collection<String> propNamesToInsert = checkPropNamesToInsert(propertyNamesArgument(args[1]), cs.propNamesToInsert,
                                    entityInfo);
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return new ArrayList<>();
                            }

                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            final ParsedSql sql = ParsedSql.parse(namedInsertSqlBuilderFunc.apply(propNamesToInsert).build().query());
                            return entityInserts.batchInsert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entities, batchSize, sql,
                                    callGenerateIdForInsert && !N.disjoint(propNamesToInsert, idPropNameSet));
                        };
                    } else if (methodName.equals("batchInsert") && paramLen == 3 && String.class.equals(paramTypes[0])
                            && Collection.class.isAssignableFrom(paramTypes[1]) && int.class.equals(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final String namedInsertSql = (String) args[0];
                            final int batchSize = (Integer) args[2];

                            // Not blank, as in insert(namedInsertSql, entity); also rejected for an empty collection.
                            N.checkArgNotBlank(namedInsertSql, cs.namedInsertSql);
                            N.checkArgPositive(batchSize, cs.batchSize);

                            // See insert(namedInsertSql, entity): the proxy's SQL-kind gate is bypassed here too.
                            if (isNonUpdateDao && !SqlParser.isReadOrInsertQuery(namedInsertSql)) {
                                throw new UnsupportedOperationException("Only SELECT and INSERT queries are supported in a non-update DAO");
                            }

                            // Parse and validate named-parameter syntax before the empty-collection return.
                            final ParsedSql parsedSql = parseNamedInsertSql(namedInsertSql);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[1]);
                            if (N.isEmpty(entities)) {
                                return new ArrayList<>();
                            }

                            final Jdbc.BiRowMapper<Object> keyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                            return entityInserts.batchInsert(proxy, workDataSourceOf.apply(proxy), keyExtractor, entities, batchSize, parsedSql,
                                    callGenerateIdForInsertWithSql);
                        };
                    } else if (reader != null && paramTypes[1] != Condition.class) {
                        call = (proxy, args) -> {
                            final String property = N.checkArgNotBlank((String) args[0], cs.singleSelectPropName);
                            final Object id = N.checkArgNotNull(args[1], cs.id);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(property, limits.single(proxy, idCond, 1));
                            return reader.apply(proxy.prepareNamedQuery(sp.query()).setFetchSizeHint(1).settParameters(id, idParamSetter));
                        };
                    } else if (methodName.equals("queryForSingleValue") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, idCond, 1);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(id, idParamSetter)
                                    .queryForSingleValue(targetValueType);
                        };
                    } else if (methodName.equals("queryForSingleNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, idCond, 1);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(id, idParamSetter)
                                    .queryForSingleNonNull(targetValueType);
                        };
                    } else if (methodName.equals("queryForSingleNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, idCond, 1);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(1)
                                    .settParameters(id, idParamSetter)
                                    .query((Jdbc.ResultExtractor<Optional<?>>) rs -> rs.next() ? Optional.of(rowMapper.apply(rs)) : Optional.empty());
                        };
                    } else if (methodName.equals("queryForUniqueValue") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, idCond, 2);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(id, idParamSetter)
                                    .queryForUniqueValue(targetValueType);
                        };
                    } else if (methodName.equals("queryForUniqueNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Class.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Class<?> targetValueType = (Class) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(targetValueType, cs.targetValueType);

                            final Condition limitedCond = limits.single(proxy, idCond, 2);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(id, idParamSetter)
                                    .queryForUniqueNonNull(targetValueType);
                        };
                    } else if (methodName.equals("queryForUniqueNonNull") && paramLen == 3 && paramTypes[0].equals(String.class)
                            && !paramTypes[1].equals(Condition.class) && paramTypes[2].equals(Jdbc.RowMapper.class)) {
                        call = (proxy, args) -> {
                            final String singleSelectPropName = (String) args[0];
                            final Object id = args[1];
                            final Jdbc.RowMapper<?> rowMapper = (Jdbc.RowMapper<?>) args[2];
                            N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
                            N.checkArgNotNull(id, cs.id);
                            N.checkArgNotNull(rowMapper, cs.rowMapper);

                            final Condition limitedCond = limits.single(proxy, idCond, 2);
                            final SP sp = singleQueryByIdSqlBuilderFunc.apply(singleSelectPropName, limitedCond);
                            return proxy.prepareNamedQuery(sp.query())
                                    .setFetchSizeHint(2)
                                    .settParameters(id, idParamSetter)
                                    .query((Jdbc.ResultExtractor<Optional<?>>) rs -> {
                                        if (rs.next()) {
                                            final Object val = rowMapper.apply(rs);

                                            if (rs.next()) {
                                                throw new DuplicateResultException("More than one record found for query by id");
                                            }

                                            return Optional.of(val);
                                        }

                                        return Optional.empty();
                                    });
                        };
                    } else if (methodName.equals("getOrNull")) {
                        if (paramLen == 1) {
                            call = (proxy, args) -> {
                                final Object id = args[0];
                                N.checkArgNotNull(id, cs.id);

                                return proxy.prepareNamedQuery(namedGetByIdSQL)
                                        .setFetchSizeHint(2)
                                        .settParameters(id, idParamSetter)
                                        .findOnlyOneOrNull(entityClass);
                            };
                        } else {
                            call = (proxy, args) -> {
                                final Object id = args[0];
                                N.checkArgNotNull(id, cs.id);

                                final Collection<String> selectPropNames = propertyNamesArgument(args[1]);

                                if (N.isEmpty(selectPropNames)) {
                                    return proxy.prepareNamedQuery(namedGetByIdSQL)
                                            .setFetchSizeHint(2)
                                            .settParameters(id, idParamSetter)
                                            .findOnlyOneOrNull(entityClass);

                                } else {
                                    return proxy.prepareNamedQuery(namedSelectSqlBuilderFunc.apply(selectPropNames, idCond).query())
                                            .setFetchSizeHint(2)
                                            .settParameters(id, idParamSetter)
                                            .findOnlyOneOrNull(entityClass);
                                }
                            };
                        }
                    } else if (methodName.equals("exists") && paramLen == 1 && !Condition.class.isAssignableFrom(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Object id = args[0];
                            N.checkArgNotNull(id, cs.id);

                            return proxy.prepareNamedQuery(namedExistsByIdSQL).setFetchSizeHint(1).settParameters(id, idParamSetter).exists();
                        };
                    } else if (methodName.equals("update") && paramLen == 1) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            N.checkArgNotNull(entity, cs.entity);

                            if (namedUpdateByIdSQL == null) {
                                return 0;
                            }

                            return proxy.prepareNamedQuery(namedUpdateByIdSQL).settParameters(entity, objParamsSetter).update();
                        };
                    } else if (methodName.equals("update") && paramLen == 2 && !Map.class.equals(paramTypes[0]) && Collection.class.equals(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            final Collection<String> givenPropNamesToUpdate = propertyNamesArgument(args[1]);
                            N.checkArgNotNull(entity, cs.entity);
                            N.checkArgNotEmpty(givenPropNamesToUpdate, cs.propNamesToUpdate);
                            final Collection<String> propNamesToUpdate = checkPropNamesToUpdate(givenPropNamesToUpdate, entityInfo, namingPolicy);
                            final Holder<javax.sql.DataSource> route = limits.metadataRoute(dataSourceOverridden);
                            final Collection<String> assignments = new StatementExpressions(limits, proxy, route).assignments(propNamesToUpdate);
                            final ParsedSql parsedSql = ParsedSql
                                    .parse(namedUpdateFunc.apply(tableName, entityClass).set(assignments).where(idCond).build().query());
                            final Jdbc.BiParametersSetter<NamedQuery, Object> renamedIdParamsSetter = renamedIdSetter(parsedSql, idPropNameList);

                            final NamedQuery query = route == null || route.value() == null ? proxy.prepareNamedQuery(parsedSql)
                                    : withPinnedDataSourceIfPresent(proxy, route.value(), () -> proxy.prepareNamedQuery(parsedSql));
                            return query.settParameters(entity, renamedIdParamsSetter == null ? objParamsSetter : renamedIdParamsSetter).update();
                        };
                    } else if (methodName.equals("update") && paramLen == 2 && Map.class.equals(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Map<?, ?> updateProps = (Map<?, ?>) args[0];
                            final Object id = args[1];
                            N.checkArgNotEmpty(updateProps, cs.updateProps);
                            N.checkArgNotNull(id, cs.id);

                            final Condition cond = id2CondFunc.apply(id);

                            final Holder<javax.sql.DataSource> route = limits.metadataRoute(dataSourceOverridden);
                            final Map<String, Object> props = typedUpdateProps(updateProps, entityInfo, new StatementExpressions(limits, proxy, route));
                            final SP sp = parameterizedUpdateFunc.apply(tableName, entityClass).set(props).append(cond).build();
                            return prepareUpdate(proxy, sp.query(), route).settParameters(sp.parameters(), collParamsSetter).update();
                        };
                    } else if (methodName.equals("batchUpdate") && paramLen == 2 && int.class.equals(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final int batchSize = (Integer) args[1];
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return 0;
                            }

                            // WHY: a null element was rejected only when its chunk was bound, after the earlier chunks were written,
                            // and never for an entity class without updatable non-ID properties, as update(null) is rejected.
                            for (final Object entity : entities) {
                                N.checkArgNotNull(entity, cs.entity);
                            }

                            if (namedUpdateByIdSQL == null) {
                                return 0;
                            }

                            return executeNamedBatchUpdate(proxy, () -> proxy.prepareNamedQuery(namedUpdateByIdSQL), entities, batchSize, null);
                        };
                    } else if (methodName.equals("batchUpdate") && paramLen == 3 && int.class.equals(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final Collection<String> givenPropNamesToUpdate = propertyNamesArgument(args[1]);
                            final int batchSize = (Integer) args[2];

                            N.checkArgNotEmpty(givenPropNamesToUpdate, cs.propNamesToUpdate);
                            // Validate names even for an empty batch. Dialect detection waits until there is work to execute.
                            final Collection<String> propNamesToUpdate = checkPropNamesToUpdate(givenPropNamesToUpdate, entityInfo, namingPolicy);
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> entities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(entities)) {
                                return 0;
                            }

                            // WHY: as in batchUpdate(entities, batchSize), a null element was rejected only when its chunk was bound,
                            // after the earlier chunks were written; when every name to update was a raw SET expression (such as
                            // "version = version + 1"), a null element was not rejected at all, but bound as id = NULL.
                            for (final Object entity : entities) {
                                N.checkArgNotNull(entity, cs.entity);
                            }

                            final Holder<javax.sql.DataSource> route = limits.metadataRoute(dataSourceOverridden);
                            final Collection<String> assignments = new StatementExpressions(limits, proxy, route).assignments(propNamesToUpdate);
                            final ParsedSql parsedSql = ParsedSql
                                    .parse(namedUpdateFunc.apply(tableName, entityClass).set(assignments).where(idCond).build().query());
                            final Jdbc.BiParametersSetter<NamedQuery, Object> renamedIdParamsSetter = renamedIdSetter(parsedSql, idPropNameList);

                            if (route != null && route.value() != null) {
                                return withPinnedDataSourceIfPresent(proxy, route.value(), () -> executeNamedBatchUpdate(proxy,
                                        () -> proxy.prepareNamedQuery(parsedSql), entities, batchSize, renamedIdParamsSetter));
                            }
                            return executeNamedBatchUpdate(proxy, () -> proxy.prepareNamedQuery(parsedSql), entities, batchSize, renamedIdParamsSetter);
                        };
                    } else if (methodName.equals("deleteById")) {
                        call = (proxy, args) -> {
                            final Object id = args[0];
                            N.checkArgNotNull(id, cs.id);

                            return proxy.prepareNamedQuery(namedDeleteByIdSQL).settParameters(id, idParamSetter).update();
                        };
                    } else if (methodName.equals("delete") && paramLen == 1 && !Condition.class.isAssignableFrom(paramTypes[0])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            N.checkArgNotNull(entity, cs.entity);

                            return proxy.prepareNamedQuery(namedDeleteByIdSQL).settParameters(entity, idParamSetterByEntity).update();
                        };
                    } else if ((methodName.equals("batchDelete") || methodName.equals("batchDeleteByIds")) && paramLen == 2
                            && int.class.equals(paramTypes[1])) {

                        final boolean byIds = methodName.equals("batchDeleteByIds");
                        final Jdbc.BiParametersSetter<NamedQuery, Object> paramSetter = byIds ? idParamSetter : idParamSetterByEntity;
                        // A null single-property id stays accepted: it is bound as 'id = NULL' and deletes no row (documented on
                        // CrudDao, locked by DaoImplIntegrationTest). Only the elements the setter rejects anyway are pre-checked.
                        final boolean checkNullElements = !byIds || !isOneId;
                        final String elementArgName = byIds ? cs.id : cs.entity;

                        call = (proxy, args) -> {
                            final int batchSize = (Integer) args[1];
                            N.checkArgPositive(batchSize, cs.batchSize);

                            final List<?> idsOrEntities = orderedBatchRows((Collection<?>) args[0]);
                            if (N.isEmpty(idsOrEntities)) {
                                return 0;
                            }

                            // WHY: a null entity (or null composite id) was rejected only when its chunk was bound, after the earlier
                            // chunks were deleted in the transaction scope (inside a Spring transaction, marking it rollback-only).
                            if (checkNullElements) {
                                for (final Object idOrEntity : idsOrEntities) {
                                    N.checkArgNotNull(idOrEntity, elementArgName);
                                }
                            }

                            return executeNamedBatchUpdate(proxy, () -> proxy.prepareNamedQuery(namedDeleteByIdSQL), idsOrEntities, batchSize, paramSetter);
                        };
                    } else {
                        call = (proxy, args) -> {
                            throw new UnsupportedOperationException("Unsupported operation: " + method);
                        };
                    }
                    call = withLiteralSyntax(call, methodName, paramTypes, limits, dataSourceOverridden);
                } else if (joinOperation) {
                    if (methodName.equals("loadJoinEntities") && paramLen == 3 && !Collection.class.isAssignableFrom(paramTypes[0])
                            && String.class.isAssignableFrom(paramTypes[1]) && Collection.class.isAssignableFrom(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            final String joinEntityPropName = (String) args[1];

                            N.checkArgNotNull(entity, cs.entity);
                            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                            final JoinInfo propJoinInfo = joinBeanInfo.get(joinEntityPropName);

                            N.checkArgument(propJoinInfo != null, "No join entity property found by name: \"{}\" in class: {}", joinEntityPropName,
                                    ClassUtil.getCanonicalClassName(entityClass));
                            // Clearing a caller-owned projection during routing would turn a partial load into SELECT-all.
                            final List<String> requested = DaoUtil.snapshotArguments(propertyNamesArgument(args[2]));
                            DaoUtil.checkJoinSelectPropNames(requested);

                            final Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> tp = propJoinInfo
                                    .selectSqlPlan(parameterizedDsl);

                            final javax.sql.DataSource source = workDataSourceOf.apply(proxy);
                            final Collection<String> selectPropNames = limits.joinProjection(proxy, source, requested);
                            final DaoBase<?, ?> joinEntityDao = getApplicableDaoForJoinEntity(propJoinInfo.referencedEntityClass, source, proxy);

                            withPinnedDataSourceIfPresent(joinEntityDao, source, () -> {
                                propJoinInfo.loadSingle(entity,
                                        DaoUtil.prepareJoinQuery(joinEntityDao, tp._1.apply(selectPropNames), throwsSQLException).setParameters(entity, tp._2));
                                return null;
                            });
                            return null;
                        };
                    } else if (methodName.equals("loadJoinEntities") && paramLen == 3 && Collection.class.isAssignableFrom(paramTypes[0])
                            && String.class.isAssignableFrom(paramTypes[1]) && Collection.class.isAssignableFrom(paramTypes[2])) {
                        call = (proxy, args) -> {
                            final String joinEntityPropName = (String) args[1];

                            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                            final JoinInfo propJoinInfo = joinBeanInfo.get(joinEntityPropName);
                            N.checkArgument(propJoinInfo != null, "No join entity property found by name: \"{}\" in class: {}", joinEntityPropName,
                                    ClassUtil.getCanonicalClassName(entityClass));
                            // Key getters and routing callbacks can change either input. Use the same owners and projection
                            // for validation, binding and assignment. Even an empty load must validate its selection.
                            final List<String> requested = DaoUtil.snapshotArguments(propertyNamesArgument(args[2]));
                            DaoUtil.checkJoinSelectPropNames(requested);

                            final List<?> entities = DaoUtil.snapshotJoinOwners((Collection<?>) args[0]);
                            if (entities.isEmpty()) {
                                return null;
                            }

                            // Reject disallowed keys as well as null owners before an earlier chunk can replace any associations.
                            propJoinInfo.checkAllJoinKeys(entities);

                            final javax.sql.DataSource source = workDataSourceOf.apply(proxy);
                            final Collection<String> selectPropNames = limits.joinProjection(proxy, source, requested);
                            final DaoBase<?, ?> joinEntityDao = getApplicableDaoForJoinEntity(propJoinInfo.referencedEntityClass, source, proxy);

                            withPinnedDataSourceIfPresent(joinEntityDao, source, () -> {
                                if (entities.size() == 1) {
                                    final Object first = entities.getFirst();

                                    final Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> tp = propJoinInfo
                                            .selectSqlPlan(parameterizedDsl);

                                    propJoinInfo.loadSingle(first, DaoUtil.prepareJoinQuery(joinEntityDao, tp._1.apply(selectPropNames), throwsSQLException)
                                            .setParameters(first, tp._2));
                                } else {
                                    final Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> tp = propJoinInfo
                                            .batchSelectSqlPlan(parameterizedDsl);

                                    final Throwables.Function<List<?>, PreparedQuery, SQLException> batchQuery = owners -> DaoUtil
                                            .prepareJoinQuery(joinEntityDao, tp._1.apply(selectPropNames, owners.size()), throwsSQLException)
                                            .setParameters(owners, tp._2);
                                    final Throwables.Function<List<?>, PreparedQuery, SQLException> verifyQuery = owners -> {
                                        if (owners.size() > 1) {
                                            return batchQuery.apply(owners);
                                        }

                                        // A many-to-many batch includes an extra junction column. Map a single owner with its own plan.
                                        final var single = propJoinInfo.selectSqlPlan(parameterizedDsl);
                                        return DaoUtil.prepareJoinQuery(joinEntityDao, single._1.apply(selectPropNames), throwsSQLException)
                                                .setParameters(owners.getFirst(), single._2);
                                    };

                                    Stream.of(entities)
                                            .split(JdbcUtil.DEFAULT_BATCH_SIZE)
                                            .forEach(bp -> propJoinInfo.loadBatch(bp, batchQuery.apply(bp), verifyQuery));
                                }

                                return null;
                            });
                            return null;
                        };
                    } else if (methodName.equals("deleteJoinEntities") && paramLen == 2 && !Collection.class.isAssignableFrom(paramTypes[0])
                            && String.class.isAssignableFrom(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final Object entity = args[0];
                            final String joinEntityPropName = (String) args[1];

                            N.checkArgNotNull(entity, cs.entity);
                            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                            final JoinInfo propJoinInfo = joinBeanInfo.get(joinEntityPropName);
                            N.checkArgument(propJoinInfo != null, "No join entity property found by name: \"{}\" in class: {}", joinEntityPropName,
                                    ClassUtil.getCanonicalClassName(entityClass));
                            final Tuple3<String, String, Jdbc.BiParametersSetter<PreparedStatement, Object>> tp = propJoinInfo.deleteSqlPlan(parameterizedDsl);

                            final javax.sql.DataSource source = workDataSourceOf.apply(proxy);
                            final DaoBase<?, ?> joinEntityDao = getApplicableDaoForJoinEntity(propJoinInfo.referencedEntityClass, source, proxy, true);

                            return withPinnedDataSourceIfPresent(joinEntityDao, source,
                                    () -> DaoUtil.prepareJoinQuery(joinEntityDao, tp._1, throwsSQLException).setParameters(entity, tp._3).update());
                        };
                    } else if (methodName.equals("deleteJoinEntities") && paramLen == 2 && Collection.class.isAssignableFrom(paramTypes[0])
                            && String.class.isAssignableFrom(paramTypes[1])) {
                        call = (proxy, args) -> {
                            final String joinEntityPropName = (String) args[1];

                            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                            final JoinInfo propJoinInfo = joinBeanInfo.get(joinEntityPropName);
                            N.checkArgument(propJoinInfo != null, "No join entity property found by name: \"{}\" in class: {}", joinEntityPropName,
                                    ClassUtil.getCanonicalClassName(entityClass));

                            // Validate and bind the same owners even if routing or a key getter
                            // changes the caller's collection. Helpers already supply a snapshot.
                            final List<?> entities = DaoUtil.snapshotJoinOwners((Collection<?>) args[0]);
                            if (entities.isEmpty()) {
                                return 0;
                            }

                            // An argument error inside the delete scope would mark the caller's transaction rollback-only.
                            propJoinInfo.checkAllJoinKeys(entities);

                            final javax.sql.DataSource source = workDataSourceOf.apply(proxy);
                            final DaoBase<?, ?> joinEntityDao = getApplicableDaoForJoinEntity(propJoinInfo.referencedEntityClass, source, proxy, true);
                            return withPinnedDataSourceIfPresent(joinEntityDao, source, () -> {
                                if (entities.size() == 1) {
                                    final Object first = entities.getFirst();
                                    final Tuple3<String, String, Jdbc.BiParametersSetter<PreparedStatement, Object>> tp = propJoinInfo
                                            .deleteSqlPlan(parameterizedDsl);
                                    return DaoUtil.prepareJoinQuery(joinEntityDao, tp._1, throwsSQLException).setParameters(first, tp._3).update();
                                }

                                return runBatchTransaction(source, () -> {
                                    final Tuple3<IntFunction<String>, IntFunction<String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> tp = propJoinInfo
                                            .batchDeleteSqlPlan(parameterizedDsl);
                                    final long result = Seq.of(entities, SQLException.class)
                                            .split(JdbcUtil.DEFAULT_BATCH_SIZE)
                                            .sumLong(bp -> DaoUtil.prepareJoinQuery(joinEntityDao, tp._1.apply(bp.size()), throwsSQLException)
                                                    .setParameters(bp, tp._3)
                                                    .update());

                                    // Check the sum before committing so overflow rolls back every chunk.
                                    return Numbers.toIntExact(result);
                                });
                            });
                        };
                    } else {
                        call = (proxy, args) -> {
                            throw new UnsupportedOperationException("Unsupported operation: " + method);
                        };
                    }
                } else {
                    if (java.util.Optional.class.isAssignableFrom(effectiveReturnType) || java.util.OptionalInt.class.isAssignableFrom(effectiveReturnType)
                            || java.util.OptionalLong.class.isAssignableFrom(effectiveReturnType)
                            || java.util.OptionalDouble.class.isAssignableFrom(effectiveReturnType)) {
                        throw new UnsupportedOperationException("the return type of the method: " + fullClassMethodName + " can't be: " + effectiveReturnType
                                + ". Please use the OptionalXXX classes defined in com.landawn.abacus.util.u");
                    }

                    // No dispatch produces these: they fell through to the single-value dispatch, which read the first column
                    // as the stream/iterator and failed every call. Only the abacus Stream is supported for lazy results.
                    if (!isStreamReturn && isSingleUseResultType(effectiveReturnType)) {
                        throw new UnsupportedOperationException("the return type of the method: " + fullClassMethodName + " can't be: " + effectiveReturnType
                                + ". Please use com.landawn.abacus.util.stream.Stream or a Collection type");
                    }

                    if (!(isNonDBOperation || isUncheckedDao || throwsSQLException || throwsUncheckedSQLException || isStreamReturn)) {
                        throw new UnsupportedOperationException("Neither 'throws SQLException' nor 'throws UncheckedSQLException' is declared on method: "
                                + fullClassMethodName
                                + ". This is required for interface extending Dao. If you do not want to declare SQLException, extend UncheckedDao instead");
                    }

                    if (isStreamReturn && (throwsSQLException || throwsUncheckedSQLException)) {
                        throw new UnsupportedOperationException("'throws SQLException' or 'throws UncheckedSQLException' is not allowed on method: "
                                + fullClassMethodName + " because its return type is Stream, which is lazily evaluated");
                    }

                    if (throwsSQLException && throwsUncheckedSQLException) {
                        throw new UnsupportedOperationException(
                                "Invalid method declaration: both 'throws SQLException' and 'throws UncheckedSQLException' are declared on method: "
                                        + fullClassMethodName);
                    }

                    if (queryAnno == null) {
                        throw new UnsupportedOperationException(
                                "No SQL annotation found on method: " + fullClassMethodName + ". Custom DAO methods must be annotated with @Query");
                    }

                    // Includes primitive AND wrapper update return types: the converter at the bottom of the isUpdate
                    // branch (LongFunction<?> updateResultConverter) already handles Boolean/Integer via ClassUtil.wrap,
                    // and isLargeUpdate explicitly recognizes Long.class for QueryOperation.DEFAULT — keeping the predicate
                    // primitive-only meant those wrapper branches were unreachable and update @Query methods declared with
                    // Integer/Long/Boolean returns failed at the QueryOperation.DEFAULT dispatch with the "Unsupported combination" error.
                    final boolean isUpdateReturnType = isUpdateReturnType(effectiveReturnType);

                    final QueryInfo queryInfo = resolveQuery(queryAnno, newSqlMapper);
                    resolvedQueryInfo = queryInfo;
                    final String query = N.checkArgNotEmpty(queryInfo.sql, "sql can't be null or empty");
                    final boolean isBatch = queryInfo.isBatch;
                    final int tmpBatchSize = queryInfo.batchSize;
                    final QueryOperation queryOperation = queryInfo.queryOperation;
                    final boolean isSingleParameter = queryInfo.isSingleParameter;
                    final boolean isProcedure = queryInfo.isProcedure;
                    final boolean isUpdate = !queryInfo.isSelect && !queryInfo.isInsert && (queryOperation == QueryOperation.update
                            || queryOperation == QueryOperation.largeUpdate || (queryOperation == QueryOperation.DEFAULT && isUpdateReturnType));

                    final boolean isQuery = isExecutedAsQuery(queryInfo, effectiveReturnType);

                    // op = update/largeUpdate is only honored for a statement that is not a SELECT. On a plain SELECT it was
                    // silently ignored and the method ran as a query, so an int return got the first column of the first row
                    // instead of an update count. Reject it like the other operation/return-type mismatches, but only for a
                    // SELECT that is a plain read: one that may write (a data-modifying CTE, a data-change delta table, which
                    // SqlParser does not accept as a read, or SELECT ... INTO) keeps running as before. WHY the INTO token:
                    // SqlParser accepts MySQL's trailing form (SELECT a FROM t WHERE ... INTO @v) as a read, so such a method,
                    // accepted before the removed SQL scanner, failed DAO creation (a leading SELECT ... INTO is not a read).
                    if (queryInfo.isSelect && (queryOperation == QueryOperation.update || queryOperation == QueryOperation.largeUpdate)
                            && SqlParser.isSyntacticallyReadQuery(query) && SqlParser.indexOfToken(query, "INTO") < 0) {
                        throw new UnsupportedOperationException(
                                "The SELECT statement of method: " + fullClassMethodName + " is not supported by the specified queryOperation: "
                                        + queryOperation + ". Remove 'op' or declare a query operation, e.g. QueryOperation.queryForSingle");
                    }

                    final boolean isNamedQuery = queryInfo.isNamedQuery;

                    // Custom annotated methods execute through JdbcUtil.prepareQuery/prepareNamedQuery directly,
                    // bypassing the proxy's prepareSqlGate, so enforce the read-only/non-update SQL-kind
                    // restriction here at DAO-creation time with the same SqlParser checks the gate uses.
                    if (isReadOnlyDao && !SqlParser.isReadOnlyQuery(query)) {
                        throw new UnsupportedOperationException("Only SELECT queries are supported in a read-only DAO. Method: " + fullClassMethodName);
                    } else if (isNonUpdateDao && !SqlParser.isReadOrInsertQuery(query)) {
                        throw new UnsupportedOperationException(
                                "Only SELECT and INSERT queries are supported in a non-update DAO. Method: " + fullClassMethodName);
                    }

                    final QueryParameters parameters = QueryParameters.resolve(method, paramTypes, queryInfo, fullClassMethodName);
                    final FragmentBinding[] fragments = parameters.fragments;
                    final int fragmentParamLen = fragments.length;
                    batchHasFragmentLists = isBatch && N.anyMatch(fragments, binding -> binding.annotation instanceof SqlFragmentList);
                    final int[] stmtParamIndexes = parameters.indexes;
                    final int stmtParamLen = stmtParamIndexes.length;

                    // Whether the sole statement argument of a custom INSERT (each batch row for a batch) may be the DAO entity,
                    // decided from its declared type; an unresolvable element type (raw collection, wildcard, type variable) may
                    // still hold DAO entities. Only such a method writes a generated key back onto the entity and returns the
                    // entity's id (see isEntity in the insert branches below).
                    final boolean mayInsertEntity;
                    // Whether every row of a custom batch INSERT is the DAO entity (or null) by declaration: the declared element
                    // type is the entity class or a subclass of it. Such a batch is an entity batch even when all its rows are null.
                    final boolean insertsEntitiesByDeclaration;

                    if (!queryInfo.isInsert || !(stmtParamLen == 1 || (isBatch && stmtParamLen == 2))) {
                        mayInsertEntity = false;
                        insertsEntitiesByDeclaration = false;
                    } else {
                        final Type paramType = method.getGenericParameterTypes()[stmtParamIndexes[0]];
                        final Type insertedParamType = isBatch ? batchRowType(paramType, daoTypeBindings) : paramType;
                        // WHY: resolved as a class or a parameterized type only, a wildcard-bounded element type
                        // (Collection<? extends Entity>) counted as unresolvable, so such a batch holding only null rows was never
                        // recognised as an entity batch and its null rows were inserted instead of being rejected.
                        final Class<?> insertedParamClass = classOf(insertedParamType, daoTypeBindings);

                        // WHY: an interface the entity class does not implement (e.g. a Serializable element bound) was taken as
                        // excluding the entity, but a subclass of a non-final entity class may implement any interface and is a
                        // valid argument: such an entity committed its row and never received its generated key. A Map or
                        // Collection (row list) type is bound as such and never written back to, so it stays a non-entity
                        // argument: counting it made a void INSERT into another table request the entity's id column.
                        mayInsertEntity = insertedParamClass == null || insertedParamClass.isAssignableFrom(entityClass)
                                || entityClass.isAssignableFrom(insertedParamClass)
                                || (insertedParamClass.isInterface() && !Modifier.isFinal(entityClass.getModifiers())
                                        && !Map.class.isAssignableFrom(insertedParamClass) && !Collection.class.isAssignableFrom(insertedParamClass));
                        insertsEntitiesByDeclaration = isBatch && insertedParamClass != null && entityClass.isAssignableFrom(insertedParamClass);
                    }

                    // A custom INSERT requests generated keys only when they can be consumed: the method returns them, or its
                    // sole statement argument (each batch row for a batch) may be the DAO entity whose id is written back.
                    // Which columns are requested follows the resolved destination (see prepareQuery). Requesting keys
                    // unconditionally made a void INSERT into another table fail on drivers that validate the requested
                    // column names (e.g. H2: 'Column "id" not found').
                    final boolean isVoidReturn = void.class.equals(effectiveReturnType) || Void.class.equals(effectiveReturnType);
                    final boolean returnGeneratedKeys = !isNoId && queryInfo.isInsert && (!isVoidReturn || mayInsertEntity);

                    // Only a Map is exempt for positional procedure SQL: its keys are bound through the driver's named callable
                    // setters. A bean/record/EntityId still cannot supply positional procedure parameters, even with @Bind or
                    // collectionAsSingleParameter=true (as documented on @Query#procedure()). For non-procedure positional SQL,
                    // collectionAsSingleParameter=true binds the value as a single parameter; scalar types exposing bean
                    // accessors (e.g. Calendar, AtomicBoolean) also bind as a single positional parameter.
                    if (stmtParamLen == 1 && (!isSingleParameter || isProcedure)
                            && ((Beans.isBeanClass(paramTypes[stmtParamIndexes[0]]) && !DaoUtil.isScalarIdWithAccessors(paramTypes[stmtParamIndexes[0]]))
                                    || (Map.class.isAssignableFrom(paramTypes[stmtParamIndexes[0]]) && !isProcedure)
                                    || EntityId.class.isAssignableFrom(paramTypes[stmtParamIndexes[0]]) || Beans.isRecordClass(paramTypes[stmtParamIndexes[0]]))
                            && !isNamedQuery) {
                        throw new UnsupportedOperationException(isProcedure
                                ? "A parameter of type Entity/EntityId cannot supply the parameters of a positional procedure call;"
                                        + " bind them individually with @Bind or pass a Map, in method: " + fullClassMethodName
                                : "A parameter of type Entity/Map/EntityId requires @Query with named parameters (:name syntax) in method: "
                                        + fullClassMethodName);
                    }

                    // WHY: with named procedure SQL, an unannotated bean, record or EntityId (neither @Bind nor
                    // collectionAsSingleParameter) fell through to binding the whole object at position 1, so DAO creation
                    // succeeded and every call failed in the driver. 4.10.0 rejected it here, as Query#procedure() documents.
                    if (stmtParamLen == 1 && isProcedure && isNamedQuery && !isSingleParameter && parameters.names[0] == null
                            && ((Beans.isBeanClass(paramTypes[stmtParamIndexes[0]]) && !DaoUtil.isScalarIdWithAccessors(paramTypes[stmtParamIndexes[0]]))
                                    || EntityId.class.isAssignableFrom(paramTypes[stmtParamIndexes[0]])
                                    || Beans.isRecordClass(paramTypes[stmtParamIndexes[0]]))) {
                        throw new UnsupportedOperationException("A parameter of type Entity/EntityId cannot supply the parameters of a procedure call;"
                                + " bind it with @Bind, set collectionAsSingleParameter = true to bind it as one value, or pass a Map, in method: "
                                + fullClassMethodName);
                    }

                    if (isSingleParameter && stmtParamLen != 1 && !(isBatch && stmtParamLen == 2 && int.class.equals(paramTypes[stmtParamIndexes[1]]))) {
                        throw new UnsupportedOperationException(
                                "Don't set 'collectionAsSingleParameter' to true if the count of statement/query parameters is not one in method: "
                                        + fullClassMethodName);
                    }

                    final OutParameter[] outParameters = outParameters(method, isProcedure, fullClassMethodName);

                    if ((queryOperation == QueryOperation.listAll || queryOperation == QueryOperation.queryAll || queryOperation == QueryOperation.streamAll
                            || queryOperation == QueryOperation.executeAndGetOutParameters) && !isProcedure) {
                        throw new UnsupportedOperationException(
                                "QueryOperation.listAll/queryAll/streamAll/executeAndGetOutParameters are only supported by @Query methods with procedure=true but method: "
                                        + fullClassMethodName + " does not have procedure=true");
                    }

                    if (isBatch && !((stmtParamLen == 1 && Collection.class.isAssignableFrom(paramTypes[stmtParamIndexes[0]])) || (stmtParamLen == 2
                            && Collection.class.isAssignableFrom(paramTypes[stmtParamIndexes[0]]) && int.class.equals(paramTypes[stmtParamIndexes[1]])))) {
                        throw new UnsupportedOperationException("For batch operations(" + fullClassMethodName
                                + "), the first parameter must be Collection. The second parameter is optional, it only can be int if it's set");
                    }

                    // Only the INSERT and update paths execute the batch rows; a query binds no statement parameters for a batch
                    // method, so it either failed on every call with an unset parameter or silently ignored the batch Collection.
                    if (isBatch && isQuery) {
                        throw new UnsupportedOperationException("Batch execution is only supported for INSERT/UPDATE/DELETE statements and procedures"
                                + " executed as updates, not for the query of method: " + fullClassMethodName);
                    }

                    final MappedByKey mappedByKeyAnno = method.getAnnotation(MappedByKey.class);
                    final MergedById mergedByIdAnno = method.getAnnotation(MergedById.class);
                    final PrefixFieldMapping prefixFieldMappingAnno = method.getAnnotation(PrefixFieldMapping.class);

                    if (!isQuery) {
                        if (fetchColumn != null) {
                            throw new IllegalArgumentException(
                                    "@FetchColumnByEntityClass is only supported on query methods, not on non-query method: " + fullClassMethodName);
                        }
                        if (mappedByKeyAnno != null) {
                            throw new IllegalArgumentException(
                                    "@MappedByKey is only supported on query methods, not on non-query method: " + fullClassMethodName);
                        }
                        if (mergedByIdAnno != null) {
                            throw new IllegalArgumentException(
                                    "@MergedById is only supported on query methods, not on non-query method: " + fullClassMethodName);
                        }
                        if (prefixFieldMappingAnno != null) {
                            throw new IllegalArgumentException(
                                    "@PrefixFieldMapping is only supported on query methods, not on non-query method: " + fullClassMethodName);
                        }
                    }

                    final String mappedByKey = mappedByKeyAnno == null ? null
                            : Strings.isNotEmpty(mappedByKeyAnno.value()) ? mappedByKeyAnno.value() : oneIdPropName;

                    if (mappedByKeyAnno != null && Strings.isEmpty(mappedByKey)) {
                        throw new IllegalArgumentException("Mapped Key name can't be null or empty in method: " + fullClassMethodName);
                    }

                    if (Strings.isNotEmpty(mappedByKey)) {
                        // Resolved through the bean info, as the query function reads the key: Beans.getPropGetter has no getter
                        // for a property backed only by a public field, so such a key was rejected here although it maps fine.
                        final PropInfo mappedByKeyPropInfo = entityInfo.getPropInfo(mappedByKey);

                        if (mappedByKeyPropInfo == null) {
                            throw new IllegalArgumentException(
                                    "No property found by mapped key: " + mappedByKey + " in entity class: " + ClassUtil.getCanonicalClassName(entityClass));
                        }

                        if (!(queryOperation == QueryOperation.DEFAULT || queryOperation == QueryOperation.list)) {
                            throw new IllegalArgumentException("QueryOperation for method annotated by @MappedByKey can't be: " + queryOperation
                                    + " in method: " + fullClassMethodName + ". It must be QueryOperation.DEFAULT or QueryOperation.list");
                        }

                        final Class<?> firstReturnEleType = getFirstReturnEleType(method, daoTypeBindings);
                        final Class<?> secondReturnEleType = getSecondReturnEleType(method, daoTypeBindings);

                        if (!(Map.class.isAssignableFrom(effectiveReturnType)
                                && (firstReturnEleType != null && firstReturnEleType.isAssignableFrom(ClassUtil.wrap(mappedByKeyPropInfo.clazz)))
                                && (secondReturnEleType != null) && secondReturnEleType.isAssignableFrom(entityClass))) {
                            // WHY the resolved type is named, here and in the return-type messages below: the checks read the type
                            // the DAO binds a generic intermediate interface's type variable to, but the message printed the
                            // declared one ("It can't be: M").
                            throw new IllegalArgumentException("The return type of method(" + fullClassMethodName
                                    + ") annotated by @MappedByKey must be: Map<K, V> with concrete (non-wildcard) type arguments, K being "
                                    + ClassUtil.getSimpleClassName(ClassUtil.wrap(mappedByKeyPropInfo.clazz)) + " or a supertype and V being "
                                    + ClassUtil.getSimpleClassName(entityClass) + " or a supertype. It can't be: "
                                    + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                        }

                        final Class<? extends Map> mapClass = mappedByKeyAnno.mapClass();

                        // The proxy returns an instance of mapClass, so it must also satisfy a more-specific
                        // declared return type (for example LinkedHashMap). Without this check a method that
                        // returned LinkedHashMap while using the default HashMap factory initialized normally,
                        // then failed with ClassCastException only after the query had executed.
                        if (!effectiveReturnType.isAssignableFrom(mapClass)) {
                            throw new IllegalArgumentException("The mapClass: " + ClassUtil.getCanonicalClassName(mapClass)
                                    + " configured by @MappedByKey on method: " + fullClassMethodName + " is not assignable to the declared return type: "
                                    + ClassUtil.getCanonicalClassName(effectiveReturnType));
                        }

                        if (mapClass.isInterface() || Modifier.isAbstract(mapClass.getModifiers()) || !Modifier.isPublic(mapClass.getModifiers())) {
                            throw new IllegalArgumentException(
                                    "The mapClass: " + ClassUtil.getCanonicalClassName(mapClass) + " configured by @MappedByKey on method: "
                                            + fullClassMethodName + " must be a public concrete Map implementation with a public no-argument constructor");
                        }

                        try {
                            mapClass.getConstructor();
                        } catch (final NoSuchMethodException e) {
                            throw new IllegalArgumentException("The mapClass: " + ClassUtil.getCanonicalClassName(mapClass)
                                    + " configured by @MappedByKey on method: " + fullClassMethodName + " must have a public no-argument constructor", e);
                        }
                    }

                    final List<String> mergedByIds = mergedByIdAnno == null ? null
                            : Splitter.with(',')
                                    .trimResults()
                                    // split("") yields [""]: without this an id-less entity skipped the empty check below.
                                    .omitEmptyStrings()
                                    .split(Strings.isNotEmpty(mergedByIdAnno.value()) ? mergedByIdAnno.value()
                                            : (Strings.isNotEmpty(mappedByKey) ? mappedByKey : Strings.join(idPropNameList, ",")));

                    if (mergedByIdAnno != null && N.isEmpty(mergedByIds)) {
                        throw new IllegalArgumentException("Merged id name(s) can't be null or empty in method: " + fullClassMethodName);
                    }

                    if (N.notEmpty(mergedByIds)) {
                        if (Strings.isNotEmpty(mappedByKey)) {
                            if (!(mergedByIds.size() == 1 && mappedByKey.equals(mergedByIds.get(0)))) {
                                throw new IllegalArgumentException("The key/id annotated by @MappedByKey and @MergedById on method(" + fullClassMethodName
                                        + ") must be same if both MappedByKey and MergedById are annotated. But they are: \"" + mappedByKey + "\", "
                                        + mergedByIds);
                            }
                        } else {
                            for (final String mergedById : mergedByIds) {
                                // Through the bean info, as for @MappedByKey above: a field-only property has no getter.
                                if (entityInfo.getPropInfo(mergedById) == null) {
                                    throw new IllegalArgumentException("No property found by merged id: " + mergedById + " in entity class: "
                                            + ClassUtil.getCanonicalClassName(entityClass));
                                }
                            }

                            if (!(queryOperation == QueryOperation.DEFAULT || queryOperation == QueryOperation.findFirst
                                    || queryOperation == QueryOperation.findOnlyOne || queryOperation == QueryOperation.list)) {
                                throw new IllegalArgumentException("QueryOperation for method annotated by @MergedById can't be: " + queryOperation
                                        + " in method: " + fullClassMethodName
                                        + ". It must be QueryOperation.DEFAULT, QueryOperation.findFirst, QueryOperation.findOnlyOne or QueryOperation.list");
                            }

                            final Class<?> firstReturnEleType = getFirstReturnEleType(method, daoTypeBindings);

                            // java.util.Optional return types are already rejected unconditionally above,
                            // so only u.Optional can reach here.
                            if (!(((Collection.class.isAssignableFrom(queryReturnType)
                                    && (queryOperation == QueryOperation.list || queryOperation == QueryOperation.DEFAULT))
                                    || (u.Optional.class.isAssignableFrom(effectiveReturnType) && (queryOperation == QueryOperation.findFirst
                                            || queryOperation == QueryOperation.findOnlyOne || queryOperation == QueryOperation.DEFAULT)))
                                    && (firstReturnEleType != null && firstReturnEleType.isAssignableFrom(entityClass)))) {
                                throw new IllegalArgumentException("The return type of method(" + fullClassMethodName
                                        + ") annotated by @MergedById must be: Optional/List/Collection/Iterable with a concrete (non-wildcard) element type that is "
                                        + ClassUtil.getSimpleClassName(entityClass) + " or a supertype. It can't be: "
                                        + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                            }
                        }
                    }

                    final Map<String, String> prefixFieldMap = prefixFieldMappingAnno == null || Strings.isEmpty(prefixFieldMappingAnno.value()) ? null
                            : MapSplitter.with(",", "=").trimResults().split(prefixFieldMappingAnno.value());

                    if (N.notEmpty(prefixFieldMap)) {
                        if (!(queryOperation == QueryOperation.DEFAULT || queryOperation == QueryOperation.findFirst
                                || queryOperation == QueryOperation.findOnlyOne || queryOperation == QueryOperation.list
                                || queryOperation == QueryOperation.query || queryOperation == QueryOperation.stream)) {
                            throw new IllegalArgumentException("QueryOperation for method annotated by @PrefixFieldMapping can't be: " + queryOperation
                                    + " in method: " + fullClassMethodName
                                    + ". It must be QueryOperation.DEFAULT, QueryOperation.findFirst, QueryOperation.findOnlyOne, QueryOperation.list, QueryOperation.stream and QueryOperation.query");
                        }

                        final Class<?> firstReturnEleType = getFirstReturnEleType(method, daoTypeBindings);
                        // WHY: Without @MappedByKey/@MergedById, @PrefixFieldMapping only applies to Dataset (when
                        // fetchColumnByEntityClass=true) or row-mapped concrete beans (Collection/Iterable/Stream,
                        // row-mapped u.Optional, or direct bean return). Nullable, Map without @MappedByKey,
                        // queryForSingle*/queryForUnique* Optional, and non-bean supertypes like Object ignore or
                        // cannot use prefix mapping.
                        final boolean isPrefixRowMappedOptional = u.Optional.class.isAssignableFrom(effectiveReturnType)
                                && !(queryOperation == QueryOperation.DEFAULT
                                        && (methodName.startsWith("queryForSingle") || methodName.startsWith("queryForUnique")));
                        // WHY: A Collection-returning method with a single-query prefix (e.g. List<Item> getItems())
                        // or op = findFirst/findOnlyOne is dispatched as a single-row query rather than a list query;
                        // accepting it here would pass init and crash at runtime in BiRowMapper.to(List.class, ...).
                        final boolean isPrefixContainer = (Collection.class.isAssignableFrom(queryReturnType)
                                && isListQuery(method, daoTypeBindings, queryReturnType, queryOperation, fullClassMethodName))
                                || Stream.class.isAssignableFrom(effectiveReturnType) || isPrefixRowMappedOptional;
                        final boolean isDirectPrefixTarget = !isPrefixContainer && !Map.class.isAssignableFrom(effectiveReturnType)
                                && !Nullable.class.isAssignableFrom(effectiveReturnType) && isConcretePrefixTargetBean(effectiveReturnType, entityClass);
                        final boolean isContainerPrefixTarget = isPrefixContainer && firstReturnEleType != null
                                && isConcretePrefixTargetBean(firstReturnEleType, entityClass);

                        if (!(Strings.isNotEmpty(mappedByKey) || N.notEmpty(mergedByIds) || Dataset.class.isAssignableFrom(effectiveReturnType)
                                || isDirectPrefixTarget || isContainerPrefixTarget)) {
                            throw new IllegalArgumentException("The return type of method(" + fullClassMethodName
                                    + ") annotated by @PrefixFieldMapping must be: Optional/List/Collection/Stream with a concrete (non-wildcard) element type that is "
                                    + ClassUtil.getSimpleClassName(entityClass) + " or a supertype/subtype bean, Dataset, or "
                                    + ClassUtil.getSimpleClassName(entityClass) + ". It can't be: "
                                    + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                        }

                        // A Dataset is only built through the entity class (where the prefix mapping applies) when
                        // fetchColumnByEntityClass is enabled; otherwise the annotation would be silently ignored.
                        if (Dataset.class.isAssignableFrom(effectiveReturnType) && !fetchColumnByEntityClass) {
                            throw new IllegalArgumentException("@PrefixFieldMapping on the Dataset-returning method (" + fullClassMethodName
                                    + ") requires fetchColumnByEntityClass=true (see @FetchColumnByEntityClass/DaoConfig)");
                        }

                        // The class the rows are mapped into (see createQueryFunctionByMethod): a @MappedByKey/@MergedById method
                        // merges, and a Dataset method reads, through the DAO's entity class; any other method maps each row into
                        // the declared type, the return type itself or its element type. Only the merge applies the entries at
                        // nested levels: a Dataset method maps the leading segment of a label onto a property of the entity class
                        // (see JdbcUtil.checkPrefix). WHY: a nested-level entry ("c=city" for the label "a.c.code") was accepted on
                        // a Dataset method and then ignored, the column being read untyped.
                        final boolean mergesThroughEntityClass = Strings.isNotEmpty(mappedByKey) || N.notEmpty(mergedByIds);
                        final boolean mapsThroughEntityClass = mergesThroughEntityClass || Dataset.class.isAssignableFrom(effectiveReturnType);

                        checkPrefixFieldNames(prefixFieldMap,
                                mapsThroughEntityClass ? entityClass : (isDirectPrefixTarget ? effectiveReturnType : firstReturnEleType),
                                mergesThroughEntityClass, fullClassMethodName);
                    }

                    final Jdbc.BiParametersSetter<AbstractQuery<?, ?>, Object[]> parametersSetter = createParametersSetter(queryInfo, fullClassMethodName,
                            paramTypes, parameters);
                    // The single named parameter such a batch binds its elements to is only known once the fragments are expanded:
                    // expanded (and checked) before the batch's transaction scope begins, see expandSingleBatchParameterSql,
                    // which resolves the name each call binds by.
                    // Without fragment parameters the static SQL is checked at DAO creation (see createSingleBatchParameterSetter).
                    final boolean expandsSingleBatchParameterSql = isBatch && isSingleParameter && queryInfo.isNamedQuery && !queryInfo.isProcedure
                            && queryInfo.fragmentsContainNamedParameters && fragmentParamLen > 0;
                    // null when expandsSingleBatchParameterSql.
                    final Jdbc.BiParametersSetter<? super AbstractQuery<?, ?>, Object> staticSingleBatchParameterSetter = isBatch && isSingleParameter
                            ? createSingleBatchParameterSetter(queryInfo, fragmentParamLen > 0, fullClassMethodName)
                            : null;

                    final MethodQuery methodQuery = new MethodQuery(queryInfo, fragments, returnGeneratedKeys, generatedKeyColumnNames, outParameters,
                            parametersSetter,
                            fetchConfiguration(queryInfo, method, daoTypeBindings, effectiveReturnType, queryReturnType, mergedByIdAnno, fullClassMethodName));

                    if (isQuery) {
                        // QueryParameters.resolve rejects callback arguments until the dispatch feature is enabled.
                        final Throwables.BiFunction<AbstractQuery<?, ?>, Object[], Object, SQLException> queryFunc = createQueryFunctionByMethod(entityClass,
                                method, daoTypeBindings, mappedByKey, mergedByIds, prefixFieldMap, fetchColumnByEntityClass, false, false, queryOperation,
                                isProcedure, fullClassMethodName);

                        call = (proxy, args) -> {
                            final AbstractQuery<?, ?> preparedQuery = methodQuery.prepareQuery(proxy, workDataSourceOf.apply(proxy), args, null, null);

                            try {
                                if (isStreamReturn) {
                                    BoundInputs.markStreamSource(args, preparedQuery);
                                }
                                return queryFunc.apply(preparedQuery, args);
                            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                                // The query function can fail before it reaches the execution method that closes the query, e.g. while
                                // resolving a row mapper or result collection supplier (non-bean @PrefixFieldMapping targets are already
                                // rejected at DAO init). Close the query so its statement and connection are not leaked; closing a
                                // query that the execution method already closed is a no-op.
                                preparedQuery.closeSuppressingFailure(e);
                                throw e;
                            }
                        };
                    } else if (queryInfo.isInsert) {
                        if (isNoId && !isVoidReturn) {
                            throw new UnsupportedOperationException("The return type of insert operations(" + fullClassMethodName
                                    + ") for no id entities only can be: void/Void. It can't be: " + effectiveReturnType);
                        }

                        // A non-CRUD DAO declares no ID type, but the ids it returns still have one: the id property's type, or
                        // EntityId for a composite id (see isCompositeIdAsEntityId). Without checking against it, a narrower return
                        // type (e.g. int for a long id) was accepted and the method failed with ClassCastException only after the
                        // row had been inserted. A composite EntityId is returned as a Seid, so Seid (or any supertype) is accepted too.
                        // The check applies only to a method that may insert the DAO entity (mayInsertEntity): an INSERT into another
                        // table (e.g. an audit row from a String) returns that table's key, not the entity's id, and keeps any return type.
                        final Class<?> returnedIdClass = isCompositeIdAsEntityId ? Seid.class
                                : (idClass != null || isNoId ? idClass : (isOneId ? idPropInfo.clazz : EntityId.class));
                        // A positional value, @Bind or collectionAsSingleParameter can serialize the
                        // entire bean into one column, even one named :id. It did not bind the ID
                        // property, whose getter may reject access before its generated key is set.
                        final boolean bindsEntityProperties = isNamedQuery && !isProcedure && !isSingleParameter
                                && (isBatch || stmtParamLen == 1 && parameters.names[0] == null);

                        if (!isBatch) {
                            final boolean isOptionalIdReturn = u.Optional.class.equals(effectiveReturnType);
                            final Class<?> declaredIdReturnType = isOptionalIdReturn ? getFirstReturnEleType(method, daoTypeBindings) : effectiveReturnType;

                            if (mayInsertEntity && !(isVoidReturn || (declaredIdReturnType != null
                                    && (returnedIdClass == null || ClassUtil.wrap(declaredIdReturnType).isAssignableFrom(ClassUtil.wrap(returnedIdClass)))))) {
                                throw new UnsupportedOperationException("The return type of insert operations(" + fullClassMethodName
                                        + ") only can be: void/Void, the 'ID' type (or a supertype), or Optional<ID>. It can't be: "
                                        + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                            }

                            // Entity arguments keep their ID contract; other arguments return the declared key type.
                            // Fall back to N.defaultValueOf(effectiveReturnType) on the entity branch too so primitive
                            // return types (long/int) never NPE on INSERT IGNORE / empty generated keys with null entity ID.
                            final TriFunction<Optional<Object>, Object, Boolean, ?> insertResultConverter = isVoidReturn ? (ret, entity, isEntity) -> null
                                    : (isOptionalIdReturn
                                            ? (ret, entity, isEntity) -> isEntity ? ret : ret.map(key -> convertGeneratedKey(key, declaredIdReturnType))
                                            : (ret, entity, isEntity) -> {
                                                if (isEntity) {
                                                    final Object value = ret.orElseGet(() -> idGetter.apply(entity));
                                                    return value == null ? N.defaultValueOf(effectiveReturnType) : value;
                                                }
                                                return ret.map(key -> convertGeneratedKey(key, declaredIdReturnType))
                                                        .orElse(N.defaultValueOf(effectiveReturnType));
                                            });

                            call = (proxy, args) -> {
                                // Only the DAO entity carries the id property a generated key is written to (and read from);
                                // any other bean argument, e.g. of an INSERT into another table, must be left untouched.
                                final boolean isEntity = stmtParamLen == 1 && entityClass.isInstance(args[stmtParamIndexes[0]]);
                                final Object entity = isEntity ? args[stmtParamIndexes[0]] : null;

                                if (!returnGeneratedKeys) {
                                    // No generated key was requested, so none can be read back: calling getGeneratedKeys() anyway
                                    // fails on drivers that require keys to be requested up front (e.g. MySQL Connector/J).
                                    methodQuery.prepareQuery(proxy, workDataSourceOf.apply(proxy), args, null, null).update();

                                    return insertResultConverter.apply(Optional.empty(), entity, isEntity);
                                }

                                final Jdbc.BiRowMapper<Object> entityKeyExtractor = getIdExtractor(idExtractorHolder, idExtractor, proxy);
                                // The argument's class does not identify the INSERT destination. Entity arguments used
                                // as audit/copy parameters must neither use the entity extractor nor receive the other ID.
                                final CustomInsertKeys generatedKeys = new CustomInsertKeys(entityKeyExtractor, isDefaultIdTester, declaredIdReturnType,
                                        isVoidReturn);
                                final Jdbc.BiRowMapper<Object> keyExtractor = generatedKeys;
                                final Predicate<Object> defaultKeyTester = generatedKeys::isDefault;

                                // Use the same route for the statement and the rollback action for the ID it returns.
                                final javax.sql.DataSource dataSource = workDataSourceOf.apply(proxy);
                                final EnclosingIdSnapshot enclosingIds = isEntity && !isNoId
                                        ? new EnclosingIdSnapshot(dataSource, List.of(entity), idPropNameList, entityInfo)
                                        : null;

                                final Optional<Object> id = methodQuery.prepareQuery(proxy, dataSource, args, generatedKeys, null)
                                        .insert(keyExtractor, defaultKeyTester);

                                if (isEntity && generatedKeys.entityTable && id.isPresent() && !holdsReturnedId(entity, id.get(),
                                        isOneId && bindsEntityProperties && enclosingIds.mayBindId(generatedKeys.insertSql, entity.getClass()), idGetter)) {
                                    EnclosingIdSnapshot.write(enclosingIds, () -> idSetter.accept(id.get(), entity));

                                    if (!isOneId && !isVoidReturn) {
                                        // A composite id may come back partial (see the built-in insert); return the entity's full id.
                                        return insertResultConverter.apply(Optional.of(idGetter.apply(entity)), entity, isEntity);
                                    }
                                }

                                return insertResultConverter.apply(id, entity, isEntity && generatedKeys.entityTable);
                            };
                        } else {
                            final boolean canReturnArrayList = List.class.isAssignableFrom(effectiveReturnType)
                                    && effectiveReturnType.isAssignableFrom(ArrayList.class);
                            final Class<?> declaredBatchIdType = canReturnArrayList ? getFirstReturnEleType(method, daoTypeBindings) : null;

                            // A batch INSERT that cannot insert the DAO entity still needs a List return type: its keys come back as a List.
                            if (!(isVoidReturn || (canReturnArrayList && (!mayInsertEntity || (declaredBatchIdType != null
                                    && (returnedIdClass == null || ClassUtil.wrap(declaredBatchIdType).isAssignableFrom(ClassUtil.wrap(returnedIdClass)))))))) {
                                throw new UnsupportedOperationException(
                                        "The return type of batch insert operations(" + fullClassMethodName + ") only can be: void/Void/List<ID>. It can't be: "
                                                + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                            }

                            call = (proxy, args) -> {
                                final Collection<?> input = (Collection<?>) args[stmtParamIndexes[0]];
                                int batchSize = tmpBatchSize;

                                if (stmtParamLen == 2) {
                                    batchSize = (Integer) args[stmtParamIndexes[1]];
                                }

                                if (batchSize == 0) {
                                    batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
                                }

                                N.checkArgPositive(batchSize, cs.batchSize);

                                // Rendering a fragment can invoke application code. Capture rows before expansion, even for a single chunk.
                                final List<?> batchParameters = orderedBatchRows(input);

                                // Checked before the transaction scope begins, also for a null or empty batch (see expandSingleBatchParameterSql).
                                final ExpandedSql expandedSql = expandsSingleBatchParameterSql
                                        ? expandSingleBatchParameterSql(queryInfo, args, fragments, fullClassMethodName)
                                        : null;
                                final Jdbc.BiParametersSetter<? super AbstractQuery<?, ?>, Object> singleBatchParameterSetter = expandedSql == null
                                        ? staticSingleBatchParameterSetter
                                        : bindSingleBatchParameter(expandedSql.singleBatchParamName());

                                if (N.isEmpty(batchParameters)) {
                                    return isVoidReturn ? null : new ArrayList<>(0);
                                }

                                final boolean isEntityBatch = returnGeneratedKeys && mayInsertEntity
                                        && isEntityInsertBatch(batchParameters, entityClass, insertsEntitiesByDeclaration);
                                final Jdbc.BiRowMapper<Object> entityKeyExtractor = returnGeneratedKeys ? getIdExtractor(idExtractorHolder, idExtractor, proxy)
                                        : null;
                                final CustomInsertKeys generatedKeys = returnGeneratedKeys
                                        ? new CustomInsertKeys(entityKeyExtractor, isDefaultIdTester, declaredBatchIdType, isVoidReturn)
                                        : null;

                                // A second dataSource() call could prepare the batch outside the transaction opened below.
                                final javax.sql.DataSource dataSource = workDataSourceOf.apply(proxy);
                                final EnclosingIdSnapshot enclosingIds = isEntityBatch
                                        ? new EnclosingIdSnapshot(dataSource, batchParameters, idPropNameList, entityInfo)
                                        : null;

                                List<Object> ids = null;
                                Throwable failureAfterCommit = null;

                                if (batchParameters.size() == 1) {
                                    final AbstractQuery<?, ?> preparedQuery = methodQuery.prepareQuery(proxy, dataSource, args, generatedKeys, expandedSql);

                                    if (isSingleParameter) {
                                        preparedQuery.addBatchParameters(batchParameters, singleBatchParameterSetter);
                                    } else {
                                        preparedQuery.addBatchParameters(batchParameters);
                                    }

                                    ids = executeCustomBatchInsert(preparedQuery, generatedKeys);
                                    if (generatedKeys != null) {
                                        ids = generatedKeys.finishBatch(ids, isEntityBatch);
                                    }
                                } else {
                                    // Transactional whenever there is more than one element, also when all fit in one JDBC batch: every chunk of this
                                    // multi-row call commits or rolls back together (CHANGES.md 4.9.3), and inside a Spring-managed transaction the
                                    // scope participates in it (its outcome is Spring's) instead of committing Spring's connection.
                                    final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);
                                    Throwable failure = null;

                                    try {
                                        final int chunkSize = batchSize;
                                        ids = JdbcFailures.useAndClose(
                                                methodQuery.prepareQuery(proxy, dataSource, args, generatedKeys, expandedSql).closeAfterExecution(false),
                                                preparedQuery -> Seq.of(batchParameters, SQLException.class).split(chunkSize).flatmap(chunk -> {
                                                    if (isSingleParameter) {
                                                        preparedQuery.addBatchParameters(chunk, singleBatchParameterSetter);
                                                    } else {
                                                        preparedQuery.addBatchParameters(chunk);
                                                    }
                                                    return executeCustomBatchInsert(preparedQuery, generatedKeys);
                                                }).toList());
                                        if (generatedKeys != null) {
                                            ids = generatedKeys.finishBatch(ids, isEntityBatch);
                                        }

                                        tran.commit();
                                    } catch (final Throwable e) { //NOSONAR
                                        failure = e;

                                        // commit() can still throw from the connection cleanup after the commit went through: the rows
                                        // exist then, so the keys they returned are still written back below (as the built-in batchInsert
                                        // does) before rethrowing; the entities used to keep null IDs for committed rows.
                                        if (tran.status() != SqlTransaction.Status.COMMITTED) {
                                            throw e;
                                        }

                                        failureAfterCommit = e;
                                    } finally {
                                        JdbcUtil.rollbackAfterTransactionCommand(tran, failure);
                                    }
                                }

                                try {
                                    // A DAO entity may only supply parameters for another table; its original ID must survive.
                                    final boolean isEntity = isEntityBatch && generatedKeys.entityTable;

                                    if (isEntity) {
                                        final ParsedSql propertySql = bindsEntityProperties ? generatedKeys.insertSql : null;
                                        ids = applyBatchInsertKeys(batchParameters, ids, isOneId, !isVoidReturn, propertySql, batchSize, idGetter, idSetter,
                                                enclosingIds, daoLogger);
                                    } else if (N.notEmpty(ids) && ids.size() != batchParameters.size()) {
                                        warnKeyCountMismatch(daoLogger, ids.size(), batchParameters.size());
                                    }
                                } catch (final Throwable keyFailure) {
                                    throw keepPrimaryFailure(failureAfterCommit, keyFailure);
                                }

                                if (failureAfterCommit != null) {
                                    throw failureAfterCommit;
                                }

                                if (isVoidReturn) {
                                    return null;
                                }

                                return effectiveReturnType.isInstance(ids) ? ids : new ArrayList<>(ids);
                            };
                        }
                    } else if (isUpdate) {
                        if (!isUpdateReturnType) {
                            throw new UnsupportedOperationException("The return type of update/delete operations(" + fullClassMethodName
                                    + ") only can be: int/Integer/long/Long/boolean/Boolean/void/Void. It can't be: " + effectiveReturnType);
                        }

                        final LongFunction<?> updateResultConverter = isVoidReturn ? updatedRecordCount -> null
                                : (Boolean.class.equals(ClassUtil.wrap(effectiveReturnType)) ? updatedRecordCount -> updatedRecordCount > 0
                                        : (Integer.class.equals(ClassUtil.wrap(effectiveReturnType)) ? Numbers::toIntExact : LongFunction.identity()));

                        final boolean isLargeUpdate = queryOperation == QueryOperation.largeUpdate || (queryOperation == QueryOperation.DEFAULT
                                && (effectiveReturnType.equals(long.class) || effectiveReturnType.equals(Long.class)));

                        if (!isBatch) {
                            call = (proxy, args) -> {
                                final AbstractQuery<?, ?> preparedQuery = methodQuery.prepareQuery(proxy, workDataSourceOf.apply(proxy), args, null, null);

                                final long updatedRecordCount = isLargeUpdate ? preparedQuery.largeUpdate() : preparedQuery.update();

                                return updateResultConverter.apply(updatedRecordCount);
                            };

                        } else {
                            call = (proxy, args) -> {
                                int batchSize = tmpBatchSize;

                                if (stmtParamLen == 2) {
                                    batchSize = (Integer) args[stmtParamIndexes[1]];
                                }

                                if (batchSize == 0) {
                                    batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
                                }

                                N.checkArgPositive(batchSize, cs.batchSize);

                                final List<?> batchParameters = orderedBatchRows((Collection<?>) args[stmtParamIndexes[0]]);

                                // Checked before the transaction scope begins, also for a null or empty batch (see expandSingleBatchParameterSql).
                                final ExpandedSql expandedSql = expandsSingleBatchParameterSql
                                        ? expandSingleBatchParameterSql(queryInfo, args, fragments, fullClassMethodName)
                                        : null;
                                final Jdbc.BiParametersSetter<? super AbstractQuery<?, ?>, Object> singleBatchParameterSetter = expandedSql == null
                                        ? staticSingleBatchParameterSetter
                                        : bindSingleBatchParameter(expandedSql.singleBatchParamName());

                                if (N.isEmpty(batchParameters)) {
                                    return updateResultConverter.apply(0);
                                }

                                final javax.sql.DataSource dataSource = workDataSourceOf.apply(proxy);

                                if (batchParameters.size() == 1) {
                                    final AbstractQuery<?, ?> preparedQuery = methodQuery.prepareQuery(proxy, dataSource, args, null, expandedSql);
                                    return updateResultConverter
                                            .apply(executeUpdateChunk(preparedQuery, batchParameters, singleBatchParameterSetter, isLargeUpdate));
                                }

                                final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);
                                Throwable failure = null;

                                try {
                                    // Large update counts can overflow across chunks even if each individual batch fits.
                                    final int chunkSize = batchSize;
                                    final long total = JdbcFailures.useAndClose(
                                            methodQuery.prepareQuery(proxy, dataSource, args, null, expandedSql).closeAfterExecution(false),
                                            batchQuery -> Seq.of(batchParameters, SQLException.class)
                                                    .split(chunkSize)
                                                    .reduce(0L, (sum, chunk) -> Math.addExact(sum,
                                                            executeUpdateChunk(batchQuery, chunk, singleBatchParameterSetter, isLargeUpdate))));

                                    final Object result = updateResultConverter.apply(total);
                                    tran.commit();
                                    return result;
                                } catch (final Throwable e) { //NOSONAR
                                    failure = e;
                                    throw e;
                                } finally {
                                    JdbcUtil.rollbackAfterTransactionCommand(tran, failure);
                                }
                            };
                        }
                    } else {
                        throw new UnsupportedOperationException("Unsupported combination of SQL kind, QueryOperation (" + queryOperation + ") and return type ("
                                + effectiveReturnType + ") in method: " + fullClassMethodName);
                    }
                }

                if (!throwsSQLException) {
                    call = uncheckedSqlCall(call);
                }
            }

            if (isNonDBOperation) {
                // Directly declared DB-operation annotations on a @NonDBOperation method would have no effect: reject
                // them up front, while still letting type-level filters and inherited @Transactional be skipped.
                if (method.isAnnotationPresent(Transactional.class)) {
                    throw new UnsupportedOperationException("@Transactional is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }
                final CacheResult directCacheResult = method.getAnnotation(CacheResult.class);
                if (directCacheResult != null && directCacheResult.enabled()) {
                    throw new UnsupportedOperationException(
                            "@CacheResult(enabled = true) is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }
                final RefreshCache directRefreshCache = method.getAnnotation(RefreshCache.class);
                if (directRefreshCache != null && directRefreshCache.enabled()) {
                    throw new UnsupportedOperationException(
                            "@RefreshCache(enabled = true) is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(Handler.class) || method.isAnnotationPresent(Handlers.class)) {
                    throw new UnsupportedOperationException("@Handler is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(SqlLogEnabled.class)) {
                    throw new UnsupportedOperationException("@SqlLogEnabled is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }
                if (method.isAnnotationPresent(PerfLog.class)) {
                    throw new UnsupportedOperationException("@PerfLog is not supported on a @NonDBOperation method: " + fullClassMethodName);
                }

                nonDBOperationSet.add(method);
            } else {
                final Transactional transactionalAnno = metadata.transaction;
                final ResultShape resultKind = queryResultShape(resolvedQueryInfo, queryReturnType, method, daoTypeBindings);

                if (transactionalAnno != null) {
                    final Propagation propagation = transactionalAnno.propagation();

                    if (transactionalAnno.isolationLevel() == IsolationLevel.NONE
                            && (propagation == Propagation.REQUIRED || propagation == Propagation.MANDATORY || propagation == Propagation.REQUIRES_NEW)) {
                        throw new IllegalArgumentException(
                                "@Transactional(isolationLevel = IsolationLevel.NONE) is not supported with propagation " + propagation + " on method: "
                                        + fullClassMethodName + " because Connection.TRANSACTION_NONE is not a usable transaction isolation level");
                    }

                    if (propagation != Propagation.SUPPORTS && propagation != Propagation.MANDATORY) {
                        // REQUIRED/REQUIRES_NEW can complete a transaction before consumption. NOT_SUPPORTED/NEVER
                        // enforce a non-transactional context only for the duration of the invocation.
                        if (isSingleUseResultType(effectiveReturnType)) {
                            throw new UnsupportedOperationException("@Transactional with propagation " + propagation
                                    + " is not supported on a stream-returning or Seq/Iterator-returning method or one returning a JDBC query: "
                                    + fullClassMethodName + ". Consume the result inside the transactional method");
                        }

                        if (!Modifier.isFinal(effectiveReturnType.getModifiers()) || effectiveReturnType == u.Optional.class
                                || effectiveReturnType == u.Nullable.class || effectiveReturnType == java.util.Optional.class) {
                            // A default method declared to return e.g. Object can still hand back a live query. Detect
                            // this inside the transaction, before committing and releasing the result's connection.
                            final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body = call;
                            call = (proxy, args) -> {
                                final Object result = body.apply(proxy, args);

                                if (singleUseResult(result) != null) {
                                    throw closeUndeliveredResult(result, args, resultKind, new UnsupportedOperationException("@Transactional with propagation "
                                            + propagation + " cannot return a live query or lazy result from " + fullClassMethodName));
                                }

                                return result;
                            };
                        }
                    }
                }

                final SqlLogEnabled sqlLogAnno = methodAnnotation(method.getAnnotation(SqlLogEnabled.class), methodName, daoClassSqlLogAnnos);
                final PerfLog perfLogAnno = methodAnnotation(method.getAnnotation(PerfLog.class), methodName, daoClassPerfLogAnnos);

                call = withInvocationScope(call, transactionalAnno, sqlLogAnno, perfLogAnno, daoLogger, simpleClassMethodName, fullClassMethodName,
                        dataSourceOverridden, resultKind);

                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method,
                        ImmutableList.wrap(N.toList(method.getParameterTypes())), method.getReturnType());

                // Classify read vs write and built-in refresh/batchRefresh BEFORE resolving type-level @CacheResult /
                // @RefreshCache so broad filters never cache writes/refresh or attach cache invalidation to read-only @Query methods.
                final QueryInfo customQueryInfo = resolvedQueryInfo != null ? resolvedQueryInfo
                        : (queryAnno != null && Modifier.isAbstract(method.getModifiers()) ? resolveQuery(queryAnno, newSqlMapper) : null);
                // A custom @Query is a write exactly when the custom-method dispatch executes it as an update rather than a
                // query (same classification, e.g. a procedure with op DEFAULT and an int return is a write).
                final boolean isCustomWriteQuery = customQueryInfo != null && !isExecutedAsQuery(customQueryInfo, effectiveReturnType);

                final boolean isQueryMethod = JdbcUtil.IS_QUERY_METHOD.test(method) && !isCustomWriteQuery;
                // An explicit SELECT remains a read even when its method name starts with "execute" or "update".
                final boolean isUpdateMethod = customQueryInfo == null ? JdbcUtil.IS_UPDATE_METHOD.test(method) : isCustomWriteQuery;
                final boolean isBuiltInRefreshMethod = ("refresh".equals(methodName) || "batchRefresh".equals(methodName))
                        && (crudOperation || (methodAliases != null && N.anyMatch(methodAliases,
                                alias -> !alias.isBridge() && !alias.isSynthetic() && DaoUtil.isCrudDaoOperationDeclaringClass(alias.getDeclaringClass()))));

                final boolean joinCacheOperation = joinOperation
                        || (builtInAlias != null && DaoUtil.isJoinEntityHelperDeclaringClass(builtInAlias.getDeclaringClass()));
                if (metadata.defaultHandle != null && !directDaoOp && !directCrudOp && !directJoinOp && DaoUtil.isJoinEntityDeleteOps(daoInterface)) {
                    // Interface.super can enter the executor helper without another proxy invocation.
                    // The default may open its own scope or read again as soon as the workers return.
                    final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body = call;
                    call = (proxy, args) -> DaoUtil.withJoinDeleteObserver(proxy, (names, count, source) -> {
                        final List<Jdbc.DaoCache> scopes = JdbcUtil.daoCachesToRefresh(JdbcUtil.localThreadCache_TL.get(), null);
                        if (scopes.isEmpty()) {
                            return;
                        }

                        final Set<String> tables = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                        // Include self-joins here. The source write interceptor runs only after the default returns.
                        addJoinDeleteTables(tables, joinBeanInfo, namingPolicy, names);
                        if (!isUpdateMethod) {
                            // A differently named wrapper may have no write interceptor of its own.
                            tables.add(tableName);
                        }

                        final boolean custom = needsCustomCacheKey(scopes);
                        final String suffix;
                        if (custom) {
                            final String route = routedCacheIds == null || source == null || source == primaryDataSource ? daoId : routedCacheIds.get(source);
                            final String key = JdbcUtil.createCacheKey(tableName, metadata.cacheName, route, args, daoLogger);
                            suffix = Strings.isNotEmpty(key) ? key.substring(metadata.cacheName.length() + cacheTableKey.length())
                                    : route + JdbcUtil.CACHE_KEY_SEPARATOR;
                        } else {
                            suffix = null;
                        }

                        // Workers commit independently. A transaction surrounding the default method
                        // must not postpone or cancel the invalidation of their completed changes.
                        Throwable failure = null;
                        for (final String table : tables) {
                            final String key = custom ? Strings.concat(metadata.cacheName, tableCacheKey(table), suffix) : tableCacheKey(table);
                            failure = new CacheRefresh(proxy, args, methodSignature, table, key, count, null, true, null, BatchWrite.NOT_BATCHED)
                                    .updateAll(scopes, null, failure);
                        }
                        if (failure instanceof final Error error) {
                            throw error;
                        }
                        if (failure instanceof final SQLException sql) {
                            throw sql;
                        }
                        if (failure != null) {
                            throw ExceptionUtil.toRuntimeException(failure, true);
                        }
                    }, () -> body.apply(proxy, args));
                }

                // Only the overloads that decide between insert and update need fresh reads.
                // A stale positive match can turn an insert into a silent zero-row update.
                final boolean isBuiltInUpsert = (daoOperation || crudOperation || builtInAlias != null)
                        && (("upsert".equals(methodName) && paramLen == 2 && paramTypes[1] == Condition.class)
                                || ("batchUpsert".equals(methodName) && paramLen == 3));

                if (isBuiltInRefreshMethod || isBuiltInUpsert) {
                    final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body = call;
                    // Writable DAOs support only the scoped cache. Write invalidation remains active during the bypass.
                    call = (proxy, args) -> isBuiltInUpsert && JdbcUtil.localThreadCache_TL.get() == null ? body.apply(proxy, args)
                            : withoutCachedReads(proxy, args, body);
                }

                // Paged methods, write methods, and built-in refresh/batchRefresh never inherit a type-level @CacheResult policy.
                final CacheResult methodCacheResultAnno = method.getAnnotation(CacheResult.class);
                if (methodCacheResultAnno != null && methodCacheResultAnno.enabled()) {
                    if (isUpdateMethod) {
                        throw new UnsupportedOperationException(
                                "@CacheResult(enabled = true) is not supported on write method: " + fullClassMethodName + ". Use @RefreshCache instead");
                    }
                    if (isBuiltInRefreshMethod) {
                        throw new UnsupportedOperationException("@CacheResult(enabled = true) is not supported on refresh method: " + fullClassMethodName);
                    }
                }
                final CacheResult cachePolicy = isUpdateMethod || isBuiltInRefreshMethod
                        || (!daoClassCacheResultAnnos.isEmpty() && Strings.containsAnyIgnoreCase(methodName, "page", "paginate")) ? methodCacheResultAnno
                                : methodAnnotation(methodCacheResultAnno, methodName, daoClassCacheResultAnnos);

                final RefreshCache methodRefreshCacheAnno = method.getAnnotation(RefreshCache.class);
                // Custom read-only @Query methods never inherit a type-level @RefreshCache policy (for example, a SELECT
                // named "batchFind" or "saveReport" must not invalidate the cache unless explicitly annotated).
                final RefreshCache refreshPolicy = methodRefreshCacheAnno != null ? methodRefreshCacheAnno
                        : (customQueryInfo != null && !isCustomWriteQuery ? null : methodAnnotation(null, methodName, daoClassRefreshCacheAnnos));

                final CacheResult cacheResultAnno = cachePolicy != null && cachePolicy.enabled() ? cachePolicy : null;
                final RefreshCache refreshResultAnno = refreshPolicy != null && refreshPolicy.enabled() ? refreshPolicy : null;

                final long cacheLiveTime = cacheResultAnno == null ? 0 : cacheResultAnno.maxLiveTimeMillis();
                final long cacheMaxIdleTime = cacheResultAnno == null ? 0 : cacheResultAnno.maxIdleTimeMillis();

                // Live or single-use results (streams, iterators) and void can't be cached by the local thread cache
                // either: cloning them for the cache fails (or consumes the stream) and a cached stream can't be re-read.
                final boolean cacheableReturnType = effectiveReturnType != void.class && effectiveReturnType != Void.class
                        && !isSingleUseResultType(effectiveReturnType);
                final boolean isLocalThreadCacheableQueryMethod = isQueryMethod && !isBuiltInRefreshMethod && cacheableReturnType;
                final boolean isAnnotatedCacheResult = cacheResultAnno != null;
                final boolean isAnnotatedRefreshResult = refreshResultAnno != null;

                final boolean batchUpsert = crudOperation && "batchUpsert".equals(methodName);
                // A library default forwards its collections unchanged to another proxy call: a same-named overload
                // (batchInsert(Collection) to batchInsert(Collection, int), for example) or the method named by
                // forwardedMethodName. An application override of that method, or a handler running for the nested
                // call, can edit its local rows and columns. WHY: only batchUpsert gave them a mutable copy, so once
                // a cache scope, a cache annotation or @Transactional made the proxy capture the arguments, such an
                // override of the other overloads received the unmodifiable capture and failed to edit its input,
                // while the same call without caching succeeded. Built-in overloads can share the same snapshot.
                final String forwardedMethodName = forwardedMethodName(methodName);
                final boolean mutableArguments = effectiveDefaultHandle != null && (daoOperation || crudOperation || joinOperation)
                        && (nestedCallObserved.test(methodName) || forwardedMethodName != null && nestedCallObserved.test(forwardedMethodName));
                final boolean builtInBatchWrite = methodName.startsWith("batch") && JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.contains(method);
                final boolean annotatedBatch = customQueryInfo != null && customQueryInfo.isBatch;
                final boolean mapUpdate = (daoOperation || crudOperation) && "update".equals(methodName) && paramLen == 2 && paramTypes[0] == Map.class;
                final boolean captureArguments = annotatedBatch || mapUpdate
                        || ((daoOperation || crudOperation || joinOperation) && N.contains(paramTypes, Collection.class));
                // Dialect discovery can call dataSource() while normalizing a projection or a
                // condition, before the method has copied its columns or typed its assignments.
                final boolean mayRouteForSyntax = captureArguments && dataSourceOverridden && limits.syntax() == null
                        && (mapUpdate || N.contains(paramTypes, Condition.class) || "getOrNull".equals(methodName));
                // The by-ID overload asks for the target class before delegating. An override can
                // replace a validated row even when neither a transaction nor a cache scope is active.
                final boolean captureBeforeBody = transactionalAnno != null || batchHasFragmentLists
                        || (targetEntityClassOverridden && batchUpsert && paramLen == 2 && paramTypes[1] == int.class);

                if (isAnnotatedCacheResult || isAnnotatedRefreshResult || isQueryMethod || isUpdateMethod) {
                    if (isAnnotatedCacheResult || isAnnotatedRefreshResult) {
                        JdbcUtil.logSafely(() -> daoLogger.debug("Configured cache for method {} (read={}, refresh={})", method, isAnnotatedCacheResult,
                                isAnnotatedRefreshResult));
                    }

                    if (isAnnotatedCacheResult && !cacheableReturnType) {
                        throw new UnsupportedOperationException("The return type of method: " + simpleClassMethodName + " is not cacheable: "
                                + resolveBoundTypeDeeply(method.getGenericReturnType(), daoTypeBindings));
                    }

                    final CacheSerialization serialization = cacheResultAnno == null
                            ? (ParserFactory.isKryoParserAvailable() ? CacheSerialization.KRYO : CacheSerialization.JSON)
                            : cacheResultAnno.serialization();

                    if (cacheResultAnno != null) {
                        if (cacheLiveTime < minCacheTime) {
                            throw new UnsupportedOperationException("Invalid 'maxLiveTimeMillis': " + cacheLiveTime + " (must be >= " + minCacheTime
                                    + ") in annotation 'CacheResult' on method: " + simpleClassMethodName);
                        }

                        if (cacheMaxIdleTime < minCacheTime) {
                            throw new UnsupportedOperationException("Invalid 'maxIdleTimeMillis': " + cacheMaxIdleTime + " (must be >= " + minCacheTime
                                    + ") in annotation 'CacheResult' on method: " + simpleClassMethodName);
                        }

                        if (cacheResultAnno.minSize() < 0 || cacheResultAnno.minSize() > cacheResultAnno.maxSize()) {
                            throw new UnsupportedOperationException(
                                    "Invalid ('minSize', 'maxSize'): (" + cacheResultAnno.minSize() + ", " + cacheResultAnno.maxSize()
                                            + ") (require 0 <= minSize <= maxSize) in annotation 'CacheResult' on method: " + simpleClassMethodName);
                        }
                    }

                    final boolean isCacheableReadMethod = isAnnotatedCacheResult || isLocalThreadCacheableQueryMethod;

                    // A JSON round trip through the runtime class alone erases generic type arguments (a cached
                    // List<User> came back as a List of Maps), so resolve the declared element/key/value types.
                    com.landawn.abacus.type.Type<?> tmpDeclaredReturnType = null;
                    JsonBoundTypes tmpBoundTypes = JsonBoundTypes.NONE;

                    if (isCacheableReadMethod && serialization == CacheSerialization.JSON) {
                        // WHY deeply: a List<T>/Map<String, T> declared on a generic intermediate interface stayed unresolved (only a
                        // top-level T was substituted). Type.of does not fail on a type variable: it reads one by its NAME, and a
                        // name it does not know as an Object-typed position (a type variable named like one of its type aliases,
                        // such as Date or JSON, is read as that type; unchanged from 4.10.0). So the elements were typed only
                        // from a uniform runtime class: mixed subclasses of the bound T came back as Maps, which a caller reading
                        // them as T could not use (ClassCastException).
                        final Type boundGenericReturnType = jsonCacheReturnType(method, daoTypeBindings, entityInfo, oneIdPropName);

                        if (boundGenericReturnType instanceof ParameterizedType) {
                            try {
                                // Collect both bound type-variable classes and bound container types in a single pass.
                                final Set<Class<?>> boundTypeClasses;
                                final List<ParameterizedType> containerBindings;

                                if (daoTypeBindings.isEmpty()) {
                                    boundTypeClasses = java.util.Collections.emptySet();
                                    containerBindings = java.util.Collections.emptyList();
                                } else {
                                    boundTypeClasses = new HashSet<>();
                                    containerBindings = new ArrayList<>();
                                    collectBoundTypeVariableClasses(method.getGenericReturnType(), daoTypeBindings, boundTypeClasses, containerBindings, 0,
                                            false);
                                }

                                // A bound abstract bean class cannot type a copy: left to the runtime result, as in 4.10.0 (which
                                // read elements of different subclasses back as Maps; each is now copied as its own class).
                                final Type erasedReturnType = eraseUninstantiableBoundBeanClasses(boundGenericReturnType, boundTypeClasses);
                                final com.landawn.abacus.type.Type<?> erasedDeclaredReturnType = com.landawn.abacus.type.Type.of(erasedReturnType);
                                final Map<com.landawn.abacus.type.Type<?>, ParameterizedType> boundContainerTypes = resolveBoundContainerTypes(
                                        containerBindings, daoTypeBindings, boundTypeClasses);

                                if (erasedReturnType != boundGenericReturnType) {
                                    // Object now stands for a bound class: a bean there is copied as its own class, also in a
                                    // nested position (see isRuntimeTypedJsonPosition).
                                    boundTypeClasses.add(Object.class);
                                }

                                tmpDeclaredReturnType = erasedDeclaredReturnType;
                                tmpBoundTypes = boundTypeClasses.isEmpty() && boundContainerTypes.isEmpty() ? JsonBoundTypes.NONE
                                        : new JsonBoundTypes(boundTypeClasses, boundContainerTypes);
                            } catch (final RuntimeException e) {
                                // A type the type factory rejects, such as a Map subclass declaring a single type parameter
                                // (an unresolved type variable is not rejected, see above): the copy is typed from the runtime
                                // result below.
                            }
                        }
                    }

                    final com.landawn.abacus.type.Type<?> declaredReturnType = tmpDeclaredReturnType;
                    final JsonBoundTypes boundTypes = tmpBoundTypes;
                    // The declared value type of a single-value holder return type (Optional<User> -> User), if any.
                    final com.landawn.abacus.type.Type<?> declaredHeldValueType = declaredReturnType != null && N.size(declaredReturnType.parameterTypes()) == 1
                            ? declaredReturnType.parameterTypes().get(0)
                            : null;

                    final Function<Object, Object> cloneFunc = !isCacheableReadMethod ? null : switch (serialization) {
                        case NONE -> Fn.identity();
                        case KRYO -> DaoImpl::copyForKryoCache;
                        case JSON -> r -> {
                            // An enum constant or deeply immutable scalar/empty holder needs no copy.
                            if (isImmutableCacheValue(r)) {
                                return r;
                            }

                            final Jdbc.OutParamResult outputs = procedureOutputs(r);
                            if (outputs != null) {
                                return copyJsonProcedureResult(r, outputs, declaredReturnType, boundTypes);
                            }

                            // Short-circuit value holders wrapping null or deeply immutable scalars/enums before
                            // allocating an IdentityHashMap for container-tree inspection.
                            if (isValueHolder(r)) {
                                final Object held = heldValue(r);
                                if (held == null || isImmutableCacheValue(held)) {
                                    return r;
                                }
                            }

                            // An EnumSet holds only constants, so its clone is a deep copy. Rebuilt through JSON, a declared
                            // EnumSet failed every call: no default container fits it, and its runtime class has no constructor.
                            if (r instanceof final java.util.EnumSet<?> enumSet) {
                                return enumSet.clone();
                            }

                            // WHY: EnumMap has no no-argument constructor, so naming it as the class of the copy failed every call of
                            // a method returning one (see copyJsonEnumMap).
                            if (r instanceof final java.util.EnumMap<?, ?> enumMap) {
                                return copyJsonEnumMap(enumMap, declaredReturnType, null, boundTypes);
                            }

                            // The runtime class, unless the parser cannot construct it (e.g. List.of(...)): see jsonRootCopyClass.
                            final Class<?> rootClass = jsonRootCopyClass(r, effectiveReturnType);

                            if (r instanceof Collection || r instanceof Map || r instanceof Object[] || isValueHolder(r)) {
                                // Entity rows and scalar leaves are never memoized. A flat query result needs
                                // just one entry, and nested results can grow this map as needed.
                                final Map<Object, Boolean> sortedContainers = new java.util.IdentityHashMap<>(2);
                                // WHY the second check: beans of different classes in an untyped element or map-value position,
                                // and beans in a nested position declared through a type variable bound to an abstract class,
                                // were read back as Maps, which is not what the method returned nor what its return type
                                // declares; the elements of a nested position declared through a type variable bound to a
                                // concrete class were cut down to that class (see holdsRuntimeTypedJsonBean).
                                if (requiresJsonContainerTreeCopy(r, sortedContainers) || holdsRuntimeTypedJsonBean(r, declaredReturnType, true, boundTypes)) {
                                    return copyJsonContainerTree(r, declaredReturnType, sortedContainers, rootClass, boundTypes);
                                }
                            }

                            // A value holder is copied by its value and re-wrapped. Built-in methods declare holders over type
                            // variables (Optional<T> get(ID), <V> Nullable<V> queryForSingleValue(...)), so a round trip of the
                            // whole holder read the value back untyped (a cached entity came back as its JSON String), and it
                            // also turned a Nullable holding a present null (a row with a SQL NULL) into an empty one (no row).
                            if (r instanceof final u.Optional<?> opt) {
                                return opt.isPresent() ? u.Optional.of(copyHeldValue(opt.get(), declaredHeldValueType, boundTypes)) : r;
                            } else if (r instanceof final u.Nullable<?> nullable) {
                                return nullable.isPresent() ? u.Nullable.of(copyHeldValue(nullable.get(), declaredHeldValueType, boundTypes)) : r;
                            } else if (r instanceof final java.util.Optional<?> jdkOpt) {
                                return jdkOpt.isPresent() ? java.util.Optional.of(copyHeldValue(jdkOpt.get(), declaredHeldValueType, boundTypes)) : r;
                            }

                            // A root java.util.Date is written in its whole-second string form: a JSON round trip dropped its
                            // milliseconds (see isSecondPrecisionJsonDate).
                            if (isSecondPrecisionJsonDate(r)) {
                                return ((java.util.Date) r).clone();
                            }

                            // A Timestamp lost its sub-millisecond nanos, and some java.time types can't be parsed at all.
                            if (isExactlyCopiedJsonDateTime(r)) {
                                return copyJsonDateTime(r);
                            }

                            // A Dataset is written with its column types: without them its values were read back untyped
                            // (e.g. a BIGINT id came back as an Integer).
                            final String json = r instanceof Dataset ? jsonParser.serialize(r, DATASET_JSON_SER_CONFIG) : jsonParser.serialize(r);

                            // The declared element (or key/value) type, with the DAO's type variables resolved (e.g. the T of
                            // a built-in CrudReadOps List<T>, see declaredReturnType), is used where it is resolved (yielding to
                            // a uniform runtime subclass of a bound T, see resolvedOrRuntimeType); a position it leaves open (a
                            // method-level type variable, or a type that cannot be resolved) is typed from the runtime result
                            // instead of collapsing the cached beans into Maps. (Beans such a position cannot type in one
                            // pass, being of different classes or nested deeper, were copied above, each as its own class.)
                            if (r instanceof final Collection<?> c) {
                                final com.landawn.abacus.type.Type<?> elementType = resolvedOrRuntimeType(
                                        declaredReturnType != null && declaredReturnType.isCollection() ? declaredReturnType.elementType() : null, c,
                                        boundTypes);

                                if (elementType != null) {
                                    return jsonParser.deserialize(json, com.landawn.abacus.parser.JsonDeserConfig.create().setElementType(elementType),
                                            rootClass);
                                }
                            } else if (r instanceof final Map<?, ?> m) {
                                final boolean isDeclaredMap = declaredReturnType != null && declaredReturnType.isMap()
                                        && N.size(declaredReturnType.parameterTypes()) == 2;
                                final com.landawn.abacus.type.Type<?> keyType = resolvedOrRuntimeType(
                                        isDeclaredMap ? declaredReturnType.parameterTypes().get(0) : null, m.keySet(), boundTypes);
                                final com.landawn.abacus.type.Type<?> valueType = resolvedOrRuntimeType(
                                        isDeclaredMap ? declaredReturnType.parameterTypes().get(1) : null, m.values(), boundTypes);

                                if (keyType != null || valueType != null) {
                                    final com.landawn.abacus.parser.JsonDeserConfig config = com.landawn.abacus.parser.JsonDeserConfig.create();

                                    if (keyType != null) {
                                        config.setMapKeyType(keyType);
                                    }

                                    if (valueType != null) {
                                        config.setMapValueType(valueType);
                                    }

                                    return jsonParser.deserialize(json, config, rootClass);
                                }
                            } else if (declaredReturnType != null && declaredReturnType.javaType().isAssignableFrom(r.getClass())) {
                                // WHY: 4.10.0 left a result declared as R, with R bound to a parameterized type (Box<String>,
                                // ABox<String>, Comparable<Long>), unresolved and read it as its runtime class. Read as the
                                // bound type, a cache hit cut a FancyBox down to a Box, and an abstract bean class or an
                                // interface the parser has no type for failed every call, the first one included. The bound
                                // type yields to the class of the result as an element's does (see boundRuntimeTypeOr); a type
                                // the parser cannot read a result as (also one declared directly) leaves it to that class.
                                final com.landawn.abacus.type.Type<?> rootType = boundRuntimeTypeOr(declaredReturnType, java.util.Collections.singletonList(r),
                                        boundTypes);

                                if (!rootType.isObject() && !(rootType.isBean()
                                        && (rootType.javaType().isInterface() || Modifier.isAbstract(rootType.javaType().getModifiers())))) {
                                    return jsonParser.deserialize(json, rootType);
                                }
                            }

                            return jsonParser.deserialize(json, rootClass);
                        };
                    };

                    final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> uncachedCall = call;
                    // Only an opted-in method pays for the suppression scope; every other method invokes its body directly.
                    final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> temp = isAnnotatedCacheResult && !cacheResultAnno.cacheNestedResults()
                            ? (proxy, args) -> {
                                if (Boolean.TRUE.equals(suppressInheritedResultCaching_TL.get())) {
                                    return uncachedCall.apply(proxy, args);
                                }

                                suppressInheritedResultCaching_TL.set(true);

                                try {
                                    return uncachedCall.apply(proxy, args);
                                } finally {
                                    suppressInheritedResultCaching_TL.remove();
                                }
                            }
                            : uncachedCall;

                    final String cacheMethodName = metadata.cacheName;

                    // Sequential helpers delegate to the single-property DELETE. Executor workers do not inherit
                    // the caller's cache scopes, so invalidate their selected tables on the calling thread too.
                    final boolean deletesJoinProperty = joinOperation && "deleteJoinEntities".equals(methodName) && paramLen == 2
                            && paramTypes[1] == String.class;
                    final boolean deletesOnExecutor = joinOperation && "deleteJoinEntities".equals(methodName) && paramLen == 3
                            && paramTypes[2] == Executor.class;

                    // Whether a write in a transaction on the DAO's data source joins it: an abstract method (a built-in one or a
                    // @Query) or a default method of this library's DAO interfaces (built-in overloads such as batchInsert(Collection),
                    // which delegate to abstract ones), whose own propagation keeps it in the transaction. In a JdbcUtil transaction of
                    // its own, its caches are then invalidated once the transaction has committed only (see invalidatesNow). WHY: until
                    // the commit, such a write changes nothing other threads can read, and reads in the transaction bypass the caches,
                    // so invalidating before the commit only scanned the cache once per write (a chunked import in one transaction:
                    // once per chunk) and kept concurrent reads of committed rows from storing them. A default method of the
                    // application's (which may commit on its own) and a write whose propagation leaves the transaction (REQUIRES_NEW,
                    // NOT_SUPPORTED, NEVER) invalidate right away as well.
                    final boolean writeJoinsTransaction = (Modifier.isAbstract(method.getModifiers()) || daoOperation || crudOperation || joinOperation)
                            && (transactionalAnno == null || transactionalAnno.propagation() == Propagation.REQUIRED
                                    || transactionalAnno.propagation() == Propagation.SUPPORTS || transactionalAnno.propagation() == Propagation.MANDATORY);
                    // Whether a write in a transaction certainly leaves it: its own propagation runs it in a transaction of its own,
                    // or in none. Any other write may write through the transaction, a default method of the application's included
                    // (e.g. through JdbcUtil.executeUpdate(dataSource(), ...)), so it keeps the caches out until it completes.
                    final boolean writeLeavesTransaction = transactionalAnno != null && (transactionalAnno.propagation() == Propagation.REQUIRES_NEW
                            || transactionalAnno.propagation() == Propagation.NOT_SUPPORTED || transactionalAnno.propagation() == Propagation.NEVER);

                    call = (proxy, methodArgs) -> {
                        // The shared result cache is kept out of transactions on the DAO's data source: a result read in one can hold
                        // uncommitted work, which other threads then read from the cache (also after a rollback discarded it), and a
                        // cached result misses the transaction's own writes. Results used to be stored and served there too, and a
                        // write in a transaction invalidated the cache only before the commit, so another thread could cache the old
                        // rows again, which then outlived the commit.
                        // So is the cache of an openDaoCacheScope: a result read in a transaction was served there after a rollback.
                        final Jdbc.DaoCache localThreadCache = JdbcUtil.localThreadCache_TL.get();
                        final boolean useCache = localThreadCache != null || isAnnotatedCacheResult || isAnnotatedRefreshResult;
                        // Capture before any routing callback. A pinned upsert already has its data source.
                        final boolean captureBeforeRouting = captureArguments && (captureBeforeBody || (mayRouteForSyntax && limits.known() == null)
                                || (useCache && dataSourceOverridden && (!batchUpsert || DaoUtil.pinnedDataSource(proxy) == null)));
                        final Object[] routedArgs = captureBeforeRouting ? snapshotRoutingArguments(methodArgs, paramTypes, annotatedBatch, mutableArguments)
                                : methodArgs;
                        if (!useCache) {
                            // Most invocations need no cache generation, transaction check or routing scope.
                            return temp.apply(proxy, routedArgs);
                        }
                        // Once per call: an overriding dataSource() is application code (see workDataSourceOf).
                        final javax.sql.DataSource workDataSource = workDataSourceOf.apply(proxy);
                        final boolean inTransaction = workDataSource != null && JdbcUtil.mayRunInTransaction(workDataSource);
                        // Taken before the read, so that a result it fetched before an invalidation of the table is not stored after it;
                        // and before the check of the pending commits below, so that one registered after that check is seen (a write
                        // registers it before it invalidates).
                        // A refresh must reach the body even if a broader read policy also matches its name.
                        final boolean mayReadCache = !inTransaction && !isAnnotatedRefreshResult
                                && (isAnnotatedCacheResult || isLocalThreadCacheableQueryMethod && localThreadCache != null);
                        final long generationBeforeRead = mayReadCache ? CacheGenerations.current(tableGeneration) : 0;
                        // Neither served nor stored while a Spring-managed transaction that wrote the table runs (see PendingCommits).
                        // Decided here, before the query runs, and not again before storing: a read that starts while such a
                        // transaction is pending (or unresolved) never stores its result, also when the block ends while it runs.
                        // WHY that is enough: ending a block (a clean report, or a confirmed settlement) then needs no invalidation
                        // of its own, as no read that may have fetched the rows of the unsettled work can store them.
                        final boolean readAllowed = mayReadCache && cacheBypassed_TL.get() == null
                                && (joinBeanInfo == null || !DaoUtil.isReadingJoinParent(proxy)) && !PendingCommits.isPending(tableGeneration);
                        // A write (an UPDATE/DELETE, or a custom @Query executed as one) must never be served from or stored in
                        // the result cache: the next identical call would skip the SQL. @RefreshCache is the write-side annotation.
                        final boolean cacheResultEnabled = readAllowed && isAnnotatedCacheResult && !isUpdateMethod
                                && (methodCacheResultAnno != null || !Boolean.TRUE.equals(suppressInheritedResultCaching_TL.get()));
                        // Read on use: a cache created by createDao is only set once the DAO has passed every validation.
                        final Jdbc.DaoCache daoCacheToUseInMethod = cacheResultEnabled || isAnnotatedRefreshResult ? daoCacheRef.get() : null;
                        final boolean isLocalThreadCacheEnabled = readAllowed && isLocalThreadCacheableQueryMethod && localThreadCache != null;
                        final List<Jdbc.DaoCache> refreshCaches = isUpdateMethod || isAnnotatedRefreshResult
                                ? JdbcUtil.daoCachesToRefresh(localThreadCache, isAnnotatedRefreshResult ? daoCacheToUseInMethod : null)
                                : List.of();

                        // One proxy may route successive calls to distinct databases with the same schema. Its fixed
                        // proxy ID alone would let both DAO and thread-local caches return another database's rows.
                        // Built-in invalidation uses only the encoded table. Serializing a whole insert batch
                        // (and assigning a route ID) is needed only when a custom cache receives the write.
                        final boolean cacheKeyRequired = cacheResultEnabled || isLocalThreadCacheEnabled || needsCustomCacheKey(refreshCaches);
                        // Serialization and cache.get can call application code. This includes a shared
                        // read cache and custom invalidators hidden beneath an inner built-in cache.
                        // A built-in cache skips empty batches even without a cache key. Decide that
                        // from the same snapshot as the write so a changing view cannot leave stale rows.
                        final Object[] args = !captureBeforeRouting && captureArguments && (cacheKeyRequired || builtInBatchWrite && !refreshCaches.isEmpty())
                                ? snapshotRoutingArguments(methodArgs, paramTypes, annotatedBatch, mutableArguments)
                                : routedArgs;
                        final String cacheDaoId = !cacheKeyRequired || routedCacheIds == null || workDataSource == null || workDataSource == primaryDataSource
                                ? daoId
                                : routedCacheIds.get(workDataSource);
                        final String cacheKey = cacheKeyRequired ? JdbcUtil.createCacheKey(tableName, cacheMethodName, cacheDaoId, args, daoLogger)
                                : cacheTableKey;

                        Object result = null;

                        // A custom cache may derive its own key from the arguments. Look up and store
                        // with the same selection the SQL will use, even if routing edited the caller's list.
                        final Jdbc.DaoCache readCache = isLocalThreadCacheEnabled ? localThreadCache : cacheResultEnabled ? daoCacheToUseInMethod : null;
                        if (readCache != null && Strings.isNotEmpty(cacheKey)) {
                            result = readCache.get(cacheKey, proxy, cacheArguments(readCache, args), methodSignature);
                        }

                        if (result != null) {
                            return cloneFunc.apply(result);
                        }

                        // WHY: when workDataSource was already resolved for cache/transaction checks above, pin it
                        // across the invocation so a dynamically routed dataSource() cannot resolve a second target
                        // (and escape the caller's transaction) inside join operations, @Transactional, or DAO bodies.
                        final javax.sql.DataSource pinnedWorkSource = dataSourceOverridden ? workDataSource : null;

                        if (!refreshCaches.isEmpty()) {
                            final BatchWrite batchWrite = !builtInBatchWrite ? BatchWrite.NOT_BATCHED
                                    : Jdbc.isBuiltInUpdateOfNoRow(null, args, methodSignature) ? BatchWrite.EMPTY : BatchWrite.NONEMPTY;
                            final Set<String> joinedTables = deletesJoinProperty || deletesOnExecutor ? new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER)
                                    : Set.of();
                            if (deletesJoinProperty) {
                                addJoinDeleteTables(joinedTables, joinBeanInfo, namingPolicy, java.util.Collections.singleton(args[1]));
                            }
                            Throwable invocationFailure = null;

                            try {
                                result = withPinnedDataSourceIfPresent(proxy, pinnedWorkSource,
                                        () -> deletesOnExecutor ? DaoUtil.withJoinDeleteObserver(proxy,
                                                (names, count, source) -> addJoinDeleteTables(joinedTables, joinBeanInfo, namingPolicy, names),
                                                () -> temp.apply(proxy, args)) : temp.apply(proxy, args));
                            } catch (final Throwable t) {
                                invocationFailure = t;
                                throw t;
                            } finally {
                                // Custom caches still receive the method, encoded table and DAO identity if serialization failed.
                                final String refreshCacheKey = Strings.isNotEmpty(cacheKey) ? cacheKey
                                        : Strings.concat(cacheMethodName, cacheTableKey, cacheDaoId, JdbcUtil.CACHE_KEY_SEPARATOR);

                                // Only once the transaction has committed, for a write that joins it (see writeJoinsTransaction) in a
                                // JdbcUtil transaction of its own, whose commit is observed exactly. WHY not in a Spring transaction:
                                // Spring reports the completion of the innermost transaction on the thread only, so a write joining an
                                // enclosing transaction from inside another transaction manager's transaction lost its invalidation
                                // when that inner one rolled back, while the enclosing one committed the write (a cache by map then
                                // served the old rows for good).
                                final boolean inTransactionOfItsOwn = inTransaction && JdbcUtil.isInTransactionOfItsOwn(workDataSource);
                                final boolean invalidatesNow = !(inTransactionOfItsOwn && writeJoinsTransaction);
                                // A write in a Spring-managed transaction, unless it certainly leaves it, keeps the results of the table
                                // out of the caches until the transaction has completed (see PendingCommits). WHY not only a write that
                                // joins it (see writeJoinsTransaction): a default method of the application's may write through it too,
                                // and a read in between stored the old rows. Registered before the invalidations below, so that a read
                                // the check of which overlooked it began before them.
                                final Object pendingCommit = inTransaction && !inTransactionOfItsOwn && !writeLeavesTransaction
                                        ? PendingCommits.pendingCommitOf(workDataSource)
                                        : null;

                                // WHY !writeLeavesTransaction: a write whose propagation leaves the caller's transaction
                                // (REQUIRES_NEW / NOT_SUPPORTED / NEVER) has already committed on its own and invalidated now;
                                // registering a second post-commit invalidation on the caller's outer transaction was spurious.
                                final CacheRefresh refresh = new CacheRefresh(proxy, methodArgs, methodSignature, tableName, refreshCacheKey, result,
                                        invocationFailure, invalidatesNow, inTransaction && !writeLeavesTransaction ? workDataSource : null, batchWrite);

                                Throwable refreshFailure = refresh.updateAll(refreshCaches, pendingCommit, null);
                                for (final String joinedTable : joinedTables) {
                                    if (tableName.equalsIgnoreCase(joinedTable)) {
                                        continue; // The source refresh above already covered this self-join.
                                    }
                                    // Keep the original method, route and serialized arguments for custom callbacks.
                                    // Only the encoded table segment changes, even when argument serialization failed.
                                    final String joinedKey = cacheKeyRequired ? Strings.concat(cacheMethodName, tableCacheKey(joinedTable),
                                            refreshCacheKey.substring(cacheMethodName.length() + cacheTableKey.length())) : tableCacheKey(joinedTable);
                                    refreshFailure = new CacheRefresh(proxy, methodArgs, methodSignature, joinedTable, joinedKey, result, invocationFailure,
                                            invalidatesNow, refresh.transactionSource(), batchWrite).updateAll(refreshCaches, pendingCommit, refreshFailure);
                                }

                                if (refreshFailure != null) {
                                    // WHY keepPrimaryFailure: a VirtualMachineError of a cache update (a custom Jdbc.DaoCache) was attached
                                    // as suppressed to the invocation's (or the other update's) ordinary failure, so a caller catching that
                                    // went on after a StackOverflowError, and a suppressed undeclared InterruptedException lost the
                                    // interrupt request.
                                    final Throwable propagating = keepPrimaryFailure(invocationFailure, refreshFailure);

                                    if (propagating != invocationFailure) {
                                        throw closeUndeliveredResult(result, args, resultKind, propagating);
                                    }
                                }
                            }
                        } else {
                            result = withPinnedDataSourceIfPresent(proxy, pinnedWorkSource, () -> temp.apply(proxy, args));
                        }

                        // WHY the generation: a read that fetched its rows before a write committed, and stored them after the write's
                        // invalidation, kept the old rows cached until they expired (as a write invalidating once after its commit
                        // left them, too). Stored only if no invalidation of the table ran since the read began; and undone if one
                        // ran between that check and the store (the invalidation bumps the generation before it removes entries).
                        // A broad declared type such as Object can hide an iterator or query. Neither cache can replay it.
                        if (readCache != null && Strings.isNotEmpty(cacheKey) && result != null
                                && CacheGenerations.current(tableGeneration) == generationBeforeRead) {
                            try {
                                if (!isCacheableResult(result, resultKind, isLocalThreadCacheEnabled ? null : cacheResultAnno)) {
                                    return result;
                                }
                            } catch (final Throwable failure) { // NOSONAR
                                // A custom row can throw during inspection, before the caller or any handler receives its handles.
                                throw closeUndeliveredResult(result, args, resultKind, failure);
                            }

                            final Object copy = cloneFunc.apply(result);
                            final Object[] cacheArgs = cacheArguments(readCache, args);
                            final boolean stored = isLocalThreadCacheEnabled ? readCache.put(cacheKey, copy, proxy, cacheArgs, methodSignature)
                                    : readCache.put(cacheKey, copy, cacheLiveTime, cacheMaxIdleTime, proxy, cacheArgs, methodSignature);
                            if (stored && CacheGenerations.current(tableGeneration) != generationBeforeRead) {
                                invalidateStoredResult(readCache, tableName, cacheKey, proxy, args, methodSignature);
                            }
                        }

                        return result;
                    };
                } else if (captureArguments && (captureBeforeBody || mayRouteForSyntax)) {
                    final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body = call;
                    // forEach and paginate can discover the dialect before building their projection
                    // even though they never enter the cache lookup path.
                    call = (proxy, args) -> body.apply(proxy,
                            captureBeforeBody || limits.known() == null ? snapshotRoutingArguments(args, paramTypes, annotatedBatch, mutableArguments) : args);
                }

                if (joinCacheOperation && isQueryMethod && cacheableReturnType) {
                    // A parent key cannot track changes made by a child DAO. The helper also fills associations
                    // in place, so its nested parent lookup must never hand it a shared, unjoined cache entry.
                    final int selector = switch (methodName) {
                        case "get", "getOrNull", "batchGet" -> paramLen == 2 ? 1 : 2;
                        case "findFirst", "findOnlyOne", "list" -> 1;
                        default -> -1;
                    };
                    if (selector >= 0) {
                        final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> body = call;
                        call = (proxy, args) -> {
                            final Object selected = args[selector];
                            if ((!cacheableDao && JdbcUtil.localThreadCache_TL.get() == null) || selected == null || Boolean.FALSE.equals(selected)) {
                                return body.apply(proxy, args);
                            }
                            if (selected instanceof final Collection<?> classes) {
                                // The cache guard and the helper must see the same association request.
                                // A forwarding default may edit its local list, unlike a built-in helper.
                                final List<?> captured = joinOperation ? DaoUtil.snapshotArguments(classes) : new ArrayList<>(classes);
                                final Object[] effective = args.clone();
                                effective[selector] = captured;
                                return captured.isEmpty() ? body.apply(proxy, effective) : withoutCachedReads(proxy, effective, body);
                            }
                            return withoutCachedReads(proxy, args, body);
                        };
                    }
                }

                if (!daoClassHandlerList.isEmpty() || method.isAnnotationPresent(Handler.class) || method.isAnnotationPresent(Handlers.class)) {
                    final List<MethodHandler> handlers = new ArrayList<>();

                    for (final Tuple2<Handler, Predicate<String>> entry : daoClassHandlerList) {
                        if (entry._2.test(methodName)) {
                            handlers.add(MethodHandler.resolve(entry._1, daoClassHandlerMap, daoInterface, fullClassMethodName));
                        }
                    }

                    for (final Handler annotation : method.getAnnotationsByType(Handler.class)) {
                        handlers.add(MethodHandler.resolve(annotation, daoClassHandlerMap, daoInterface, fullClassMethodName));
                    }

                    if (!handlers.isEmpty()) {
                        call = withHandlers(call, handlers, methodSignature, fullClassMethodName, daoLogger, resultKind);
                    }
                }

                // Even without a handler or a cache, a later row or OUT parameter can fail
                // after JDBC returned a handle that the caller supplied as an input.
                if (paramLen != 0 && resultKind != ResultShape.OTHER) {
                    call = withBoundInputs(call);
                }

                hasCacheResult |= isAnnotatedCacheResult;
                hasRefreshCache |= isAnnotatedRefreshResult;

                // Report the method that actually requested caching.
                if ((isAnnotatedRefreshResult || isAnnotatedCacheResult) && !cacheableDao) {
                    throw new UnsupportedOperationException(
                            "Cache is only supported for methods declared in Cacheable DAOs (NonUpdate/ReadOnly and their Unchecked variants), not supported for method: "
                                    + fullClassMethodName);
                }
            }

            methodInvokerMap.put(method, call);
            if (methodAliases != null) {
                for (final Method alias : methodAliases) {
                    methodInvokerMap.put(alias, call);
                    if (isNonDBOperation) {
                        nonDBOperationSet.add(alias);
                    }
                }
            }
        }

        if (hasRefreshCache && !hasCacheResult) {
            throw new UnsupportedOperationException("Class: " + daoInterface
                    + " or its super interfaces or methods are annotated by @RefreshCache, but none of them is annotated with @CacheResult. "
                    + "Please remove the unnecessary @RefreshCache annotations or Add @CacheResult annotation if it's really needed.");
        }

        final Throwables.TriFunction<DaoBase, Method, Object[], ?, Throwable> proxyInvoker = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                final String methodName = method.getName();

                if ("toString".equals(methodName)) {
                    return daoInterface.getSimpleName() + "Proxy@" + Integer.toHexString(System.identityHashCode(proxy));
                } else if ("hashCode".equals(methodName)) {
                    return System.identityHashCode(proxy);
                } else if ("equals".equals(methodName)) {
                    return proxy == (args == null || args.length == 0 ? null : args[0]);
                }
            }

            final Throwables.BiFunction<DaoBase, Object[], ?, Throwable> invoker = methodInvokerMap.get(method);

            if (invoker == null) {
                throw new UnsupportedOperationException(
                        "No method invoker found for Dao method: " + ClassUtil.getCanonicalClassName(method.getDeclaringClass()) + "." + method.getName());
            }

            return invoker.apply(proxy, args);
        };
        final Class<TD>[] interfaceClasses = N.asArray(daoInterface);

        final InvocationHandler h = (proxy, method, args) -> {
            if (dataSourceOverridden && method.getName().equals("dataSource") && method.getParameterCount() == 0) {
                final javax.sql.DataSource pinned = DaoUtil.pinnedDataSource((DaoBase<?, ?>) proxy);
                if (pinned != null) {
                    return pinned;
                }
            }
            boolean shouldLogInvocation = false;
            try {
                shouldLogInvocation = method.getDeclaringClass() != Object.class && daoLogger.isDebugEnabled() && !nonDBOperationSet.contains(method);
                if (shouldLogInvocation) {
                    daoLogger.debug("Invoking Dao method(method={}, argCount={})", method.getName(), args == null ? 0 : args.length);
                }
            } catch (final Exception | LinkageError diagnostic) {
                JdbcFailures.restoreInterruptIfInterrupted(diagnostic);
            }

            try {
                return proxyInvoker.apply((DaoBase) proxy, method, args);
            } catch (final Throwable t) {
                if (shouldLogInvocation) {
                    try {
                        daoLogger.debug(t, "Dao method invocation failed(method={})", method.getName());
                    } catch (final Throwable loggingFailure) {
                        throw keepPrimaryFailure(t, loggingFailure);
                    }
                }

                throw t;
            }
        };

        final TD daoInstance = N.newProxyInstance(interfaceClasses, h);

        if (joinBeanInfo != null) {
            // Join plans are built per dialect on first use. Build this DAO's dialect now, as the last check after every
            // validation above and before a cache is created, so a join whose generated SQL cannot be planned fails DAO
            // creation, as documented, instead of the first join operation.
            for (final JoinInfo joinInfo : joinBeanInfo.values()) {
                joinInfo.selectSqlPlan(parameterizedDsl);
            }
        }

        // A default cache owns a shutdown hook and eviction task. A type-level filter may match no methods, or
        // every matching method may have opted out. Use the effective annotations computed above.
        final boolean isDaoCacheCreatedHere = inputDaoCache == null && (daoClassCacheAnno != null || hasCacheResult);

        if (isDaoCacheCreatedHere) {
            daoCacheRef.set(daoClassCacheAnno == null ? Jdbc.DaoCache.create(capacity, evictDelay) // annotation members can't be null: impl() defaults to DefaultDaoCache
                    : ClassUtil.invokeConstructor(daoCacheConstructor, capacity, evictDelay));
        }

        final PooledDao pooledDao = new PooledDao(daoCacheKey, daoInstance, daoInterface, entityClass, isDaoCacheCreatedHere ? daoCacheRef.get() : null,
                daoLogger, dataSourceOverridden, targetEntityClassOverridden);
        final PooledDao existingPooledDao;
        final int capacityToReport;
        List<PooledDao> evictedDaos = null;

        synchronized (daoPoolQueue) {
            existingPooledDao = daoPool.putIfAbsent(daoCacheKey, pooledDao);

            if (existingPooledDao == null) {
                // Evict before queueing the new entry so the proxy this caller is about to return is not the one evicted.
                evictedDaos = evictDaoPoolOverCapacity();
                daoPoolQueue.addLast(pooledDao);
            }

            // Logging can throw or reenter createDao. Finish publishing and release the evicted registrations
            // before calling any appender, so a failure cannot strand a pool entry outside the eviction queue.
            if (evictedDaos != null && !daoPoolCapacityWarned) {
                daoPoolCapacityWarned = true;
                capacityToReport = daoPoolCapacity;
            } else {
                capacityToReport = -1;
            }
        }

        if (existingPooledDao != null) {
            if (isDaoCacheCreatedHere) {
                // This proxy is discarded, so nothing can use the cache just created for it.
                releaseDiscardedDaoCache(daoCacheRef.get(), daoLogger);
            }

            markRecentlyUsed(existingPooledDao);

            JdbcUtil.logSafely(() -> {
                if (daoLogger.isDebugEnabled()) {
                    daoLogger.debug("Discarding concurrently created Dao proxy(interface={}, targetTableName={}); using cached instance", daoClassName,
                            targetTableName);
                }
            });

            return daoInterface.cast(existingPooledDao.dao);
        }

        if (evictedDaos != null) {
            for (final PooledDao evictedDao : evictedDaos) {
                releaseEvictedDao(evictedDao);
            }
        }

        synchronized (joinEntityDaoMisses) {
            daoRegistrationVersion++;
            joinEntityDaoMisses.clear();
        }

        if (capacityToReport >= 0) {
            JdbcUtil.logSafely(() -> JdbcUtil.logger.warn("The DAO proxy pool reached its capacity of {} proxies and has started evicting older proxies. "
                    + "Reuse the same DAO, DataSource and configuration instances across requests", capacityToReport));
        }

        if (evictedDaos != null) {
            for (final PooledDao evicted : evictedDaos) {
                JdbcUtil.logSafely(() -> {
                    if (evicted.daoLogger.isDebugEnabled()) {
                        evicted.daoLogger.debug("Evicted Dao proxy from the DAO pool(interface={}, targetTableName={})",
                                ClassUtil.getCanonicalClassName(evicted.daoInterface), evicted.key.targetTableName);
                    }
                });
            }
        }

        JdbcUtil.logSafely(() -> daoLogger.info("Created Dao proxy(interface={}, targetTableName={}, methods={})", daoClassName, targetTableName,
                methodInvokerMap.size()));

        return daoInstance;
    }

    /**
     * Returns the element count that {@code @CacheResult(minSize, maxSize)} is compared against: the rows of a
     * {@code Dataset}, the elements of a {@code Collection} or an object array, or the entries of a {@code Map}.
     *
     * @param result the non-null method result
     * @return the element count, or {@code -1} for any other result (including a primitive array such as a
     *         {@code byte[]} column value), which the size bounds do not apply to
     */
    private static int cacheResultSize(final Object result) {
        if (result instanceof final Dataset dataset) {
            return dataset.size();
        } else if (result instanceof final Collection<?> c) {
            return c.size();
        } else if (result instanceof final Map<?, ?> m) {
            return m.size();
        } else if (result instanceof final Object[] array) {
            return array.length;
        }

        return -1;
    }

    /**
     * Releases a cache that {@code createDao} created for a proxy it then discarded because another thread published an
     * equivalent proxy first, or for a proxy evicted from {@link #daoPool} that has since become unreachable (see
     * {@link #releaseEvictedDao(PooledDao)}). A cache that implements {@link AutoCloseable} is closed: for a {@link Jdbc.DefaultDaoCache}
     * this closes its backing pool, which cancels the eviction task and removes the JVM shutdown hook. Any other cache is
     * left as it is. A release exception is logged and the proxy published by the other thread is still returned.
     * Both checked and unchecked interruptions restore the current thread's interrupt status.
     *
     * @param daoCache the cache created for the discarded proxy
     * @param daoLogger the logger of the DAO, used to report a release failure
     */
    private static void releaseDiscardedDaoCache(final Jdbc.DaoCache daoCache, final Logger daoLogger) {
        try {
            if (daoCache instanceof final AutoCloseable closeable) {
                closeable.close();
            }
        } catch (final Exception e) {
            JdbcFailures.restoreInterruptIfInterrupted(e);
            JdbcUtil.logSafely(() -> daoLogger.warn(e, "Failed to release the cache created for a discarded Dao proxy"));
        }
    }

    /**
     * Marks a {@link #daoPool} entry as used since the previous eviction scan, giving it a second chance.
     *
     * @param pooledDao the entry that was just looked up
     */
    private static void markRecentlyUsed(final PooledDao pooledDao) {
        // Read first so a hot entry's cache line is not rewritten by every hit.
        if (!pooledDao.recentlyUsed) {
            pooledDao.recentlyUsed = true;
        }
    }

    /**
     * Evicts queued entries until {@link #daoPool} is within its capacity. Must be called while holding the
     * {@link #daoPoolQueue} monitor. A recently used entry is requeued once instead of evicted; the number of second
     * chances is limited to one pass over the queue so that concurrent hits cannot prolong the scan.
     *
     * @return the evicted entries, to be released by {@link #releaseEvictedDao(PooledDao)} outside the monitor, or
     *         {@code null} if none was evicted
     */
    private static List<PooledDao> evictDaoPoolOverCapacity() {
        List<PooledDao> evicted = null;
        int secondChances = daoPoolQueue.size();

        while (daoPool.size() > daoPoolCapacity && !daoPoolQueue.isEmpty()) {
            final PooledDao eldest = daoPoolQueue.removeFirst();

            if (eldest.recentlyUsed && secondChances-- > 0) {
                eldest.recentlyUsed = false;
                daoPoolQueue.addLast(eldest);
            } else if (daoPool.remove(eldest.key, eldest)) {
                if (evicted == null) {
                    evicted = new ArrayList<>(1);
                }

                evicted.add(eldest);
            }
        }

        return evicted;
    }

    /**
     * Releases what {@code createDao} registered or allocated for a proxy evicted from {@link #daoPool}. The proxy may
     * still be in use by whoever obtained it, and keeps working: its join DAO lookups no longer return it, while the proxy
     * holds what it needs itself (join metadata is cached per entity class, see {@link JoinInfo#getEntityJoinInfo}). A cache that {@code createDao} created for it is closed
     * (see {@link #releaseDiscardedDaoCache(Jdbc.DaoCache, Logger)}) only once the proxy has become unreachable, because
     * a closed cache fails the proxy's cached methods.
     *
     * @param evicted the entry removed from {@link #daoPool}
     */
    private static void releaseEvictedDao(final PooledDao evicted) {
        // Matched by identity rather than by recomputed keys, so the proxy is not called (its targetEntityClass() may be a
        // DAO-defined default method). The map holds at most two entries per pooled proxy. A lookup that found the proxy
        // just before its eviction removes its entry again itself (see getApplicableDaoForJoinEntity).
        joinEntityDaoPool.values().removeIf(dao -> dao == evicted.dao);

        if (evicted.createdCache instanceof AutoCloseable) {
            // The cleaning action must not reference the proxy, or the proxy could never become unreachable.
            final Jdbc.DaoCache cache = evicted.createdCache;
            final Logger daoLogger = evicted.daoLogger;

            EvictedDaoCacheCleaner.CLEANER.register(evicted.dao, () -> releaseDiscardedDaoCache(cache, daoLogger));
        }
    }

    /**
     * Sets the maximum number of DAO proxies kept by the process-wide DAO pool. For tests only.
     *
     * @param capacity the new capacity, applied when the next proxy is registered
     * @return the previous capacity
     */
    static int setDaoPoolCapacity(final int capacity) {
        synchronized (daoPoolQueue) {
            final int previous = daoPoolCapacity;
            daoPoolCapacity = capacity;
            return previous;
        }
    }

    /**
     * Whether a class can be named as a JSON type of a cache copy ({@link #isUsableJsonElementType}), per class: consulted
     * for the runtime class of a non-public or JDK root container ({@link #jsonRootCopyClass}) and for the class shared by
     * the elements of a container ({@link #resolvedOrRuntimeType}), which may be any class (a scalar or enum is always
     * usable; a container class or a class the parser reads as a bean only if the parser can construct it, for a bean class
     * see {@link #runtimeTypedJsonBeanClasses}). WHY cached: for a container class the check
     * reflects on its constructors (copying each of them), and a result of such a class ({@code List.of(...)},
     * {@code Stream.toList()}, {@code Collections.unmodifiableMap(...)}) is copied on every cache read and write. A plain {@link ClassValue} is safe here, unlike for the container copy layouts: its {@code Boolean}
     * values reference no class of this library, so an entry on a JDK class keeps no class loader of this library reachable.
     */
    private static final ClassValue<Boolean> jsonConstructibleContainerClasses = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            final com.landawn.abacus.type.Type<?> jsonType = N.typeOf(type);

            // WHY the bean check: every bean class counted as usable, so a list (or the value of an Optional) whose elements
            // shared a bean class the parser cannot construct (no no-argument constructor, all-arguments constructor or
            // builder, or an anonymous class) was typed as that class, and every call of the method failed ("No all arguments
            // constructor found in class ..."). Not named, such beans are read as the declared type, or untyped (as Maps),
            // as the same bean among elements of other classes is. A class with a type of its own is not read as a bean.
            return isUsableJsonElementType(jsonType) && (!jsonType.isBean() || runtimeTypedJsonBeanClasses.get(type));
        }
    };

    /**
     * Returns the class that the JSON cache copy rebuilds a result as: its runtime class, unless that is a container
     * class the JSON parser cannot construct, such as the class of {@code List.of(...)},
     * {@code Stream.toList()}, {@code Arrays.asList(...)} or {@code Collections.unmodifiableMap(...)}, or a public JDK class
     * without a no-argument constructor, such as {@code ConcurrentHashMap.KeySetView} (a public application class is kept:
     * the parser may construct it through a registered factory; an {@code EnumSet} or
     * {@code EnumMap} is copied as one instead, before this is consulted). Such a result is rebuilt as the default container
     * of its kind, if the method's return type accepts it: an {@code ArrayList}, a {@code LinkedHashSet} or a
     * {@code LinkedHashMap} (iterating like the source), or a {@code TreeSet} or {@code TreeMap} for a sorted one
     * (keeping its comparator, see
     * {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)}); such an
     * {@code ImmutableCollection} that is not a {@code Set} (see {@link #isKnownJsonImmutableContainer}) is rebuilt as an
     * {@code ImmutableList}, if the return type accepts it. WHY: naming the runtime class
     * failed every call of the method ("No default constructor found"), after the method had returned its result.
     *
     * @param result the non-null result (or value held by an optional/nullable result) to copy
     * @param returnType the return type of the DAO method
     * @return the class to rebuild the copy as; the runtime class if no default container fits {@code returnType}
     */
    private static Class<?> jsonRootCopyClass(final Object result, final Class<?> returnType) {
        final Class<?> runtimeClass = result.getClass();

        // A public application class keeps its runtime class (the parser may construct it through a factory registered with
        // Suppliers/IntFunctions; otherwise the parser's diagnostic names it). WHY not a public JDK class: one can lack a
        // constructor the parser can call (ConcurrentHashMap.KeySetView, ArrayBlockingQueue), and naming it failed every call.
        // The constructor check is cached per class.
        if (!(result instanceof Collection || result instanceof Map) || (Modifier.isPublic(runtimeClass.getModifiers()) && !isJdkClass(runtimeClass))
                || jsonConstructibleContainerClasses.get(runtimeClass)) {
            return runtimeClass;
        }

        // WHY: such a subclass of the library's ImmutableCollection (the one N.slice(Collection, int, int) returns for a
        // collection that is not a List) failed every call, also of a method declaring ImmutableCollection, which the
        // default ArrayList does not fit. An ImmutableList stays immutable, iterates like the source and fits every return
        // type such a collection can be declared as.
        if (result instanceof com.landawn.abacus.util.ImmutableCollection && !(result instanceof Set) && returnType.isAssignableFrom(ImmutableList.class)) {
            return ImmutableList.class;
        }

        final Class<?> defaultClass = result instanceof java.util.SortedSet ? java.util.TreeSet.class
                : result instanceof Set ? java.util.LinkedHashSet.class
                        : result instanceof Collection ? ArrayList.class
                                : result instanceof java.util.SortedMap ? java.util.TreeMap.class : java.util.LinkedHashMap.class;

        return returnType.isAssignableFrom(defaultClass) ? defaultClass : runtimeClass;
    }

    /**
     * Returns whether {@code cls} belongs to the JDK: a module of the boot layer named {@code java.*} or {@code jdk.*}. No
     * factory can be registered for such a class with {@code Suppliers}/{@code IntFunctions}.
     *
     * @param cls the class to check
     * @return {@code true} if {@code cls} is a JDK class
     */
    private static boolean isJdkClass(final Class<?> cls) {
        final Module module = cls.getModule();

        return module.isNamed() && module.getLayer() == ModuleLayer.boot() && (module.getName().startsWith("java.") || module.getName().startsWith("jdk."));
    }

    /**
     * Classifies structural container paths requiring comparator-aware or order-preserving copying. Bean
     * properties remain governed by the JSON parser, including its annotation and property-format rules. Identity
     * memoization avoids rescanning shared/deep container trees; a null entry marks an active path, since JSON
     * cannot copy cycles.
     *
     * <p>Besides comparator-bearing sorted containers, plain {@code ImmutableSet}, {@code ImmutableMap} and
     * {@code ImmutableBiMap} instances are flagged: their own factories promise insertion order, which the JSON
     * parser's HashSet/HashMap/BiMap stand-ins for those target classes would replace with hash order. Maps holding a
     * {@code null} key are flagged too: JSON writes map keys as quoted strings, so the parser would read that key back
     * as the String {@code "null"}, or fail to parse it as a typed key. So are maps holding a {@code java.util.Date}
     * key, whose quoted form has whole seconds only, and containers directly holding a value for which
     * {@link #isExactlyCopiedJsonDateTime(Object)} holds or a {@code Dataset} (as an element, map key, map value or
     * held value; nested {@code Dataset} instances require {@code DATASET_JSON_SER_CONFIG} so their column types survive
     * round-tripping). An {@code EnumSet} or {@code EnumMap} is flagged as well: the parser cannot construct an
     * {@code EnumSet}, and reads an {@code EnumMap} in a declared {@code Map} or untyped position back as a
     * {@code HashMap}. Nested optionals and nullable wrappers need an explicit copy because JSON flattens them. For
     * example, a present value holding an empty optional, a present null and an empty outer optional all serialize as
     * null. Leaf values are not memoized. Each container's entries are inspected once per copy.</p>
     *
     * @param value the container or value to inspect
     * @param classified per-copy identity map of completed results and active paths
     * @return whether this container tree must be copied by {@code copyJsonContainerTree}: it contains a sorted
     *         map, set or priority queue with a comparator, a plain immutable set, map or bi-map wrapper, an {@code EnumSet} or
     *         {@code EnumMap}, a map with a {@code null} or {@code java.util.Date} key, a {@code Dataset} element,
     *         map key, map value or held value, a {@code Timestamp}, {@code Calendar} or {@code java.time} value, or
     *         a nested optional or nullable wrapper
     */
    private static boolean requiresJsonContainerTreeCopy(final Object value, final Map<Object, Boolean> classified) {
        if (!(value instanceof Collection || value instanceof Map || value instanceof Object[] || isValueHolder(value))) {
            return false;
        }
        if (classified.containsKey(value)) {
            final Boolean result = classified.get(value);
            if (result == null) {
                throw new ParsingException("Cyclic containers are not supported by JSON cache serialization");
            }
            return result;
        }
        final boolean nested = !classified.isEmpty();
        classified.put(value, null);
        // WHY EnumSet/EnumMap: the parser cannot construct an EnumSet (abstract), and reads an EnumMap in a declared Map or
        // untyped position back as a HashMap, so a nested one is copied by copyJsonContainerTree as a root one is.
        boolean requiresTreeCopy = value instanceof final java.util.SortedMap<?, ?> map && map.comparator() != null
                || value instanceof final java.util.SortedSet<?> set && set.comparator() != null
                || value instanceof final PriorityQueue<?> queue && queue.comparator() != null
                || value instanceof final PriorityBlockingQueue<?> blockingQueue && blockingQueue.comparator() != null || value.getClass() == ImmutableSet.class
                || value.getClass() == ImmutableMap.class || value.getClass() == com.landawn.abacus.util.ImmutableBiMap.class
                || value instanceof java.util.EnumSet || value instanceof java.util.EnumMap;
        if (value instanceof final Map<?, ?> map) {
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                // JSON writes every map key as a quoted string: a null key came back as the String "null", or failed to
                // parse as a typed key such as an Integer, and a java.util.Date key lost its milliseconds. The tree copy
                // puts such keys back as they are.
                requiresTreeCopy |= entry.getKey() == null || isSecondPrecisionJsonDate(entry.getKey());
                // A Timestamp, Calendar or java.time key or value is put back as it is (see isExactlyCopiedJsonDateTime),
                // and a nested Dataset requires DATASET_JSON_SER_CONFIG so its column types survive round-tripping.
                requiresTreeCopy |= isExactlyCopiedJsonDateTime(entry.getKey()) || isExactlyCopiedJsonDateTime(entry.getValue())
                        || entry.getValue() instanceof Dataset || entry.getKey() instanceof Dataset;
                requiresTreeCopy |= requiresJsonContainerTreeCopy(entry.getKey(), classified);
                requiresTreeCopy |= requiresJsonContainerTreeCopy(entry.getValue(), classified);
            }
        } else if (value instanceof final Collection<?> collection) {
            for (final Object element : collection) {
                requiresTreeCopy |= isExactlyCopiedJsonDateTime(element) || element instanceof Dataset;
                requiresTreeCopy |= requiresJsonContainerTreeCopy(element, classified);
            }
        } else if (value instanceof final Object[] array) {
            for (final Object element : array) {
                requiresTreeCopy |= isExactlyCopiedJsonDateTime(element) || element instanceof Dataset;
                requiresTreeCopy |= requiresJsonContainerTreeCopy(element, classified);
            }
        } else {
            final Object held = heldValue(value);
            // The root holder already has a dedicated copy path. Always inspect a nested holder's
            // contents before deciding to copy it, so cycles and special container types are detected.
            requiresTreeCopy = held == null || isExactlyCopiedJsonDateTime(held) || held instanceof Dataset || procedureOutputs(held) != null
                    || requiresJsonContainerTreeCopy(held, classified) || nested;
        }
        classified.put(value, requiresTreeCopy);
        return requiresTreeCopy;
    }

    /**
     * Whether an element of a class is copied as that class where the JSON cache copy has no type for its position (see
     * {@link #isRuntimeTypedJsonPosition}): a concrete bean class the JSON parser can construct. A bean class it cannot
     * construct (no no-argument constructor, all-arguments constructor or builder, or an anonymous class) is left to the
     * parser's untyped form (a {@code Map}), so that it does not fail the call; for the same reason such a class is not
     * named as the type of the elements that share it (see {@link #jsonConstructibleContainerClasses}). WHY cached: the
     * check constructs an instance (or a builder), and is made for every element of an untyped position on every cache
     * read and write. A plain {@link ClassValue} is safe, as for {@link #jsonConstructibleContainerClasses}.
     */
    private static final ClassValue<Boolean> runtimeTypedJsonBeanClasses = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            if (type.isInterface() || Modifier.isAbstract(type.getModifiers()) || type.isAnonymousClass() || Enum.class.isAssignableFrom(type)
                    || !Beans.isBeanClass(type)) {
                return false;
            }

            try {
                ParserUtil.getBeanInfo(type).createBeanResult();
                return true;
            } catch (final RuntimeException | LinkageError e) {
                return false;
            }
        }
    };

    /**
     * Returns whether a bean in a position of {@code type} is copied as its own runtime class by the JSON cache copy,
     * because the parser would read it there untyped (as a {@code Map}):
     * <ul>
     * <li>an element or map value of the root result ({@code rootLevel}) whose type is unknown or {@code Object}: the
     * position that is typed by the class the elements share, if they share one (see {@link #resolvedOrRuntimeType});</li>
     * <li>at any depth, a position declared through a type variable that the DAO binds to a class the parser has no type
     * for, also with type arguments: an abstract class or interface with bean properties, which the declared type holds
     * as {@code Object} (see {@link #eraseUninstantiableBoundBeanClasses}; the bound classes then contain
     * {@code Object}), or an interface without bean properties ({@code Comparable<Long>}); likewise a position declared
     * as a wildcard bounded by a type variable that the DAO binds to a bean class ({@code ? extends T}), which the
     * declared type holds as {@code Object} too.</li>
     * </ul>
     * Such a position may be that of the elements of a collection, the values of a map, or the value of an
     * {@code Optional}/{@code Nullable}; the elements of an array keep what the parser reads them as. Any other untyped
     * position below the root keeps the parser's defaults, as in 4.10.0. (A position declared through a type variable
     * bound to a class the parser has a type for is no such position: it is read as that class, or as the subclass its
     * elements share, see {@link #boundRuntimeTypeOr}.)
     *
     * @param type the resolved type of the position, or {@code null} if unknown
     * @param rootLevel whether the position is that of the elements or map values of the root result
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     */
    private static boolean isRuntimeTypedJsonPosition(final com.landawn.abacus.type.Type<?> type, final boolean rootLevel, final JsonBoundTypes boundTypes) {
        if (type == null) {
            return rootLevel;
        }

        return type.isObject() && ((rootLevel && Object.class.equals(type.javaType())) || boundTypes.classes().contains(type.javaType()));
    }

    /**
     * Returns the type to copy {@code value} as in a position of {@code type}: the type of its own class if it is a bean
     * the parser can construct (see {@link #runtimeTypedJsonBeanClasses}) and the position is one where beans are copied
     * as their own classes (see {@link #isRuntimeTypedJsonPosition}); otherwise {@code type}.
     */
    private static com.landawn.abacus.type.Type<?> runtimeBeanTypeOr(final com.landawn.abacus.type.Type<?> type, final Object value, final boolean rootLevel,
            final JsonBoundTypes boundTypes) {
        return value != null && isRuntimeTypedJsonPosition(type, rootLevel, boundTypes) && runtimeTypedJsonBeanClasses.get(value.getClass())
                ? N.typeOf(value.getClass())
                : type;
    }

    /**
     * Returns the type to read all {@code elements} as in one pass: the type of the bean class they share, if they share
     * one the parser can construct and their position is one where beans are copied as their own classes (see
     * {@link #isRuntimeTypedJsonPosition}); otherwise {@code type}.
     */
    private static com.landawn.abacus.type.Type<?> uniformRuntimeBeanTypeOr(final com.landawn.abacus.type.Type<?> type, final Iterable<?> elements,
            final boolean rootLevel, final JsonBoundTypes boundTypes) {
        if (isRuntimeTypedJsonPosition(type, rootLevel, boundTypes)) {
            final Class<?> elementClass = uniformElementClass(elements);

            if (elementClass != null && runtimeTypedJsonBeanClasses.get(elementClass)) {
                return N.typeOf(elementClass);
            }
        }

        return type;
    }

    /**
     * Returns whether the container {@code value} must be copied by {@code copyJsonContainerTree} because it holds, at
     * any depth, a bean that is copied as its own runtime class (see {@link #isRuntimeTypedJsonPosition}) and that a
     * single parsing pass would read back as a {@code Map}, or, below the root, elements that are read as the class they
     * share instead of the bound type declared for them (see {@link #boundRuntimeTypeOr}), which a single parsing pass
     * would read as that bound type.
     *
     * <p>The elements (map values) of the root result that share one class are not counted: the root is typed by that class
     * in a single pass (see {@link #resolvedOrRuntimeType}), as in 4.10.0. Nor is the value held by a root
     * {@code Optional}/{@code Nullable}, which is copied as its class (see {@link #copyHeldValue}).</p>
     *
     * <p>WHY: 4.10.0 read such beans back as Maps: the elements of different classes of a root collection or map (a
     * {@code List<T>} of a generic intermediate interface holding a circle and a square for {@code T} bound to an abstract
     * shape, or a raw or {@code List<Object>} result), and every element of a nested position declared through such a
     * {@code T} ({@code Map<String, List<T>>}). The cached result differed from the one the method had returned and broke
     * the declared element type (ClassCastException in the caller).</p>
     *
     * @param value the value to inspect; may be {@code null}
     * @param declaredType the resolved type at this position, or {@code null} if unknown
     * @param isRoot whether {@code value} is the root result
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     * @return {@code true} if {@code value} is a collection, map, array or optional/nullable holding such a bean or such
     *         elements
     */
    private static boolean holdsRuntimeTypedJsonBean(final Object value, final com.landawn.abacus.type.Type<?> declaredType, final boolean isRoot,
            final JsonBoundTypes boundTypes) {
        final boolean untyped = declaredType == null || declaredType.isObject();

        if (value instanceof final Collection<?> collection) {
            return (untyped || declaredType.isCollection())
                    && anyRequiresRuntimeBeanTyping(collection, untyped ? null : declaredType.elementType(), isRoot, boundTypes);
        } else if (value instanceof final Map<?, ?> map) {
            return (untyped || (declaredType.isMap() && N.size(declaredType.parameterTypes()) == 2))
                    && anyRequiresRuntimeBeanTyping(map.values(), untyped ? null : declaredType.parameterTypes().get(1), isRoot, boundTypes);
        } else if (value instanceof final Object[] array) {
            // The elements of an array keep what they are read as; only the containers among them are inspected, with the
            // element type copyJsonContainerTree gives them.
            final com.landawn.abacus.type.Type<?> elementType = untyped && !isRoot ? null
                    : !untyped && declaredType.isArray() ? declaredType.elementType() : N.typeOf(value.getClass().getComponentType());

            for (final Object element : array) {
                if (holdsRuntimeTypedJsonBean(element, elementType, false, boundTypes)) {
                    return true;
                }
            }

            return false;
        }

        final Object held = heldValue(value);

        if (held == null) {
            return false;
        }

        final com.landawn.abacus.type.Type<?> heldType = declaredType != null && N.size(declaredType.parameterTypes()) == 1
                ? declaredType.parameterTypes().get(0)
                : null;

        // A bean held by the root result is already copied as its class (see copyHeldValue). WHY not one held below the root:
        // only a container held by an Optional/Nullable was looked into, so a bean held by one that is itself an element or
        // map value (List<Optional<T>>, Map<String, Optional<T>>) came back as a Map for T bound to an abstract class
        // (ClassCastException in the caller).
        if (!isRoot && ((isRuntimeTypedJsonPosition(heldType, false, boundTypes) && runtimeTypedJsonBeanClasses.get(held.getClass()))
                || boundRuntimeTypeOr(heldType, java.util.Collections.singletonList(held), boundTypes) != heldType)) {
            return true;
        }

        return (held instanceof Collection || held instanceof Map || held instanceof Object[]) && holdsRuntimeTypedJsonBean(held, heldType, false, boundTypes);
    }

    /**
     * Returns whether any of {@code elements}, in a position of type {@code elementType}, is a bean copied as its own class
     * (see {@link #isRuntimeTypedJsonPosition}) or a container holding one (see {@link #holdsRuntimeTypedJsonBean}), or
     * whether, below the root, the elements are read as the class they share instead of {@code elementType} (see
     * {@link #boundRuntimeTypeOr}).
     *
     * @param elements the elements or map values to inspect
     * @param elementType the type of their position, or {@code null} if unknown
     * @param rootLevel whether they are the elements or map values of the root result, which are typed by the class they
     *        share, if any
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     */
    private static boolean anyRequiresRuntimeBeanTyping(final Iterable<?> elements, final com.landawn.abacus.type.Type<?> elementType, final boolean rootLevel,
            final JsonBoundTypes boundTypes) {
        final com.landawn.abacus.type.Type<?> type;

        if (rootLevel) {
            type = resolvedOrRuntimeType(elementType, elements, boundTypes);
        } else if (boundRuntimeTypeOr(elementType, elements, boundTypes) != elementType) {
            // WHY: the elements of a nested position declared through a type variable bound to a concrete class
            // (Map<String, List<T>>, Optional<List<T>>, List<List<T>>) were read in the single pass as that class, so a
            // cache hit returned the Dogs the uncached call had returned cut down to Animals; at the root they kept their
            // shared subclass. Each such container is typed on its own by copyJsonContainerTree.
            return true;
        } else {
            type = elementType;
        }

        final boolean runtimeTyped = isRuntimeTypedJsonPosition(type, rootLevel, boundTypes);

        // Neither such a position nor one of containers that may hold one: the parser reads the elements as it did.
        if (!runtimeTyped && (type == null || !(type.isCollection() || type.isMap() || type.isArray() || type.isOptionalOrNullable()))) {
            return false;
        }

        for (final Object element : elements) {
            if (element != null
                    && ((runtimeTyped && runtimeTypedJsonBeanClasses.get(element.getClass())) || holdsRuntimeTypedJsonBean(element, type, false, boundTypes))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Copies container paths with sorted nodes, immutable wrappers or nested optionals. Other values retain
     * the parser's declared-type and Object/default-number behavior. Standard/library containers receive the
     * source comparator before parsing: a natural-order intermediate can reject valid non-Comparable keys or
     * irreversibly merge comparator-distinct entries. Custom sorted classes retain their constructor-created
     * comparator and validate the copied contents. Plain {@code ImmutableSet}, {@code ImmutableMap} and
     * {@code ImmutableBiMap} copies are built on insertion-ordered backing containers so that they iterate like
     * their source. A map with a {@code null} key is copied entry by entry, keeping that key {@code null}; so is a
     * map with a {@code java.util.Date} key, keeping its milliseconds. A {@code Timestamp}, {@code Calendar} or
     * {@code java.time} value is copied exactly by {@link #copyJsonDateTime(Object)} in every position, and a
     * {@code Dataset} (as an element, map key, map value or held value) is copied with {@code DATASET_JSON_SER_CONFIG}
     * so its column types survive round-tripping, so a container holding one is copied element by element (entry by
     * entry). An {@code EnumSet} is cloned and an {@code EnumMap}
     * is copied by {@link #copyJsonEnumMap(java.util.EnumMap, com.landawn.abacus.type.Type, Map, JsonBoundTypes)} in every position.
     * A container holding a bean that is copied as its own class (see {@link #isRuntimeTypedJsonPosition}) is copied here
     * too: element by element (entry by entry) unless its beans share one class. So is a container holding, below the
     * root, elements read as the class they share instead of the bound type declared for them (see
     * {@link #boundRuntimeTypeOr}). A collection or map held by a root {@code Optional}/{@code Nullable} keeps its class
     * where a collection or map type is resolved for it, as one copied by {@link #copyHeldValue} does (see
     * {@link #jsonHeldContainerCopyClass}); a container below it (a map in a held {@code List<Map<K, V>>}, or one held by a
     * nested {@code Optional}) is rebuilt as the class the parser builds for its declared type.
     *
     * @param value the value to copy
     * @param declaredType the resolved type at this position, or null for the JSON default type
     * @param sortedContainers the classification for this source container tree by
     *        {@link #requiresJsonContainerTreeCopy(Object, Map)}: a container is flagged {@code true} if it is, or holds
     *        at any depth, a sorted node, a priority queue with a comparator, a plain immutable set/map wrapper, an {@code EnumSet} or {@code EnumMap}, a map
     *        with a {@code null} or {@code java.util.Date} key, a {@code Dataset}, a {@code Timestamp}, {@code Calendar}
     *        or {@code java.time} value, or an optional or nullable wrapper
     * @param rootClass for the root result, the class it is rebuilt as (see {@link #jsonRootCopyClass(Object, Class)}),
     *        which also enables the common-runtime-type fallback; {@code null} for a value inside it
     * @param boundTypes what the DAO binds the type variables of the method's return type to (see
     *        {@link #boundRuntimeTypeOr})
     * @return the JSON copy, retaining source comparators for supported standard/library containers and
     *         constructor-created comparators for custom sorted classes
     */
    private static Object copyJsonContainerTree(final Object value, final com.landawn.abacus.type.Type<?> declaredType,
            final Map<Object, Boolean> sortedContainers, final Class<?> rootClass, final JsonBoundTypes boundTypes) {
        return copyJsonContainerTree(value, declaredType, sortedContainers, rootClass, null, boundTypes);
    }

    /**
     * Copies {@code value} as {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)}
     * does.
     *
     * @param value the value to copy
     * @param declaredType the resolved type at this position, or null for the JSON default type
     * @param sortedContainers the classification of the source container tree
     * @param rootClass for the root result, the class it is rebuilt as; {@code null} for a value inside it
     * @param heldClass for the collection or map held by a root {@code Optional}/{@code Nullable}, the class it is rebuilt
     *        as instead of the class the parser builds for {@code declaredType} (see {@link #jsonHeldContainerCopyClass});
     *        otherwise {@code null}
     * @param boundTypes what the DAO binds the type variables of the method's return type to
     * @return the JSON copy
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static Object copyJsonContainerTree(final Object value, final com.landawn.abacus.type.Type<?> declaredType,
            final Map<Object, Boolean> sortedContainers, final Class<?> rootClass, final Class<?> heldClass, final JsonBoundTypes boundTypes) {
        final boolean inferTypes = rootClass != null;

        if (isValueHolder(value)) {
            final Object held = heldValue(value);
            // Empty and present-null wrappers need no copy. Preserve enum identity even when a
            // constant-specific class is only visible to the application's class loader.
            if (held == null || held instanceof Enum<?>) {
                return value;
            }
            final com.landawn.abacus.type.Type<?> heldType = declaredType != null && N.size(declaredType.parameterTypes()) == 1
                    ? declaredType.parameterTypes().get(0)
                    : null;
            // Serializing an OUT result as an ordinary held value would return its string representation.
            final Jdbc.OutParamResult outputs = procedureOutputs(held);
            final Object copy;
            if (outputs != null) {
                copy = copyJsonProcedureResult(held, outputs, heldType, boundTypes);
            } else {
                final com.landawn.abacus.type.Type<?> resolvedHeldType = jsonHeldValueType(held, heldType, boundTypes);
                // WHY: a container held by a root holder kept its class only when copied by copyHeldValue; one copied here
                // (a LinkedHashMap with a null key held by an Optional<Map<K, V>>) came back as the parser's class for
                // its declared type (a HashMap, in another order). Below the root (inferTypes false) the parser's class
                // is kept, as for every nested container.
                copy = copyJsonContainerTree(held, resolvedHeldType, sortedContainers, null,
                        inferTypes ? jsonHeldContainerCopyClass(held, resolvedHeldType) : null, boundTypes);
            }
            return value instanceof u.Optional<?> ? u.Optional.of(copy) : value instanceof u.Nullable<?> ? u.Nullable.of(copy) : java.util.Optional.of(copy);
        }

        if (isExactlyCopiedJsonDateTime(value)) {
            return copyJsonDateTime(value);
        }

        // An EnumSet or EnumMap anywhere in the tree is copied as a root one is (see requiresJsonContainerTreeCopy).
        if (value instanceof final java.util.EnumSet<?> enumSet) {
            return enumSet.clone();
        }

        if (value instanceof final java.util.EnumMap<?, ?> enumMap) {
            return copyJsonEnumMap(enumMap, declaredType, sortedContainers, boundTypes);
        }

        // Preserve Dataset column types anywhere in the container tree (e.g., List<Dataset>, Map<K, Dataset>,
        // Dataset[], Optional<Dataset>) just as for a root Dataset result.
        if (value instanceof Dataset) {
            return jsonParser.deserialize(jsonParser.serialize(value, DATASET_JSON_SER_CONFIG), value.getClass());
        }

        // WHY the second condition: a container not flagged by requiresJsonContainerTreeCopy is read back in one pass here,
        // which reads a bean that is to be copied as its own class (see holdsRuntimeTypedJsonBean) as a Map.
        if (value == null || !(Boolean.TRUE.equals(sortedContainers.get(value)) || holdsRuntimeTypedJsonBean(value, declaredType, inferTypes, boundTypes))) {
            if (heldClass != null) {
                return copyJsonHeldContainer(value, declaredType, heldClass);
            }

            // A String reads back as an equal String in a String or untyped position; skip the round trip, which a map
            // copied entry by entry (e.g. a row holding a Timestamp) would otherwise pay for each such value.
            if (value instanceof String && (declaredType == null || declaredType.isObject() || declaredType.javaType() == String.class)) {
                return value;
            }

            // Parse in element/value context. Root deserialization does not accept every scalar type, and
            // Object positions must keep JSON's normal number and bean-to-map conversions.
            final com.landawn.abacus.parser.JsonDeserConfig config = com.landawn.abacus.parser.JsonDeserConfig.create();
            if (declaredType != null) {
                config.setElementType(declaredType);
            }
            return jsonParser.deserialize(jsonParser.serialize(java.util.Collections.singletonList(value)), config, List.class).get(0);
        }

        if (value instanceof final Object[] array) {
            if (!inferTypes && (declaredType == null || declaredType.isObject())) {
                final List<Object> copy = new ArrayList<>(array.length);
                for (final Object element : array) {
                    copy.add(copyJsonContainerTree(element, null, sortedContainers, null, boundTypes));
                }
                return copy;
            }
            // Nested arrays are constructed from their declared component type. A Map[] slot can hold an
            // ImmutableSortedMap[] source, but comparator-aware children may be ordinary TreeMap copies.
            final Class<?> componentClass = !inferTypes && declaredType != null && declaredType.isArray() ? declaredType.javaType().getComponentType()
                    : value.getClass().getComponentType();
            final Object[] copy = (Object[]) java.lang.reflect.Array.newInstance(componentClass, array.length);
            com.landawn.abacus.type.Type<?> elementType = declaredType != null && declaredType.isArray() ? declaredType.elementType()
                    : N.typeOf(value.getClass().getComponentType());
            if (inferTypes && (elementType == null || elementType.isObject())) {
                // The root copy keeps its runtime component type, so unresolved elements must be parsed as
                // something storable in it: a declared Object[] holding a TreeMap[] would otherwise read a
                // natural-order member back as a Map and fail to store it.
                elementType = resolvedOrRuntimeType(elementType, java.util.Arrays.asList(array), boundTypes);
                if (elementType == null || elementType.isObject()) {
                    elementType = N.typeOf(componentClass);
                }
            }
            for (int i = 0; i < array.length; i++) {
                copy[i] = copyJsonContainerTree(array[i], elementType, sortedContainers, null, boundTypes);
            }
            return copy;
        }

        final Class<?> runtimeClass = inferTypes ? rootClass : value.getClass();
        // A nested declared List/Map can contain a private JDK view. The parser normally constructs the
        // declared interface's default implementation, rather than trying to instantiate that view class.
        final boolean declaredContainer = declaredType != null && (declaredType.isCollection() || declaredType.isMap());
        final boolean untypedChild = !inferTypes && (declaredType == null || declaredType.isObject());
        // Untyped non-sorted collections, including plain ImmutableSet values,
        // use the JSON parser's default List representation.
        // A container held by a root holder keeps its class (heldClass, see jsonHeldContainerCopyClass).
        final Class<?> declaredContainerClass = heldClass != null ? heldClass
                : !inferTypes && declaredContainer ? declaredType.javaType()
                        : untypedChild && !(value instanceof java.util.SortedSet || value instanceof java.util.SortedMap)
                                ? value instanceof Collection ? List.class : Map.class
                                : runtimeClass;
        // Immutable sorted wrappers are also valid values of their immutable base declarations. Keep that
        // compatible sorted family, since a plain ImmutableMap/Set has no place to retain a comparator. A plain
        // sorted runtime container (e.g. a TreeMap under a declared ImmutableMap) is not assignable to the base,
        // so it is rebuilt as the base's navigable member: an empty ImmutableMap/Set cannot be populated.
        final Class<?> containerClass;
        if (value instanceof java.util.SortedMap && declaredContainerClass == ImmutableMap.class) {
            containerClass = declaredContainerClass.isAssignableFrom(runtimeClass) ? runtimeClass : com.landawn.abacus.util.ImmutableNavigableMap.class;
        } else if (value instanceof java.util.SortedSet
                && (declaredContainerClass == ImmutableSet.class || declaredContainerClass == com.landawn.abacus.util.ImmutableCollection.class)) {
            containerClass = declaredContainerClass.isAssignableFrom(runtimeClass) ? runtimeClass : com.landawn.abacus.util.ImmutableNavigableSet.class;
        } else {
            containerClass = declaredContainerClass;
        }
        // A subclass's no-arg constructor can lose the supplied comparator. Use a standard implementation
        // with the source comparator when the declared collection or map type permits it.
        final Class<?> permittedClass = declaredContainer ? declaredType.javaType() : containerClass;
        if (value instanceof final Collection<?> source) {
            com.landawn.abacus.type.Type<?> elementType = declaredType != null && declaredType.isCollection() ? declaredType.elementType() : null;
            if (inferTypes || source instanceof java.util.SortedSet || source instanceof PriorityQueue || source instanceof PriorityBlockingQueue) {
                elementType = resolvedOrRuntimeType(elementType, source, boundTypes);
            } else {
                // Below the root only a position declared through a bound type variable yields to the class its elements
                // share (see anyRequiresRuntimeBeanTyping); an untyped one keeps the parser's defaults.
                elementType = boundRuntimeTypeOr(elementType, source, boundTypes);
            }
            // WHY: beans in a position copied by runtime class (see isRuntimeTypedJsonPosition) were read back as Maps. Those
            // of one class are read in one pass as that class; those of different classes (or held by nested containers) are
            // copied element by element, each as its own class.
            elementType = uniformRuntimeBeanTypeOr(elementType, source, inferTypes, boundTypes);
            final boolean typedByElement = anyRequiresRuntimeBeanTyping(source, elementType, inferTypes, boundTypes);
            final com.landawn.abacus.parser.JsonDeserConfig config = com.landawn.abacus.parser.JsonDeserConfig.create();
            if (elementType != null) {
                config.setElementType(elementType);
            }
            final Collection copy;
            boolean verifySortedCopy = false;
            if (source instanceof final java.util.SortedSet<?> sorted) {
                final java.util.Comparator comparator = sorted.comparator();
                if (containerClass == com.landawn.abacus.util.ImmutableNavigableSet.class || containerClass == com.landawn.abacus.util.ImmutableSortedSet.class
                        || containerClass.isAssignableFrom(java.util.TreeSet.class) || untypedChild) {
                    copy = new java.util.TreeSet(comparator);
                } else if (containerClass == java.util.concurrent.ConcurrentSkipListSet.class) {
                    copy = new java.util.concurrent.ConcurrentSkipListSet(comparator);
                } else if (comparator != null && permittedClass.isAssignableFrom(java.util.TreeSet.class)) {
                    copy = new java.util.TreeSet(comparator);
                } else {
                    copy = (Collection) jsonParser.deserialize("[]", config, containerClass);
                    verifySortedCopy = true;
                }
            } else if (source instanceof final PriorityQueue<?> queue && (untypedChild || containerClass.isAssignableFrom(PriorityQueue.class)
                    || queue.comparator() != null && permittedClass.isAssignableFrom(PriorityQueue.class))) {
                // Heap iteration order does not encode priority. Populate an empty heap with the original comparator.
                copy = new PriorityQueue(Math.max(1, source.size()), queue.comparator());
            } else if (source instanceof final PriorityBlockingQueue<?> queue && (untypedChild || containerClass.isAssignableFrom(PriorityBlockingQueue.class)
                    || queue.comparator() != null && permittedClass.isAssignableFrom(PriorityBlockingQueue.class))) {
                copy = new PriorityBlockingQueue(Math.max(1, source.size()), queue.comparator());
            } else if (ImmutableList.class.isAssignableFrom(containerClass) || containerClass == com.landawn.abacus.util.ImmutableCollection.class) {
                copy = new ArrayList<>(source.size());
            } else if (containerClass == ImmutableSet.class) {
                // ImmutableSet's own factories back onto a LinkedHashSet and promise insertion order, so the copy
                // keeps the source's current iteration order instead of reordering it by hash code.
                copy = N.newLinkedHashSet(source.size());
            } else {
                copy = (Collection) jsonParser.deserialize("[]", config, containerClass);
            }

            if (!typedByElement && source.stream()
                    .noneMatch(element -> Boolean.TRUE.equals(sortedContainers.get(element)) || isExactlyCopiedJsonDateTime(element)
                            || element instanceof Dataset)) {
                jsonParser.parseInto(jsonParser.serialize(source), config, copy);
            } else {
                for (final Object element : source) {
                    copy.add(copyJsonContainerTree(element, runtimeBeanTypeOr(elementType, element, inferTypes, boundTypes), sortedContainers, null,
                            boundTypes));
                }
            }
            if (verifySortedCopy) {
                verifyJsonSortedCopy(source, copy, ((java.util.SortedSet<?>) source).comparator(), containerClass);
            }
            if (containerClass == com.landawn.abacus.util.ImmutableNavigableSet.class) {
                return com.landawn.abacus.util.ImmutableNavigableSet.wrap((java.util.NavigableSet) copy);
            } else if (containerClass == com.landawn.abacus.util.ImmutableSortedSet.class) {
                return com.landawn.abacus.util.ImmutableSortedSet.wrap((java.util.SortedSet) copy);
            } else if (ImmutableList.class.isAssignableFrom(containerClass)) {
                return ImmutableList.wrap((List) copy);
            } else if (containerClass == ImmutableSet.class) {
                return ImmutableSet.wrap((Set) copy);
            } else if (containerClass == com.landawn.abacus.util.ImmutableCollection.class) {
                return com.landawn.abacus.util.ImmutableCollection.wrap(copy);
            }
            return copy;
        }

        final Map<?, ?> source = (Map<?, ?>) value;
        final boolean declaredMap = declaredType != null && declaredType.isMap() && N.size(declaredType.parameterTypes()) == 2;
        com.landawn.abacus.type.Type<?> keyType = declaredMap ? declaredType.parameterTypes().get(0) : null;
        com.landawn.abacus.type.Type<?> valueType = declaredMap ? declaredType.parameterTypes().get(1) : null;
        if (inferTypes || source instanceof java.util.SortedMap) {
            keyType = resolvedOrRuntimeType(keyType, source.keySet(), boundTypes);
        }
        if (inferTypes) {
            valueType = resolvedOrRuntimeType(valueType, source.values(), boundTypes);
        } else {
            // As for the elements of a nested collection.
            valueType = boundRuntimeTypeOr(valueType, source.values(), boundTypes);
        }
        // As for the elements of a collection: bean values are copied as their own classes where their position has no type.
        valueType = uniformRuntimeBeanTypeOr(valueType, source.values(), inferTypes, boundTypes);
        final boolean typedByEntry = anyRequiresRuntimeBeanTyping(source.values(), valueType, inferTypes, boundTypes);
        final com.landawn.abacus.parser.JsonDeserConfig config = com.landawn.abacus.parser.JsonDeserConfig.create();
        if (keyType != null) {
            config.setMapKeyType(keyType);
        }
        if (valueType != null) {
            config.setMapValueType(valueType);
        }
        final Map copy;
        boolean verifySortedCopy = false;
        if (source instanceof final java.util.SortedMap<?, ?> sorted) {
            final java.util.Comparator comparator = sorted.comparator();
            if (containerClass == com.landawn.abacus.util.ImmutableNavigableMap.class || containerClass == com.landawn.abacus.util.ImmutableSortedMap.class
                    || containerClass.isAssignableFrom(java.util.TreeMap.class) || untypedChild) {
                copy = new java.util.TreeMap(comparator);
            } else if (containerClass.isAssignableFrom(java.util.concurrent.ConcurrentSkipListMap.class)) {
                copy = new java.util.concurrent.ConcurrentSkipListMap(comparator);
            } else if (comparator != null && permittedClass.isAssignableFrom(java.util.TreeMap.class)) {
                copy = new java.util.TreeMap(comparator);
            } else {
                copy = (Map) jsonParser.deserialize("{}", config, containerClass);
                verifySortedCopy = true;
            }
        } else if (containerClass == ImmutableMap.class) {
            // ImmutableMap's and ImmutableBiMap's own factories back onto LinkedHashMaps and promise insertion
            // order, so the copies keep the source's current entry order instead of reordering it by hash code.
            copy = N.newLinkedHashMap(source.size());
        } else if (containerClass == com.landawn.abacus.util.ImmutableBiMap.class) {
            copy = new com.landawn.abacus.util.BiMap(Suppliers.ofLinkedHashMap(), Suppliers.ofLinkedHashMap());
        } else {
            copy = (Map) jsonParser.deserialize("{}", config, containerClass);
        }

        // A HashMap-like map, or a sorted map with a null-friendly comparator, can hold a real null key, which JSON's
        // quoted map-key syntax would change to the String "null" (or fail to parse as a typed key), so such a map is
        // copied entry by entry, in iteration order, with the null key put back as is. A java.util.Date key, whose
        // quoted form has whole seconds only, is copied the same way (see copyJsonMapKey), and so is a map with a
        // Timestamp, Calendar or java.time key or value (see isExactlyCopiedJsonDateTime) or a Dataset key or value
        // (serialized with DATASET_JSON_SER_CONFIG to preserve column types).
        if (!typedByEntry && source.entrySet().stream().noneMatch(entry -> {
            final Object key = entry.getKey();
            final Object element = entry.getValue();
            return key == null || isSecondPrecisionJsonDate(key) || Boolean.TRUE.equals(sortedContainers.get(key))
                    || Boolean.TRUE.equals(sortedContainers.get(element)) || isExactlyCopiedJsonDateTime(key) || isExactlyCopiedJsonDateTime(element)
                    || key instanceof Dataset || element instanceof Dataset;
        })) {
            jsonParser.parseInto(jsonParser.serialize(source), config, copy);
        } else {
            final com.landawn.abacus.parser.JsonDeserConfig keyConfig = com.landawn.abacus.parser.JsonDeserConfig.create();
            if (keyType != null) {
                keyConfig.setMapKeyType(keyType);
            }
            for (final Map.Entry<?, ?> entry : source.entrySet()) {
                final Object key = entry.getKey() == null ? null
                        : Boolean.TRUE.equals(sortedContainers.get(entry.getKey()))
                                ? copyJsonContainerTree(entry.getKey(), keyType, sortedContainers, null, boundTypes)
                                : copyJsonMapKey(entry.getKey(), keyConfig);
                copy.put(key, copyJsonContainerTree(entry.getValue(), runtimeBeanTypeOr(valueType, entry.getValue(), inferTypes, boundTypes), sortedContainers,
                        null, boundTypes));
            }
        }
        if (verifySortedCopy) {
            verifyJsonSortedCopy(source.keySet(), copy.keySet(), ((java.util.SortedMap<?, ?>) source).comparator(), containerClass);
        }
        if (containerClass == com.landawn.abacus.util.ImmutableNavigableMap.class) {
            return com.landawn.abacus.util.ImmutableNavigableMap.wrap((java.util.NavigableMap) copy);
        } else if (containerClass == com.landawn.abacus.util.ImmutableSortedMap.class) {
            return com.landawn.abacus.util.ImmutableSortedMap.wrap((java.util.SortedMap) copy);
        } else if (containerClass == ImmutableMap.class) {
            return ImmutableMap.wrap(copy);
        } else if (containerClass == com.landawn.abacus.util.ImmutableBiMap.class) {
            return com.landawn.abacus.util.ImmutableBiMap.wrap((com.landawn.abacus.util.BiMap) copy);
        }
        return copy;
    }

    /**
     * Verifies a custom sorted class's current JSON snapshot without assuming comparator identity or equality.
     * This does not establish comparator equivalence for values outside the snapshot.
     *
     * @param source the source keys or set elements in iteration order
     * @param copy the copied keys or set elements in iteration order
     * @param comparator the source comparator, or null for natural ordering
     * @param containerClass the reconstructed container class for diagnostics
     * @throws UnsupportedOperationException if copying changes the size, comparison keys or order, or the
     *         source comparator cannot compare a copied value
     */
    @SuppressWarnings("unchecked")
    private static void verifyJsonSortedCopy(final Collection<?> source, final Collection<?> copy, final java.util.Comparator<?> comparator,
            final Class<?> containerClass) {
        // A constructor can create an equivalent comparator with its own mutable owner state. Retain that state
        // instead of injecting the source comparator. Compare corresponding keys as well as size: a constructor's
        // prepopulated key could otherwise conceal an entry collapsed by a different comparison policy.
        if (source.size() != copy.size()) {
            throw new UnsupportedOperationException("JSON cache copying changed the size of sorted container class: " + containerClass.getName());
        }
        final Iterator<?> copiedElements = copy.iterator();
        for (final Object sourceElement : source) {
            final Object copiedElement = copiedElements.next();
            final int comparison;
            try {
                comparison = comparator == null ? ((Comparable<Object>) sourceElement).compareTo(copiedElement)
                        : ((java.util.Comparator<Object>) comparator).compare(sourceElement, copiedElement);
            } catch (final RuntimeException e) {
                throw new UnsupportedOperationException("JSON cache copying cannot verify the order of sorted container class: " + containerClass.getName(), e);
            }
            if (comparison != 0) {
                throw new UnsupportedOperationException(
                        "JSON cache copying changed the order or keys/elements of sorted container class: " + containerClass.getName());
            }
        }
    }

    /**
     * Copies a key in map context, where JSON quotes scalar keys by default. Reading the same scalar as a root
     * or collection element changes Object-typed numeric and boolean keys. A {@code null} key is never passed here:
     * map context would read it back as the String {@code "null"}, so the caller keeps it {@code null}.
     *
     * <p>A {@code java.util.Date} key read back as a date (its key type is a date type) is copied by
     * {@link java.util.Date#clone()} instead: its quoted form has whole seconds only.</p>
     *
     * <p>A {@code Timestamp}, {@code Calendar} or {@code java.time} key is copied by {@link #copyJsonDateTime(Object)},
     * whatever the key type. A {@code Dataset} key is serialized with {@code DATASET_JSON_SER_CONFIG} and deserialized
     * as its runtime class so its column types survive round-tripping.</p>
     *
     * @param key the non-null source key
     * @param config the declared key type, without a map-value type
     * @return the copied key: the clone of such a date key, the exact copy of such a date/time key, the column-typed
     *         copy of a {@code Dataset} key, otherwise the key produced by the JSON parser
     */
    private static Object copyJsonMapKey(final Object key, final com.landawn.abacus.parser.JsonDeserConfig config) {
        if (isExactlyCopiedJsonDateTime(key)) {
            return copyJsonDateTime(key);
        }

        // WHY: A Dataset map key must be serialized with DATASET_JSON_SER_CONFIG so its column types survive
        // round-tripping; serializing it via Collections.singletonMap(...) writes it as a quoted JSON key without
        // column-type metadata (or fails to parse back as a Dataset).
        if (key instanceof Dataset) {
            return jsonParser.deserialize(jsonParser.serialize(key, DATASET_JSON_SER_CONFIG), key.getClass());
        }

        final com.landawn.abacus.type.Type<?> keyType = config.getMapKeyType();

        // A String key reads back as an equal String in a String or untyped key position.
        if (key instanceof String && (keyType == null || keyType.isObject() || keyType.javaType() == String.class)) {
            return key;
        }

        // An untyped (Object) key position keeps the JSON parser's default String key.
        if (keyType != null && java.util.Date.class.isAssignableFrom(keyType.javaType()) && isSecondPrecisionJsonDate(key)) {
            return ((java.util.Date) key).clone();
        }

        return jsonParser.deserialize(jsonParser.serialize(java.util.Collections.singletonMap(key, Boolean.TRUE)), config, Map.class)
                .keySet()
                .iterator()
                .next();
    }

    /**
     * Returns whether a JSON round trip of {@code value} as the root value, a value held by an optional/nullable
     * wrapper or a map key drops its milliseconds: those positions write a date in its type's string form, which has
     * whole seconds for a {@code java.util.Date} (including subclasses other than {@code java.sql.Date},
     * {@code java.sql.Time} and {@code java.sql.Timestamp}), while collection elements, map values and bean properties
     * write it as epoch milliseconds. Such a value is copied by {@link java.util.Date#clone()}, which keeps its
     * milliseconds and runtime class.
     *
     * @param value the value to check
     * @return {@code true} if {@code value} is a {@code java.util.Date} whose JSON string form has whole seconds only
     */
    private static boolean isSecondPrecisionJsonDate(final Object value) {
        return value instanceof java.util.Date && !(value instanceof java.sql.Date || value instanceof java.sql.Time || value instanceof java.sql.Timestamp);
    }

    /**
     * Returns whether the JSON cache copy reproduces {@code value} itself, by {@link #copyJsonDateTime(Object)}, rather
     * than through the JSON parser, wherever it handles the value: as the root result, as the value held by an
     * optional/nullable wrapper, and as an element, map key or map value in the result's container tree. The parser
     * writes a {@code java.sql.Timestamp} with millisecond precision in every position (as an ISO-8601 string for the
     * root value or a map key, as epoch milliseconds for an element, map value or property), dropping its sub-millisecond nanos,
     * and a {@code Calendar}, {@code ZonedDateTime}, {@code OffsetDateTime} or {@code Instant} as epoch milliseconds
     * in a collection, array or map value, dropping any sub-millisecond part and reading a zone or offset back in the
     * JVM default time zone; it cannot write some {@code java.time} types at all (e.g. {@code OffsetTime},
     * {@code Period}, {@code YearMonth}). All {@code java.time} values are included, so that one is copied the same
     * way whatever else its container holds, and an untyped ({@code Object}) position keeps it rather than the
     * parser's number or string.
     *
     * @param value the value to check; may be {@code null}
     * @return {@code true} if {@code value} is a {@code java.sql.Timestamp}, a {@code Calendar} or a value of a
     *         {@code java.time} class
     */
    private static boolean isExactlyCopiedJsonDateTime(final Object value) {
        return value instanceof java.sql.Timestamp || value instanceof java.util.Calendar
                || ((value instanceof java.time.temporal.TemporalAccessor || value instanceof java.time.temporal.TemporalAmount
                        || value instanceof java.time.ZoneId) && value.getClass().getName().startsWith("java.time."));
    }

    /**
     * Copies a value for which {@link #isExactlyCopiedJsonDateTime(Object)} holds: a {@code Timestamp} or
     * {@code Calendar} is mutable and cloned, which keeps its nanos or time zone (and its runtime class); a
     * {@code java.time} value is immutable and returned as it is.
     *
     * @param value the date/time value
     * @return the exact copy
     */
    private static Object copyJsonDateTime(final Object value) {
        if (value instanceof final java.util.Date date) {
            return date.clone();
        } else if (value instanceof final java.util.Calendar calendar) {
            return calendar.clone();
        }

        return value;
    }

    /**
     * Resolves a held value the same way at the root and inside a container tree. JSON alone reads an untyped
     * {@code Set.of(...)} as a list and an unmodifiable map as a {@code HashMap}, losing its iteration order.
     * Where the declared type permits it, use the same constructible container as for a root result, retaining
     * the element or key/value types of any parameterized binding.
     *
     * @param value the non-null contents of the holder
     * @param declaredValueType the declared type of the contents, or {@code null} if unknown
     * @param boundTypes the DAO's bindings of the method's return type variables
     * @return the type of the copy, or the original unresolved type when no replacement fits
     */
    private static com.landawn.abacus.type.Type<?> jsonHeldValueType(final Object value, final com.landawn.abacus.type.Type<?> declaredValueType,
            final JsonBoundTypes boundTypes) {
        final com.landawn.abacus.type.Type<?> resolvedType = resolvedOrRuntimeType(declaredValueType, java.util.Collections.singletonList(value), boundTypes);

        if (value instanceof Collection || value instanceof Map) {
            final boolean untyped = resolvedType == null || resolvedType.isObject();
            final ParameterizedType boundContainerType = untyped ? null : boundTypes.containerTypes().get(resolvedType);

            if (untyped || boundContainerType != null) {
                final Class<?> copyClass = jsonRootCopyClass(value, untyped ? Object.class : resolvedType.javaType());
                if (copyClass != value.getClass()) {
                    return untyped ? N.typeOf(copyClass) : runtimeContainerTypeOr(resolvedType, copyClass, boundContainerType);
                }
            }
        }

        return resolvedType;
    }

    /**
     * Copies the non-null value held by an {@code Optional}/{@code Nullable} result for the JSON-serialized DAO cache,
     * through {@code declaredValueType} when it is resolved, otherwise through the value's runtime class. A collection or
     * map held where a collection or map type is resolved keeps its class, as a root result does (a class the parser cannot
     * construct is replaced by the default container of its kind, see {@link #jsonRootCopyClass(Object, Class)}), and is
     * read with the declared element (key/value) types. Callers
     * short-circuit {@code null} and allowlisted immutable values (including {@code Enum} constants, see
     * {@link #isImmutableCacheValue(Object)}) earlier, and route held {@code Dataset}, {@code EnumSet},
     * {@code EnumMap}, {@code Timestamp}, {@code Calendar}, {@code java.time}, nested holder, and other special
     * container values through {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)},
     * which keeps the class of such a held collection or map by the same rule (see {@link #jsonHeldContainerCopyClass}).
     * Either way only the held container itself keeps its class: a container inside it (a map in a held
     * {@code List<Map<K, V>>}) is rebuilt as the class the parser builds for its position.
     * A single held value has no untyped fallback: a raw holder declares nothing, and an {@code Object} type would read
     * the value back as its JSON String. So a runtime container class the parser cannot construct (such as that of
     * {@code List.of(...)}) is replaced, as for a root result, by the default container of its kind (see
     * {@link #jsonRootCopyClass(Object, Class)}), which an unresolved declared type accepts; so is one held where a type
     * variable bound to a parameterized collection or map type is declared (see {@link #boundRuntimeTypeOr}), if that type
     * accepts the default container. A held {@code java.util.Date} (with whole-second string form) is cloned via
     * {@link java.util.Date#clone()}. A bean whose class the parser cannot construct (see
     * {@link #runtimeTypedJsonBeanClasses}), held where no type is resolved, is read untyped (as a {@code Map}).
     *
     * @param value the non-null held value (neither an allowlisted immutable value nor a value routed to
     *        {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)})
     * @param declaredValueType the declared value type of the holder, or {@code null} if unknown
     * @param boundTypes what the DAO binds the type variables of the method's return type to (see
     *        {@link #boundRuntimeTypeOr})
     * @return a copy of {@code value}
     */
    @SuppressWarnings("unchecked")
    private static Object copyHeldValue(final Object value, final com.landawn.abacus.type.Type<?> declaredValueType, final JsonBoundTypes boundTypes) {
        // stringOf writes a java.util.Date with whole seconds only (see isSecondPrecisionJsonDate).
        if (isSecondPrecisionJsonDate(value)) {
            return ((java.util.Date) value).clone();
        }

        com.landawn.abacus.type.Type<?> resolvedType = jsonHeldValueType(value, declaredValueType, boundTypes);
        final Class<?> heldContainerClass = jsonHeldContainerCopyClass(value, resolvedType);

        if (heldContainerClass != null) {
            return copyJsonHeldContainer(value, resolvedType, heldContainerClass);
        }

        if (resolvedType == null || resolvedType.isObject()) {
            // WHY: a held bean of a class the parser cannot construct was copied as that class, so every call of the method
            // failed ("No all arguments constructor found in class ..."). It is read untyped (as a Map), as such a bean among
            // the elements of a collection is.
            if (!(value instanceof Collection || value instanceof Map) && !jsonConstructibleContainerClasses.get(value.getClass())) {
                return jsonParser
                        .deserialize(jsonParser.serialize(java.util.Collections.singletonList(value)), com.landawn.abacus.parser.JsonDeserConfig.create(),
                                List.class)
                        .get(0);
            }

            resolvedType = N.typeOf(value.getClass());
        }

        final com.landawn.abacus.type.Type<Object> valueType = (com.landawn.abacus.type.Type<Object>) resolvedType;
        // WHY the value's own type for a container rebuilt as another class (see jsonRootCopyClass): the type of an
        // ImmutableList writes only ImmutableLists (ClassCastException), and a held ImmutableCollection the parser cannot
        // construct is rebuilt as one. (Collection and map types write any instance of their interface alike.)
        final com.landawn.abacus.type.Type<Object> writeType = (value instanceof Collection || value instanceof Map) && !valueType.javaType().isInstance(value)
                ? (com.landawn.abacus.type.Type<Object>) N.typeOf(value.getClass())
                : valueType;

        return valueType.valueOf(writeType.stringOf(value));
    }

    /**
     * Returns the class that a collection or map held by a root {@code Optional}/{@code Nullable} result is rebuilt as,
     * where a collection or map type is resolved for it: its own class, or the default container of its kind replacing a
     * class the parser cannot construct (see {@link #jsonRootCopyClass(Object, Class)}), as for a root result. WHY: read as
     * its declared type, a held collection or map came back as the class the parser builds for that type (a
     * {@code LinkedHashMap} held by an {@code Optional<Map<K, V>>} as a {@code HashMap}, in another order; a {@code TreeSet}
     * held by a {@code Nullable<Set<E>>} as a {@code HashSet}; a {@code LinkedHashSet} held by an
     * {@code Optional<Collection<E>>} as an {@code ArrayList}), unlike the same root result. Shared by
     * {@link #copyHeldValue} and by the holder branch of
     * {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)}, so that a held
     * container keeps its class whichever of the two copies it.
     *
     * @param value the non-null held value
     * @param resolvedType its resolved type (see {@link #jsonHeldValueType}), or {@code null}
     * @return the class to rebuild {@code value} as, or {@code null} to leave it to {@code resolvedType}: {@code value} is
     *         not a collection or map, no collection or map type is resolved for it, its class is that type's own class, or
     *         the parser can construct its class only through a registered factory
     */
    private static Class<?> jsonHeldContainerCopyClass(final Object value, final com.landawn.abacus.type.Type<?> resolvedType) {
        if ((value instanceof Collection || value instanceof Map) && resolvedType != null && (resolvedType.isCollection() || resolvedType.isMap())) {
            final Class<?> copyClass = jsonRootCopyClass(value, resolvedType.javaType());

            if (copyClass != resolvedType.javaType() && jsonConstructibleContainerClasses.get(copyClass)) {
                return copyClass;
            }
        }

        return null;
    }

    /**
     * Copies a held collection or map in one parsing pass as {@code copyClass} (see {@link #jsonHeldContainerCopyClass}),
     * with the element (key/value) types of {@code resolvedType}.
     *
     * @param value the held collection or map
     * @param resolvedType its resolved collection or map type
     * @param copyClass the class to rebuild it as
     * @return the copy
     */
    private static Object copyJsonHeldContainer(final Object value, final com.landawn.abacus.type.Type<?> resolvedType, final Class<?> copyClass) {
        final List<com.landawn.abacus.type.Type<?>> parameterTypes = resolvedType.parameterTypes();
        final com.landawn.abacus.parser.JsonDeserConfig config = com.landawn.abacus.parser.JsonDeserConfig.create();

        if (value instanceof Collection && N.size(parameterTypes) == 1) {
            config.setElementType(parameterTypes.get(0));
        } else if (value instanceof Map && N.size(parameterTypes) == 2) {
            config.setMapKeyType(parameterTypes.get(0));
            config.setMapValueType(parameterTypes.get(1));
        }

        return jsonParser.deserialize(jsonParser.serialize(value), config, copyClass);
    }

    /**
     * Copies an {@code EnumMap} for the JSON-serialized DAO cache as an {@code EnumMap} of the same key type: its keys are
     * enum constants, kept as they are, and each value is copied through JSON (as a map value of a JSON-copied map, see
     * {@link #copyJsonContainerTree(Object, com.landawn.abacus.type.Type, Map, Class, JsonBoundTypes)}), typed by the declared value
     * type when it is resolved, otherwise by the values' common runtime class. The JSON parser cannot construct an
     * {@code EnumMap}, which has no no-argument constructor, and reads one in a declared {@code Map} or untyped
     * position back as a {@code HashMap}.
     *
     * @param source the map to copy
     * @param declaredMapType the declared type of the map, or {@code null} if unknown
     * @param sortedContainers the classification of the container tree holding {@code source} by
     *        {@link #requiresJsonContainerTreeCopy(Object, Map)}, or {@code null} to classify {@code source} here
     * @param boundTypes what the DAO binds the type variables of the method's return type to (see
     *        {@link #boundRuntimeTypeOr})
     * @return a deep copy of {@code source}
     * @throws ParsingException if a value holds a cyclic container structure
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static java.util.EnumMap<?, ?> copyJsonEnumMap(final java.util.EnumMap<?, ?> source, final com.landawn.abacus.type.Type<?> declaredMapType,
            final Map<Object, Boolean> sortedContainers, final JsonBoundTypes boundTypes) {
        // The clone keeps the key type, which an empty map has no other way to tell.
        final java.util.EnumMap copy = source.clone();

        if (!source.isEmpty()) {
            final Map<Object, Boolean> classified = sortedContainers != null ? sortedContainers : new java.util.IdentityHashMap<>(2);

            if (sortedContainers == null) {
                requiresJsonContainerTreeCopy(source, classified);
            }

            final com.landawn.abacus.type.Type<?> valueType = resolvedOrRuntimeType(
                    declaredMapType != null && declaredMapType.isMap() && N.size(declaredMapType.parameterTypes()) == 2
                            ? declaredMapType.parameterTypes().get(1)
                            : null,
                    source.values(), boundTypes);

            // The values are typed by the class they share, as those of a root map: beans of different classes likewise.
            copy.replaceAll((key, value) -> copyJsonContainerTree(value, runtimeBeanTypeOr(valueType, value, true, boundTypes), classified, null, boundTypes));
        }

        return copy;
    }

    /**
     * Kryo pools retain serializers for every class reached in a graph, even after a reset. Keep a warm
     * pool for scalar IDs and simple ID lists, but let pools that encounter application objects be collected
     * between calls. This also covers child-loaded objects nested in a parent-loaded bean or JDK container.
     * Key and copy pools must stay separate because the copy serializers do not support writes.
     */
    private static final class CacheParsers {
        static final CacheParsers KEYS = new CacheParsers();
        static final CacheParsers COPIES = new CacheParsers();

        private static final Class<?> smallList = List.of(1).getClass();
        private static final Class<?> immutableList = List.of().getClass();

        private final KryoParser scalars = ParserFactory.createKryoParser();
        private volatile java.lang.ref.WeakReference<KryoParser> graphs = new java.lang.ref.WeakReference<>(null);

        private enum Shape {
            SCALARS, WITH_TIMESTAMP, GRAPH
        }

        String serialize(final Object[] args) {
            if (args.getClass() != Object[].class) {
                return serializeCacheKey(graphParser(), args);
            }

            boolean hasTimestamp = false;
            for (final Object arg : args) {
                final Shape shape = shapeOf(arg);
                if (shape == Shape.GRAPH) {
                    return serializeCacheKey(graphParser(), args);
                }
                hasTimestamp |= shape == Shape.WITH_TIMESTAMP;
            }

            // Plain scalars and flat lists cannot recurse and need no serializer overrides.
            // Avoid constructing a KryoCacheKey for the most frequent lookups.
            return hasTimestamp ? serializeCacheKey(scalars, args) : scalars.serialize(args);
        }

        KryoParser forResult(final Object value) {
            return shapeOf(value) == Shape.GRAPH ? graphParser() : scalars;
        }

        private static Shape shapeOf(final Object value) {
            if (isScalar(value)) {
                return value instanceof java.sql.Timestamp ? Shape.WITH_TIMESTAMP : Shape.SCALARS;
            }

            // Exact classes only. Probing arbitrary lists can invoke application code or evaluate lazy data twice.
            final Class<?> type = value.getClass();
            if (type != ArrayList.class && type != smallList && type != immutableList) {
                return Shape.GRAPH;
            }

            final List<?> list = (List<?>) value;
            boolean hasTimestamp = false;
            for (int i = 0, size = list.size(); i < size; i++) {
                final Object item = list.get(i);
                if (!isScalar(item)) {
                    return Shape.GRAPH;
                }
                hasTimestamp |= item instanceof java.sql.Timestamp;
            }

            return hasTimestamp ? Shape.WITH_TIMESTAMP : Shape.SCALARS;
        }

        private static boolean isScalar(final Object value) {
            // Enums can be application classes, including constants with their own class bodies.
            return value == null || !(value instanceof Enum) && CacheKeyBindings.isSupportedValue(value);
        }

        private KryoParser graphParser() {
            final KryoParser current = graphs.get();
            return current == null ? acquire() : current;
        }

        private synchronized KryoParser acquire() {
            KryoParser current = graphs.get();
            if (current == null) {
                current = ParserFactory.createKryoParser();
                graphs = new java.lang.ref.WeakReference<>(current);
            }
            return current;
        }
    }

    private static Object copyJsonProcedureResult(final Object result, final Jdbc.OutParamResult outputs, final com.landawn.abacus.type.Type<?> declaredType,
            final JsonBoundTypes boundTypes) {
        final Jdbc.OutParamResult copy = copyProcedureOutputs(outputs, value -> copyJsonProcedureValue(value, null, boundTypes));
        if (result == outputs) {
            return copy;
        }

        // Resolve each component independently. Without the declared element type, even a
        // List<List<Long>> can come back with Integer values on a cache hit.
        final var types = declaredType == null ? null : declaredType.parameterTypes();
        final int count = N.size(types);
        final var first = count >= 2 ? types.get(0) : null;
        if (result instanceof final Tuple2<?, ?> pair) {
            return Tuple.of(copyJsonProcedureValue(pair._1, first, boundTypes), copy);
        }

        final var second = count >= 3 ? types.get(1) : null;
        if (result instanceof final Tuple3<?, ?, ?> triple) {
            return Tuple.of(copyJsonProcedureValue(triple._1, first, boundTypes), copyJsonProcedureValue(triple._2, second, boundTypes), copy);
        }

        final Tuple4<?, ?, ?, ?> quad = (Tuple4<?, ?, ?, ?>) result;
        return Tuple.of(copyJsonProcedureValue(quad._1, first, boundTypes), copyJsonProcedureValue(quad._2, second, boundTypes),
                copyJsonProcedureValue(quad._3, count >= 4 ? types.get(2) : null, boundTypes), copy);
    }

    private static Object copyJsonProcedureValue(final Object value, final com.landawn.abacus.type.Type<?> declaredType, final JsonBoundTypes boundTypes) {
        if (isImmutableCacheValue(value)) {
            return value;
        }
        if (value instanceof final byte[] bytes) {
            return bytes.clone();
        }
        if (value instanceof final java.util.Date date) {
            // JDBC DATE, TIME and TIMESTAMP all support an exact copy without a text round trip.
            return date.clone();
        }
        if (isExactlyCopiedJsonDateTime(value)) {
            return copyJsonDateTime(value);
        }
        if (value instanceof Dataset) {
            return jsonParser.deserialize(jsonParser.serialize(value, DATASET_JSON_SER_CONFIG), value.getClass());
        }
        if (value instanceof Collection || value instanceof Map || value instanceof Object[] || isValueHolder(value)) {
            final Map<Object, Boolean> containers = new java.util.IdentityHashMap<>(2);
            requiresJsonContainerTreeCopy(value, containers);
            containers.put(value, true); // Use the root copier's type inference even for a flat list of rows.
            final Class<?> rootClass = jsonRootCopyClass(value, declaredType == null ? Object.class : declaredType.javaType());
            return copyJsonContainerTree(value, declaredType, containers, rootClass, boundTypes);
        }
        return copyHeldValue(value, declaredType, boundTypes);
    }

    private static Object copyForKryoCache(final Object value) {
        if (isImmutableCacheValue(value)) {
            return value;
        }

        if (!ParserFactory.isKryoParserAvailable()) {
            throw new UnsupportedOperationException("Kryo is not available for cache serialization: " + KryoUnavailability.REASON
                    + " Use CacheSerialization.JSON when its copy semantics are suitable.");
        }

        // Enter the same Kryo graph at the original root. Copying a temporary mutable container
        // loses references back to the immutable root and cannot handle nested immutable containers.
        return CacheParsers.COPIES.forResult(value).deepCopy((Object) new KryoCacheCopy(value));
    }

    static String serializeCacheKey(final Object[] args) {
        return CacheParsers.KEYS.serialize(args);
    }

    /**
     * Serializes an argument array with the DAO key parser. Enter its current Kryo instance before the array,
     * so that timestamps nested inside IDs, parameters and containers retain their full precision as well.
     */
    static String serializeCacheKey(final KryoParser parser, final Object[] args) {
        return new KryoCacheKey(args).serialize(parser);
    }

    // Keep all Kryo implementation classes behind this optional path. The parser writes the root without a
    // class header, so the wrapper adds no bytes to ordinary keys and leaves the original argument array intact.
    private static final class KryoCacheKey implements com.esotericsoftware.kryo.KryoSerializable {
        // Kryo writes keys without reference tracking. Limit recursion so a cyclic collection fails
        // with a recoverable KryoException before the caller exhausts its Java stack.
        private static final int MAX_DEPTH = 64;

        private final Object[] args;

        KryoCacheKey(final Object[] args) {
            this.args = args;
        }

        // Declining a nested value is the same as declining a direct argument. Only unexpected
        // serialization failures should reach the caller's warning logger.
        String serialize(final KryoParser parser) {
            try {
                return parser.serialize(this);
            } catch (final UncacheableArgument e) {
                return null;
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output) {
            // Like the copy pool, retain defaults across graph resets, once per key parser instance.
            Boolean verified = (Boolean) kryo.getContext().get(KryoCacheKey.class);
            if (verified == null) {
                kryo.setMaxDepth(MAX_DEPTH);
                TimestampSerializer.install(kryo);
                BindingKeySerializer.install(kryo);
                verified = UncacheableKeySerializer.install(kryo);
                kryo.getContext().put(KryoCacheKey.class, verified);
            }
            if (!verified) {
                // The timestamp adapter is safe on its own, even when registered application types cannot be checked.
                for (final Object arg : args) {
                    if (CacheParsers.shapeOf(arg) == CacheParsers.Shape.GRAPH) {
                        throw new UncacheableArgument();
                    }
                }
            }
            kryo.writeObject(output, args);
        }

        @Override
        public void read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input) {
            throw new UnsupportedOperationException("DAO cache keys are write-only");
        }
    }

    /** Stops Kryo's graph traversal at the first value that cannot participate in a cache key. */
    private static final class UncacheableArgument extends com.esotericsoftware.kryo.KryoException {
        private static final long serialVersionUID = 1L;
    }

    // Nested inputs (e.g. in a parameter map) can have identical serialized fields but different
    // contents. Decline the key during the existing traversal, without probing arbitrary beans twice.
    private static final class UncacheableKeySerializer extends com.esotericsoftware.kryo.Serializer<Object> {
        private static final UncacheableKeySerializer INSTANCE = new UncacheableKeySerializer();
        private static final com.esotericsoftware.kryo.SerializerFactory.BaseSerializerFactory<com.esotericsoftware.kryo.Serializer<?>> DEFAULT_FACTORY = new com.esotericsoftware.kryo.SerializerFactory.BaseSerializerFactory<>() {
            @Override
            @SuppressWarnings("rawtypes")
            public com.esotericsoftware.kryo.Serializer<?> newSerializer(final com.esotericsoftware.kryo.Kryo owner, final Class type) {
                final var fields = new com.esotericsoftware.kryo.serializers.FieldSerializer<>(owner, type);
                return omitsBoundFields(fields) ? INSTANCE : fields;
            }
        };
        private static final List<Class<?>> RESOURCE_TYPES = List.of(java.io.InputStream.class, java.io.Reader.class, ResultSet.class, java.sql.Statement.class,
                Connection.class, java.sql.Blob.class, java.sql.Clob.class, java.sql.Array.class, java.sql.SQLXML.class, java.sql.Ref.class);

        static boolean install(final com.esotericsoftware.kryo.Kryo kryo) {
            final com.esotericsoftware.kryo.util.ObjectMap<?, ?> registrations = registrations(kryo);
            if (registrations == null) {
                return false;
            }

            for (final Class<?> type : RESOURCE_TYPES) {
                kryo.addDefaultSerializer(type, INSTANCE);
            }

            // Kryo's fallback field serializer copies transient fields but omits them on write.
            // A getter can bind such a field even inside a batch or a map. Preserve registered
            // serializers and the query library's own transient, derived condition caches.
            kryo.setDefaultSerializer(DEFAULT_FACTORY);

            // Class-only registrations, including sparse numeric IDs, already have serializers. Adapt only
            // the stock field serializer in this key parser, leaving explicit application serializers intact.
            for (final Object item : registrations.values()) {
                if (item instanceof final com.esotericsoftware.kryo.Registration registration
                        && registration.getSerializer().getClass() == com.esotericsoftware.kryo.serializers.FieldSerializer.class) {
                    final var fields = (com.esotericsoftware.kryo.serializers.FieldSerializer<?>) registration.getSerializer();
                    if (omitsBoundFields(fields) || N.anyMatch(RESOURCE_TYPES, type -> type.isAssignableFrom(registration.getType()))) {
                        registration.setSerializer(INSTANCE);
                    }
                }
            }
            return true;
        }

        private static boolean omitsBoundFields(final com.esotericsoftware.kryo.serializers.FieldSerializer<?> fields) {
            // These library types use transient fields only for derived views, modification counts and cached values.
            final Class<?> type = fields.getType();
            return fields.getCopyFields().length > fields.getFields().length && type.getPackage() != Condition.class.getPackage() && type != java.io.File.class
                    && type != com.landawn.abacus.util.Fraction.class && type != com.landawn.abacus.util.RowDataset.class
                    && !com.landawn.abacus.util.Multimap.class.isAssignableFrom(type);
        }

        private static com.esotericsoftware.kryo.util.ObjectMap<?, ?> registrations(final com.esotericsoftware.kryo.Kryo kryo) {
            // Kryo exposes individual registrations but no enumeration. Inspect the resolver's protected
            // index once per pooled instance, without walking application graphs or scanning gaps between IDs.
            final var resolver = kryo.getClassResolver();
            if (resolver instanceof com.esotericsoftware.kryo.util.DefaultClassResolver) {
                try {
                    final Field field = com.esotericsoftware.kryo.util.DefaultClassResolver.class.getDeclaredField("classToRegistration");
                    if (field.trySetAccessible() && field.get(resolver) instanceof final com.esotericsoftware.kryo.util.ObjectMap<?, ?> entries) {
                        return entries;
                    }
                } catch (final ReflectiveOperationException | SecurityException ignored) {
                    // An incompatible or inaccessible resolver must skip graph keys instead of conflating inputs.
                }
            }
            return null;
        }

        @Override
        public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final Object value) {
            throw new UncacheableArgument();
        }

        @Override
        public Object read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input, final Class<?> type) {
            throw new UnsupportedOperationException("DAO cache keys are write-only");
        }
    }

    // Kryo's field serializer ignores the transient JDBC type. Include it at the point of serialization
    // so a condition inside a collection or bean gets the same distinction without a second graph walk.
    private static final class BindingKeySerializer extends com.esotericsoftware.kryo.Serializer<DaoUtil.TypedParameter> {
        private static final BindingKeySerializer INSTANCE = new BindingKeySerializer();

        static void install(final com.esotericsoftware.kryo.Kryo kryo) {
            final com.esotericsoftware.kryo.Registration registration = kryo.getRegistration(DaoUtil.TypedParameter.class);
            if (registration.getSerializer().getClass() == com.esotericsoftware.kryo.serializers.FieldSerializer.class) {
                registration.setSerializer(INSTANCE);
            }
        }

        @Override
        public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final DaoUtil.TypedParameter parameter) {
            final Object value = parameter.value();
            if (value != null && !CacheKeyBindings.isSupportedValue(value)) {
                throw new UncacheableArgument();
            }
            output.writeString(CacheKeyBindings.identities.get(parameter.bindingType()));
            kryo.writeClassAndObject(output, value);
        }

        @Override
        public DaoUtil.TypedParameter read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input,
                final Class<? extends DaoUtil.TypedParameter> type) {
            throw new UnsupportedOperationException("DAO cache keys are write-only");
        }
    }

    /** Kryo's stock DateSerializer writes and copies a Timestamp through getTime(), discarding sub-millisecond nanos. */
    private static final class TimestampSerializer extends com.esotericsoftware.kryo.Serializer<java.sql.Timestamp> {
        private static final TimestampSerializer INSTANCE = new TimestampSerializer();

        static void install(final com.esotericsoftware.kryo.Kryo kryo) {
            // Modify only the current DAO parser's stock registration. Preserve application serializers and IDs.
            final com.esotericsoftware.kryo.Registration registration = kryo.getRegistration(java.sql.Timestamp.class);
            final com.esotericsoftware.kryo.Serializer<?> serializer = registration.getSerializer();
            if (serializer.getClass() == com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer.class && !serializer.isImmutable()
                    && !serializer.getAcceptsNull()) {
                registration.setSerializer(INSTANCE);
            }
        }

        @Override
        public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final java.sql.Timestamp value) {
            output.writeLong(value.getTime());
            output.writeInt(value.getNanos());
        }

        @Override
        public java.sql.Timestamp read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input,
                final Class<? extends java.sql.Timestamp> type) {
            final java.sql.Timestamp value = new java.sql.Timestamp(input.readLong());
            value.setNanos(input.readInt());
            return value;
        }

        @Override
        public java.sql.Timestamp copy(final com.esotericsoftware.kryo.Kryo kryo, final java.sql.Timestamp value) {
            return (java.sql.Timestamp) value.clone();
        }
    }

    /**
     * Configures timestamp, record and immutable-container copying on the DAO's private, copy-only Kryo parser. Keeping the Kryo-linked
     * implementation in a nested class allows DAO creation and JSON/NONE caching without Kryo on the classpath.
     *
     * @param source the non-null cached result graph to copy
     */
    private record KryoCacheCopy(Object source) implements com.esotericsoftware.kryo.KryoCopyable<Object> {
        @Override
        @SuppressWarnings("unchecked")
        public Object copy(final com.esotericsoftware.kryo.Kryo kryo) {
            // ParserFactory creates a separate parser/pool for DaoImpl. Defaults are installed before any result
            // graph is visited; explicit application serializers remain authoritative. Kryo's context survives
            // graph resets, so a pooled instance receives the defaults only once.
            if (!kryo.getContext().containsKey(KryoCacheCopy.class)) {
                TimestampSerializer.install(kryo);
                FactoryContainerCopySerializer.install(kryo);
                kryo.addDefaultSerializer(Jdbc.OutParamResult.class, new OutputCopySerializer());
                kryo.addDefaultSerializer(Record.class, RecordCopySerializer.FACTORY);
                final ImmutableContainerCopySerializer serializer = ImmutableContainerCopySerializer.INSTANCE;
                for (final Class<?> type : ImmutableContainerCopySerializer.SUPPORTED_TYPES) {
                    kryo.addDefaultSerializer(type, serializer);
                    final com.esotericsoftware.kryo.Registration registration = kryo.getClassResolver().getRegistration(type);
                    if (registration != null) {
                        final Class<?> registeredSerializer = registration.getSerializer().getClass();
                        if (!registration.getSerializer().isImmutable()
                                && (registeredSerializer == com.esotericsoftware.kryo.serializers.CollectionSerializer.class
                                        || registeredSerializer == com.esotericsoftware.kryo.serializers.MapSerializer.class)) {
                            // Class/ID-only ParserFactory registrations precede these defaults. Replace only the
                            // stock copy implementation, retaining its registration ID and any application serializer.
                            registration.setSerializer(serializer);
                        }
                    }
                }
                kryo.getContext().put(KryoCacheCopy.class, Boolean.TRUE);
            }

            final Object copy = kryo.copy(source);
            final List<Runnable> viewRepairs = (List<Runnable>) kryo.getGraphContext().get(ContainerCopyLayout.class);
            if (viewRepairs != null) {
                viewRepairs.forEach(Runnable::run);
            }
            return copy;
        }

        @SuppressWarnings("unchecked")
        private static Object copyPart(final com.esotericsoftware.kryo.Kryo kryo, final Object value) {
            final Object copy = kryo.copy(value);
            // Application types can still use a serializer whose first child consumes the
            // pending reference. Keep repeated record components and backing fields together.
            if (copy != null && (copy != value || value instanceof Collection<?> || value instanceof Map<?, ?>)) {
                kryo.getOriginalToCopyMap().put(value, copy);
            }
            return copy;
        }
    }

    /** Publish a mutable backing map before any entry can refer back to it or to one of its views. */
    private static final class ReferencedMapSerializer extends com.esotericsoftware.kryo.serializers.MapSerializer<Map<?, ?>> {
        @Override
        protected Map<?, ?> createCopy(final com.esotericsoftware.kryo.Kryo kryo, final Map<?, ?> original) {
            final Map<?, ?> copy;
            if (original instanceof final java.util.TreeMap<?, ?> sorted) {
                copy = new java.util.TreeMap<>(sorted.comparator());
            } else if (original instanceof final java.util.concurrent.ConcurrentSkipListMap<?, ?> sorted) {
                copy = new java.util.concurrent.ConcurrentSkipListMap<>(sorted.comparator());
            } else {
                copy = super.createCopy(kryo, original);
            }
            kryo.reference(copy);
            return copy;
        }
    }

    private abstract static class ContainerCopySerializer extends com.esotericsoftware.kryo.Serializer<Object> {
        @Override
        public final void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final Object value) {
            throw new UnsupportedOperationException("DAO cache container serializers support copying only");
        }

        @Override
        public final Object read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input, final Class<?> type) {
            throw new UnsupportedOperationException("DAO cache container serializers support copying only");
        }
    }

    // Kryo's field serializer cannot construct an OutParamResult. Keep mutable output values
    // in the same copy graph as the rest of the result, including a surrounding tuple.
    private static final class OutputCopySerializer extends ContainerCopySerializer {
        @Override
        public Object copy(final com.esotericsoftware.kryo.Kryo kryo, final Object original) {
            return copyProcedureOutputs((Jdbc.OutParamResult) original, value -> KryoCacheCopy.copyPart(kryo, value));
        }
    }

    /**
     * Kryo's JDK factory serializers can publish a mutable staging collection, or lose a map's
     * pending reference while copying its first entry. Repairing only a record or view's fields
     * misses aliases encountered earlier in an ordinary list, array or bean.
     */
    private static final class FactoryContainerCopySerializer extends ContainerCopySerializer {
        private static final Class<?> SMALL_LIST = List.of(1).getClass();
        private static final Class<?> SUB_LIST = List.of(1).subList(0, 1).getClass();
        private final boolean singleton;
        private final Set<Object> constructing = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>(2));

        private FactoryContainerCopySerializer(final boolean singleton) {
            this.singleton = singleton;
            setAcceptsNull(!singleton);
        }

        static void install(final com.esotericsoftware.kryo.Kryo kryo) {
            final FactoryContainerCopySerializer factories = new FactoryContainerCopySerializer(false);
            install(kryo, factories, com.esotericsoftware.kryo.serializers.ImmutableCollectionsSerializers.JdkImmutableListSerializer.class,
                    List.of().getClass(), SMALL_LIST, SUB_LIST);
            install(kryo, factories, com.esotericsoftware.kryo.serializers.ImmutableCollectionsSerializers.JdkImmutableSetSerializer.class, Set.of().getClass(),
                    Set.of(1).getClass());
            install(kryo, factories, com.esotericsoftware.kryo.serializers.ImmutableCollectionsSerializers.JdkImmutableMapSerializer.class, Map.of().getClass(),
                    Map.of(1, 1).getClass());
            final FactoryContainerCopySerializer singletons = new FactoryContainerCopySerializer(true);
            install(kryo, singletons, com.esotericsoftware.kryo.serializers.DefaultSerializers.CollectionsSingletonListSerializer.class,
                    java.util.Collections.singletonList(null).getClass());
            install(kryo, singletons, com.esotericsoftware.kryo.serializers.DefaultSerializers.CollectionsSingletonSetSerializer.class,
                    java.util.Collections.singleton(null).getClass());
            install(kryo, singletons, com.esotericsoftware.kryo.serializers.DefaultSerializers.CollectionsSingletonMapSerializer.class,
                    java.util.Collections.singletonMap(null, null).getClass());
            final ReferencedMapSerializer maps = new ReferencedMapSerializer();
            install(kryo, maps, com.esotericsoftware.kryo.serializers.MapSerializer.class, HashMap.class, LinkedHashMap.class, java.util.IdentityHashMap.class,
                    java.util.WeakHashMap.class, java.util.Hashtable.class, ConcurrentHashMap.class);
            install(kryo, maps, com.esotericsoftware.kryo.serializers.DefaultSerializers.TreeMapSerializer.class, java.util.TreeMap.class);
            install(kryo, maps, com.esotericsoftware.kryo.serializers.DefaultSerializers.ConcurrentSkipListMapSerializer.class,
                    java.util.concurrent.ConcurrentSkipListMap.class);
        }

        private static void install(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.Serializer<?> adapter, final Class<?> stock,
                final Class<?>... types) {
            // Replace only stock serializers for these exact JDK classes. A default for Map
            // would also intercept application subclasses and specialized map policies.
            for (final Class<?> type : types) {
                final var registration = kryo.isRegistrationRequired() ? kryo.getClassResolver().getRegistration(type) : kryo.getRegistration(type);
                if (registration != null && registration.getSerializer().getClass() == stock && !registration.getSerializer().isImmutable()
                        && registration.getSerializer().getAcceptsNull() == adapter.getAcceptsNull()) {
                    registration.setSerializer(adapter);
                }
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object copy(final com.esotericsoftware.kryo.Kryo kryo, final Object original) {
            // The factory needs every element before the final immutable object exists.
            if (!constructing.add(original)) {
                throw new UnsupportedOperationException("Cannot copy a cycle through an immutable JDK container factory");
            }
            try {
                final Object copy;
                if (singleton) {
                    if (original instanceof final Map<?, ?> map) {
                        final Map.Entry<?, ?> entry = map.entrySet().iterator().next();
                        copy = java.util.Collections.singletonMap(kryo.copy(entry.getKey()), kryo.copy(entry.getValue()));
                    } else if (original instanceof final List<?> list) {
                        copy = java.util.Collections.singletonList(kryo.copy(list.getFirst()));
                    } else {
                        copy = java.util.Collections.singleton(kryo.copy(((Set<?>) original).iterator().next()));
                    }
                } else if (original instanceof final Map<?, ?> map) {
                    final Map.Entry<?, ?>[] entries = new Map.Entry<?, ?>[map.size()];
                    int i = 0;
                    for (final Map.Entry<?, ?> entry : map.entrySet()) {
                        entries[i++] = Map.entry(kryo.copy(entry.getKey()), kryo.copy(entry.getValue()));
                    }
                    copy = Map.ofEntries(entries);
                } else {
                    final Collection<?> items = (Collection<?>) original;
                    final Object[] values = new Object[items.size()];
                    int i = 0;
                    for (final Object item : items) {
                        values[i++] = kryo.copy(item);
                    }
                    if (items instanceof final List<?> list) {
                        final List<?> result = permitsNulls(list) ? Arrays.stream(values).toList() : List.of(values);
                        copy = items.getClass() == SUB_LIST ? result.subList(0, result.size()) : result;
                    } else {
                        copy = Set.of(values);
                    }
                }
                kryo.getOriginalToCopyMap().put(original, copy);
                return copy;
            } finally {
                constructing.remove(original);
            }
        }

        private static boolean permitsNulls(final List<?> list) {
            // Stream.toList() and List.of() can use the same class with different null policies.
            // Preserve both the policy and the concrete class required by typed arrays.
            if (list.getClass() == SMALL_LIST || list == List.of()) {
                return false;
            }
            if (list.getClass() != SUB_LIST && list.size() <= 2) {
                return true;
            }
            // A zero-length view inherits the policy without searching the original list.
            try {
                list.subList(0, 0).contains(null);
                return true;
            } catch (final NullPointerException rejectsNulls) {
                return false;
            }
        }
    }

    /** Kryo's stock RecordSerializer shares a record unchanged, including any mutable components. */
    private static final class RecordCopySerializer<T> extends com.esotericsoftware.kryo.serializers.RecordSerializer<T> {
        private static final com.esotericsoftware.kryo.SerializerFactory.BaseSerializerFactory<RecordCopySerializer<?>> FACTORY = new com.esotericsoftware.kryo.SerializerFactory.BaseSerializerFactory<>() {
            @Override
            @SuppressWarnings("rawtypes")
            public RecordCopySerializer<?> newSerializer(final com.esotericsoftware.kryo.Kryo owner, final Class type) {
                final Class<?> recordType = type;
                return new RecordCopySerializer<>(recordType);
            }
        };
        private final Constructor<T> constructor;
        private final Method[] accessors;
        private final Set<T> constructing = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>(1));

        RecordCopySerializer(final Class<T> type) {
            super(type);
            setImmutable(false);
            final java.lang.reflect.RecordComponent[] components = type.getRecordComponents();
            final Class<?>[] parameterTypes = new Class<?>[components.length];
            accessors = new Method[components.length];
            for (int i = 0; i < components.length; i++) {
                parameterTypes[i] = components[i].getType();
                accessors[i] = components[i].getAccessor();
                accessors[i].trySetAccessible();
            }

            try {
                constructor = type.getDeclaredConstructor(parameterTypes);
                constructor.trySetAccessible();
            } catch (final NoSuchMethodException e) {
                throw new com.esotericsoftware.kryo.KryoException("Missing canonical constructor for " + type.getName(), e);
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public T copy(final com.esotericsoftware.kryo.Kryo kryo, final T original) {
            // A record has no writable fields. Until all its components have been copied, there is no
            // instance that can stand in for a reference back to this record in the same graph.
            if (!constructing.add(original)) {
                throw new UnsupportedOperationException("Cannot copy a cycle through the record constructor of " + original.getClass().getName());
            }

            try {
                final Object[] values = new Object[accessors.length];
                for (int i = 0; i < accessors.length; i++) {
                    values[i] = KryoCacheCopy.copyPart(kryo, accessors[i].invoke(original));
                }

                final T copy = constructor.newInstance(values);
                // Child copies may have consumed Kryo's pending reference. Publish the completed record
                // explicitly so repeated references to it resolve to this same copy.
                kryo.getOriginalToCopyMap().put(original, copy);
                return copy;
            } catch (final java.lang.reflect.InvocationTargetException e) {
                // WHY: Rethrow fatal Error causes (e.g., OutOfMemoryError, StackOverflowError, AssertionError)
                // unwrapped instead of burying them inside a KryoException.
                if (e.getCause() instanceof final Error error) {
                    throw error;
                }
                throw new com.esotericsoftware.kryo.KryoException("Failed to copy record " + original.getClass().getName(), e);
            } catch (final ReflectiveOperationException e) {
                throw new com.esotericsoftware.kryo.KryoException("Failed to copy record " + original.getClass().getName(), e);
            } finally {
                constructing.remove(original);
            }
        }
    }

    /** Copies wrapper structure while delegating native backing containers and arbitrary values to Kryo. */
    private static final class ImmutableContainerCopySerializer extends ContainerCopySerializer {
        // A ClassValue on a JDK view would keep a child-loaded serializer alive. Store layouts for
        // ordinary classes from this loader or its ancestors in the serializer's own map instead.
        // Hidden classes can unload independently of their loader. Use ClassValue for them and for
        // descendant classes only when the class can safely retain this serializer's loader.
        private static final ClassLoader serializerClassLoader = ImmutableContainerCopySerializer.class.getClassLoader();
        private static final ImmutableContainerCopySerializer INSTANCE = new ImmutableContainerCopySerializer();
        private static final Set<Class<?>> SUPPORTED_TYPES = initSupportedTypes();
        private final Map<Class<?>, ContainerCopyLayout> layouts = new ConcurrentHashMap<>();
        private final ClassValue<ContainerCopyLayout> classBoundLayouts = new ClassValue<>() {
            @Override
            protected ContainerCopyLayout computeValue(final Class<?> type) {
                return new ContainerCopyLayout(type);
            }
        };

        private ContainerCopyLayout layoutOf(final Class<?> type) {
            final ContainerCopyLayout layout = layouts.get(type);

            if (layout != null) {
                return layout;
            }

            final ClassLoader typeClassLoader = type.getClassLoader();

            if (!type.isHidden() && JdbcUtil.isSameOrAncestorClassLoader(typeClassLoader, serializerClassLoader)) {
                return layouts.computeIfAbsent(type, ContainerCopyLayout::new);
            } else if (JdbcUtil.isSameOrAncestorClassLoader(serializerClassLoader, typeClassLoader)) {
                return classBoundLayouts.get(type);
            } else {
                return new ContainerCopyLayout(type);
            }
        }

        /** Returns the bounded wrapper families and JDK views whose fields need constructor-free copying. */
        private static Set<Class<?>> initSupportedTypes() {
            final Set<Class<?>> types = new java.util.LinkedHashSet<>(List.of(com.landawn.abacus.util.ImmutableCollection.class, ImmutableList.class,
                    ImmutableSet.class, com.landawn.abacus.util.ImmutableSortedSet.class, com.landawn.abacus.util.ImmutableNavigableSet.class,
                    ImmutableMap.class, com.landawn.abacus.util.ImmutableSortedMap.class, com.landawn.abacus.util.ImmutableNavigableMap.class,
                    com.landawn.abacus.util.ImmutableBiMap.class, com.landawn.abacus.util.BiMap.class));
            final Class<?>[] permittedListTypes = ImmutableList.class.getPermittedSubclasses();
            if (permittedListTypes != null) {
                java.util.Collections.addAll(types, permittedListTypes);
            }

            // Obtain private JDK implementation classes from public factories instead of naming VM internals.
            final List<Object> list = new ArrayList<>();
            final java.util.TreeSet<Object> set = new java.util.TreeSet<>();
            final java.util.TreeMap<Object, Object> map = new java.util.TreeMap<>();
            types.add(java.util.Collections.unmodifiableCollection(list).getClass());
            types.add(java.util.Collections.unmodifiableList(list).getClass());
            types.add(java.util.Collections.unmodifiableList(new java.util.LinkedList<>()).getClass());
            types.add(java.util.Collections.unmodifiableSet(set).getClass());
            types.add(java.util.Collections.unmodifiableSortedSet(set).getClass());
            types.add(java.util.Collections.unmodifiableNavigableSet(set).getClass());
            types.add(java.util.Collections.unmodifiableMap(map).getClass());
            types.add(java.util.Collections.unmodifiableSortedMap(map).getClass());
            types.add(java.util.Collections.unmodifiableNavigableMap(map).getClass());
            types.add(java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()).getClass());
            types.add(list.subList(0, 0).getClass());
            types.add(new java.util.LinkedList<>().subList(0, 0).getClass());
            types.add(java.util.Arrays.asList(new Object[0]).subList(0, 0).getClass());
            types.add(map.headMap(0, true).getClass());
            types.add(map.descendingMap().getClass());
            return java.util.Collections.unmodifiableSet(types);
        }

        @Override
        public Object copy(final com.esotericsoftware.kryo.Kryo kryo, final Object original) {
            ContainerCopyAccess.requireAvailable();
            return layoutOf(original.getClass()).copy(kryo, original);
        }
    }

    /** Checks and caches actual Unsafe access only when an adapted wrapper needs copying. */
    private static final class ContainerCopyAccess {
        private static final Availability availability = checkAvailability();

        private static void requireAvailable() {
            if (availability.failure() != null) {
                // Keep one capability failure, but give each invocation its own exception and call-site stack.
                throw new UnsupportedOperationException(
                        "KRYO cache copying of immutable containers requires sun.misc.Unsafe memory access. " + availability.failure()
                                + " Register an application serializer that avoids Unsafe, or choose a compatible cache serialization mode.",
                        availability.cause());
            }
        }

        private static Availability checkAvailability() {
            try {
                if (!com.esotericsoftware.kryo.util.Util.unsafe) {
                    return new Availability("false".equals(System.getProperty("kryo.unsafe")) ? "Kryo support is disabled by -Dkryo.unsafe=false."
                            : "Kryo reports Unsafe unavailable in this runtime.", null);
                }

                // Kryo can retain a non-null Unsafe handle while the JVM denies its memory operations. Probe
                // offsets, allocation and primitive/reference access on a private disposable object before
                // entering ClassValue: failed computeValue calls are otherwise retried for every cache copy.
                final sun.misc.Unsafe unsafe = com.esotericsoftware.kryo.unsafe.UnsafeUtil.unsafe;
                final long referenceOffset = unsafe.objectFieldOffset(AccessProbe.class.getDeclaredField("reference"));
                final long numberOffset = unsafe.objectFieldOffset(AccessProbe.class.getDeclaredField("number"));
                final AccessProbe probe = (AccessProbe) unsafe.allocateInstance(AccessProbe.class);
                unsafe.putObject(probe, referenceOffset, probe);
                unsafe.putLong(probe, numberOffset, 1L);
                if (unsafe.getObject(probe, referenceOffset) != probe || unsafe.getLong(probe, numberOffset) != 1L) {
                    throw new IllegalStateException("Unsafe field access did not preserve the probe values");
                }
                return new Availability(null, null);
            } catch (final UnsupportedOperationException e) {
                return new Availability("The JVM does not permit the required operations (for example, --sun-misc-unsafe-memory-access=deny).", e);
            } catch (final ReflectiveOperationException | RuntimeException | LinkageError e) {
                return new Availability("The required Unsafe operations are unavailable under the current JVM or dependency settings.", e);
            }
        }

        private record Availability(String failure, Throwable cause) {
        }

        private static final class AccessProbe {
            private Object reference;
            private long number;
        }
    }

    /**
     * Cached field metadata for wrapper copying. Unsafe is loaded only when a supported wrapper is visited;
     * ordinary Kryo graphs keep working when Unsafe is unavailable. FieldSerializer cannot handle the JDK's
     * unmodifiable decorators without module opens. Copying their fields preserves backing equality policies,
     * view relationships and application-subclass state without making those fields reflectively accessible.
     */
    private static final class ContainerCopyLayout {
        private static final sun.misc.Unsafe unsafe = com.esotericsoftware.kryo.unsafe.UnsafeUtil.unsafe;
        private final Class<?> type;
        private final CopiedContainerField[] fields;
        private final long setMapOffset;
        private final long setViewOffset;
        private final long listRootOffset;
        private final long listModCountOffset;
        private final long inverseOffset;

        private ContainerCopyLayout(final Class<?> type) {
            this.type = type;
            final List<CopiedContainerField> copiedFields = new ArrayList<>();
            long setMap = -1;
            long setView = -1;
            long listRoot = -1;
            long listModCount = -1;
            long inverse = -1;
            for (Class<?> declaring = type; declaring != Object.class; declaring = declaring.getSuperclass()) {
                // "Is this a JDK class?" is the question: every adapted view lives in java.util, so key off the
                // module name rather than relying on the bootstrap loader being represented as null.
                final boolean jdkType = "java.base".equals(declaring.getModule().getName());
                for (final java.lang.reflect.Field field : declaring.getDeclaredFields()) {
                    final int modifiers = field.getModifiers();
                    if (java.lang.reflect.Modifier.isStatic(modifiers)) {
                        continue;
                    }
                    final long offset = unsafe.objectFieldOffset(field);
                    if (jdkType && declaring.getSimpleName().equals("SetFromMap")) {
                        if (field.getName().equals("m")) {
                            setMap = offset;
                        } else if (field.getName().equals("s")) {
                            setView = offset;
                        }
                    }
                    if (jdkType && field.getName().equals("root") && java.util.AbstractList.class.isAssignableFrom(declaring)) {
                        listRoot = offset;
                    } else if (declaring == java.util.AbstractList.class && field.getName().equals("modCount")) {
                        listModCount = offset;
                    }

                    // JDK view caches are derived from their backing container. BiMap's inverse participates in
                    // the graph, but its key/value/entry-set caches can be rebuilt lazily; suppliers are policies.
                    if (declaring == com.landawn.abacus.util.BiMap.class && field.getName().equals("invertedView")) {
                        inverse = offset;
                        continue;
                    }
                    if (java.lang.reflect.Modifier.isTransient(modifiers) && (jdkType || declaring == com.landawn.abacus.util.BiMap.class)) {
                        continue;
                    }
                    final boolean shared = jdkType && java.util.Comparator.class.isAssignableFrom(field.getType())
                            || declaring == com.landawn.abacus.util.BiMap.class && java.util.function.Supplier.class.isAssignableFrom(field.getType());
                    copiedFields.add(new CopiedContainerField(offset, field.getType(), shared));
                }
            }
            fields = copiedFields.toArray(new CopiedContainerField[0]);
            setMapOffset = setMap;
            setViewOffset = setView;
            listRootOffset = listRoot;
            listModCountOffset = listModCount;
            inverseOffset = inverse;
        }

        @SuppressWarnings("unchecked")
        private Object copy(final com.esotericsoftware.kryo.Kryo kryo, final Object original) {
            final Object inverse = inverseOffset < 0 ? null : unsafe.getObjectVolatile(original, inverseOffset);
            final Object copy;
            final Object inverseCopy;
            try {
                copy = unsafe.allocateInstance(type);
                inverseCopy = inverse == null ? null : unsafe.allocateInstance(type);
            } catch (final InstantiationException e) {
                throw new com.esotericsoftware.kryo.KryoException("Cannot allocate cache container: " + type.getName(), e);
            }
            // Reference the final runtime type before descending so all cycles and aliases point to this copy.
            kryo.reference(copy);
            if (inverse != null) {
                // An entry may lead back to the inverse before Kryo has registered either backing map.
                // Reserve both views now and populate the second only after both maps are available.
                kryo.getOriginalToCopyMap().put(inverse, inverseCopy);
                unsafe.putObject(copy, inverseOffset, inverseCopy);
                unsafe.putObject(inverseCopy, inverseOffset, copy);
            }
            for (final CopiedContainerField field : fields) {
                field.copy(kryo, original, copy);
            }
            if (inverse != null) {
                for (final CopiedContainerField field : fields) {
                    field.copy(kryo, inverse, inverseCopy);
                }
            }
            if (setViewOffset >= 0) {
                // SetFromMap's transient key view is required state, unlike an optional unmodifiable-map cache.
                unsafe.putObject(copy, setViewOffset, ((Map<?, ?>) unsafe.getObject(copy, setMapOffset)).keySet());
            }
            if (listRootOffset >= 0 && listModCountOffset >= 0) {
                // Kryo rebuilds the native list through add(), so a sublist must observe the copied root's new
                // modification count. Defer until the graph is complete: the root may itself contain this view.
                List<Runnable> viewRepairs = (List<Runnable>) kryo.getGraphContext().get(ContainerCopyLayout.class);
                if (viewRepairs == null) {
                    viewRepairs = new ArrayList<>();
                    kryo.getGraphContext().put(ContainerCopyLayout.class, viewRepairs);
                }
                viewRepairs.add(() -> unsafe.putInt(copy, listModCountOffset, unsafe.getInt(unsafe.getObject(copy, listRootOffset), listModCountOffset)));
            }
            return copy;
        }
    }

    /**
     * One cached field operation; policy objects are retained as in Kryo's sorted-container serializers.
     *
     * @param offset the instance-field offset supplied by Unsafe
     * @param type the declared field type
     * @param shared whether the field is a comparator or BiMap factory to retain by reference
     */
    private record CopiedContainerField(long offset, Class<?> type, boolean shared) {
        private void copy(final com.esotericsoftware.kryo.Kryo kryo, final Object source, final Object target) {
            final sun.misc.Unsafe unsafe = ContainerCopyLayout.unsafe;
            if (!type.isPrimitive()) {
                final Object value = unsafe.getObject(source, offset);
                unsafe.putObject(target, offset, shared ? value : KryoCacheCopy.copyPart(kryo, value));
            } else if (type == boolean.class) {
                unsafe.putBoolean(target, offset, unsafe.getBoolean(source, offset));
            } else if (type == byte.class) {
                unsafe.putByte(target, offset, unsafe.getByte(source, offset));
            } else if (type == char.class) {
                unsafe.putChar(target, offset, unsafe.getChar(source, offset));
            } else if (type == short.class) {
                unsafe.putShort(target, offset, unsafe.getShort(source, offset));
            } else if (type == int.class) {
                unsafe.putInt(target, offset, unsafe.getInt(source, offset));
            } else if (type == long.class) {
                unsafe.putLong(target, offset, unsafe.getLong(source, offset));
            } else if (type == float.class) {
                unsafe.putFloat(target, offset, unsafe.getFloat(source, offset));
            } else if (type == double.class) {
                unsafe.putDouble(target, offset, unsafe.getDouble(source, offset));
            }
        }
    }

    // Test for all-default keys once per complete group. Discarding a chunk containing just zero or null
    // would lose that row's position when any other chunk of the group supplies a non-default key.
    private static final Predicate<Object> KEEP_CHUNK_KEYS = ignored -> false;

    /**
     * Stages mixed-batch keys until commit. A driver can return too many keys for one chunk and
     * too few for another, so compare totals across a whole run of the same SQL shape. The row
     * snapshot fixes each key's destination. The eventual result list doubles as the key buffer,
     * with no per-row pair, second entity cursor or queue for keys returned ahead of their rows.
     */
    static final class DeferredIdAssignments {
        // A null key among non-default keys is a real assignment, unlike an unkeyed run.
        private static final Object NO_KEY = new Object();

        private final List<?> entities;
        private final List<Object> ids;
        private int runStart;
        private int runEnd;
        private long runKeyCount;
        private boolean onlyDefaultKeys = true;

        DeferredIdAssignments(final List<?> entities) {
            this.entities = entities;
            ids = new ArrayList<>(entities.size());
        }

        void addChunk(final int rowCount, final List<?> keys, final Predicate<Object> isDefaultIdTester) {
            runEnd += rowCount;
            runKeyCount += keys.size();

            for (final Object key : keys) {
                if (onlyDefaultKeys) {
                    onlyDefaultKeys = isDefaultIdTester.test(key);
                }

                // Count every key for diagnostics, but never buffer more than the batch can use.
                if (ids.size() < entities.size()) {
                    ids.add(key);
                }
            }
        }

        void finishRun(final Logger daoLogger) {
            final int rowCount = runEnd - runStart;
            if (onlyDefaultKeys || runKeyCount != rowCount) {
                if (!onlyDefaultKeys) {
                    warnKeyCountMismatch(daoLogger, runKeyCount, rowCount);
                }

                // Realign the next run even when this one returned fewer or more keys than rows.
                while (ids.size() > runStart) {
                    ids.removeLast();
                }
                while (ids.size() < runEnd) {
                    ids.add(NO_KEY);
                }
            }

            runStart = runEnd;
            runKeyCount = 0;
            onlyDefaultKeys = true;
        }

        List<Object> apply(final boolean isOneId, final Function<Object, Object> idGetter, final BiConsumer<Object, Object> idSetter,
                final EnclosingIdSnapshot enclosingIds) {
            writeBatchInsertKeys(entities, ids, isOneId, null, 0, idGetter, idSetter, enclosingIds);

            // Read complete IDs after all setters have run, including composite IDs and rows with no generated key.
            for (int i = 0; i < entities.size(); i++) {
                ids.set(i, idGetter.apply(entities.get(i)));
            }
            return ids;
        }
    }

    /**
     * Executes the pending batch of a custom {@code @Query} INSERT method. Generated keys are read back only when
     * the query was prepared to return them; otherwise the batch is executed as a plain update, because calling
     * {@code getGeneratedKeys()} on a statement that did not request them fails on some drivers (e.g. MySQL
     * Connector/J).
     *
     * @param preparedQuery the query holding the batch to execute
     * @param generatedKeys the key mapper, or {@code null} if the statement was prepared without generated keys
     * @return all key slots for this chunk, or an empty list when no keys were requested
     * @throws SQLException if executing the batch or extracting generated keys fails
     */
    private static List<Object> executeCustomBatchInsert(final AbstractQuery<?, ?> preparedQuery, final CustomInsertKeys generatedKeys) throws SQLException {
        if (generatedKeys != null) {
            return preparedQuery.batchInsert(generatedKeys, KEEP_CHUNK_KEYS);
        }

        preparedQuery.batchUpdate();

        // Only void INSERTs take this path. Reuse the empty result across all their chunks.
        return List.of();
    }

    /**
     * Resolves the most appropriate DAO instance for loading a join entity referenced by a {@code @JoinedBy} relationship.
     *
     * <p>This method searches the internal DAO pool for a registered DAO whose target entity class matches the
     * specified {@code referencedEntityClass} and whose data source matches the provided {@code ds}. If a matching
     * DAO is found, it is returned and, unless it overrides {@code dataSource()} or {@code targetEntityClass()}, cached
     * in the join entity DAO pool for subsequent lookups. If no matching DAO is found, a warning is logged and the
     * {@code defaultDao} is returned as a fallback.</p>
     *
     * <p>The fallback {@code defaultDao} is never cached. A bounded miss cache avoids repeated registry scans and
     * warnings; every successful DAO registration invalidates it so a later registration can take over. A miss is not
     * cached while a candidate for the entity and requested operation overrides {@code dataSource()}, or while a
     * registered DAO supporting the requested operation and {@code ds} overrides {@code targetEntityClass()} (a DAO not
     * overriding {@code dataSource()} supports only the data source it was created with): its route or target may change
     * without another registration, so such DAOs must be checked again on every lookup.
     * The warning is still logged once per entity, data source and operation until the next registration; a repeated
     * miss that rescans the registry (while such a candidate is registered) is logged at debug level, and a remembered
     * miss returns {@code defaultDao} without logging. Misses keep only weak references to the target class and data source
     * so they can be collected independently of the fallback DAO.</p>
     *
     * @param referencedEntityClass the entity class of the join target (the entity being referenced)
     * @param ds the {@link javax.sql.DataSource} that the returned DAO should be associated with
     * @param defaultDao the fallback DAO to return if no specific DAO is found for the referenced entity class
     * @return the DAO instance best suited for loading instances of {@code referencedEntityClass}, or
     *         {@code defaultDao} if no matching DAO has been registered
     */
    @SuppressWarnings("rawtypes")
    static DaoBase getApplicableDaoForJoinEntity(final Class<?> referencedEntityClass, final javax.sql.DataSource ds, final DaoBase defaultDao) {
        return getApplicableDaoForJoinEntity(referencedEntityClass, ds, defaultDao, false);
    }

    /**
     * Resolves a join DAO that supports the requested operation, falling back to the source DAO.
     *
     * @param referencedEntityClass the joined entity type
     * @param ds the data source, compared by identity
     * @param defaultDao the source DAO used when no suitable target DAO is registered
     * @param forDelete whether the target DAO must support DELETE statements
     * @return the matching DAO, or {@code defaultDao}
     */
    @SuppressWarnings("rawtypes")
    private static DaoBase getApplicableDaoForJoinEntity(final Class<?> referencedEntityClass, final javax.sql.DataSource ds, final DaoBase defaultDao,
            final boolean forDelete) {
        // A read-only/non-update DAO can load a join, but its SQL gate rejects DELETE. Keep the
        // operation in the cache key so a previously loaded join cannot poison a later delete.
        final JoinEntityDaoCacheKey key = new JoinEntityDaoCacheKey(referencedEntityClass, ds, forDelete);
        final DaoBase joinEntityDao = joinEntityDaoPool.get(key);

        if (joinEntityDao != null) {
            return joinEntityDao;
        }

        final long registrationVersion;

        synchronized (joinEntityDaoMisses) {
            registrationVersion = daoRegistrationVersion;

            if (Boolean.TRUE.equals(joinEntityDaoMisses.get(key))) {
                return defaultDao;
            }
        }

        boolean hasRoutedCandidate = false;
        for (final PooledDao pooledDao : daoPool.values()) {
            final DaoBase dao = pooledDao.dao;

            if (forDelete && !Dao.class.isAssignableFrom(pooledDao.daoInterface)) {
                continue;
            }

            final boolean routed = pooledDao.dataSourceOverridden;

            if (!routed && pooledDao.key.dataSource != ds) {
                // Bound to another data source for good: it can never serve ds, whatever its target.
                continue;
            }

            final boolean retargetable = pooledDao.targetEntityClassOverridden;

            // WHY: an overriding targetEntityClass() can return another class on a later call without a registration
            // change, so such a DAO may start matching an entity it did not match during this scan. Treat it like a
            // routed candidate: no miss is remembered while it is registered.
            hasRoutedCandidate |= retargetable;

            if ((retargetable ? dao.targetEntityClass() : pooledDao.entityClass) == referencedEntityClass) {
                hasRoutedCandidate |= routed;
                if (routed && dao.dataSource() != ds) {
                    continue;
                }
                // An overriding data source or target can stop matching (or start matching after a miss) without a
                // registration change. Cache only fixed-source, fixed-target DAOs, and do not remember misses while a
                // routed or retargetable candidate exists.
                if (routed || retargetable) {
                    return dao;
                }
                final DaoBase existingDao = joinEntityDaoPool.putIfAbsent(key, dao);

                if (existingDao == null && daoPool.get(pooledDao.key) != pooledDao) {
                    // Evicted meanwhile: its eviction may have run before this entry was added, so drop the entry again
                    // rather than retaining the evicted proxy. It is still fine to use it for this call.
                    joinEntityDaoPool.remove(key, dao);
                }

                return existingDao == null ? dao : existingDao;
            }
        }

        final boolean warned;

        synchronized (joinEntityDaoMisses) {
            if (registrationVersion == daoRegistrationVersion) {
                // A routed candidate requires a rescan on every lookup. Update the warning marker
                // in place to avoid allocating two new weak references on every repeated miss.
                warned = joinEntityDaoMisses.replace(key, !hasRoutedCandidate) != null;

                if (!warned) {
                    joinEntityDaoMisses.put(key.weakCopy(), !hasRoutedCandidate);
                }
            } else {
                warned = false;
            }
        }

        JdbcUtil.logSafely(() -> {
            if (!warned) {
                JdbcUtil.logger.warn("No Dao interface/instance found for join operations(entityClass={}, dataSourceId={}, dao={})", referencedEntityClass,
                        System.identityHashCode(ds), defaultDao.getClass());
            } else if (JdbcUtil.logger.isDebugEnabled()) {
                JdbcUtil.logger.debug("No Dao interface/instance found for join operations(entityClass={}, dataSourceId={}, dao={})", referencedEntityClass,
                        System.identityHashCode(ds), defaultDao.getClass());
            }
        });

        // Don't cache defaultDao - the correct DAO may be registered later (e.g., during initialization).
        // Caching the wrong DAO here would permanently prevent the correct one from being found.

        return defaultDao;
    }

    /**
     * Immutable value object holding parsed metadata about a SQL query derived from a DAO method's
     * {@link Query @Query} annotation (or an equivalent SQL-script reference).
     *
     * <p>Each field corresponds either to an attribute of the source annotation (e.g., {@code queryTimeout},
     * {@code fetchSize}, {@code queryOperation}) or to a property derived from the SQL text itself (e.g., {@code isSelect},
     * {@code isInsert}, {@code isNamedQuery}, the parsed {@link ParsedSql}). Instances are created once during DAO
     * proxy initialization and reused for every invocation of the associated DAO method.</p>
     */
    static final class QueryInfo {
        /**
         * The SQL text with surrounding whitespace trimmed and at most one trailing semicolon stripped (trimming
         * again afterwards), except the semicolon ending a procedural block ({@code BEGIN ... END;},
         * {@code DECLARE ... END label;}, also after leading block labels: {@code <<outer>> BEGIN ... END outer;}); never
         * blank. For SQL resolved by id from a
         * {@link SqlMapper} it is the parameterized form ({@code ?} markers, no trailing semicolon), while
         * {@link #parsedSql} keeps the original named-parameter text; for a procedural block it is the original text,
         * with its semicolon.
         */
        final String sql;
        /**
         * The parsed form of {@link #sql} (or of the supplied named-parameter text), whose original SQL is normalized
         * the same way as {@link #sql}.
         */
        final ParsedSql parsedSql;
        /** The INSERT destination, resolved once for SQL without runtime fragments. */
        final String insertTable;
        /** The query timeout in seconds; a negative value means not set. */
        final int queryTimeout;
        /** The JDBC fetch size hint; only applied when positive. */
        final int fetchSize;
        /** Whether the query is executed as a batch operation. */
        final boolean isBatch;
        /** The number of statements per batch execution. */
        final int batchSize;
        /** The operation type controlling execution behavior; never {@code null} ({@link QueryOperation#DEFAULT} when not specified). */
        final QueryOperation queryOperation;
        /** Whether a single method parameter is bound as-is rather than decomposed. */
        final boolean isSingleParameter;
        /** Whether the reserved named parameters ({@code :now}, {@code :sysTime}, {@code :sysDate}) are auto-bound to the current time. */
        final boolean autoSetSysTimeParam;
        /** Whether this is a SELECT statement. */
        final boolean isSelect;
        /** Whether this is an INSERT statement. */
        final boolean isInsert;
        /** Whether this SQL represents a stored procedure call. */
        final boolean isProcedure;
        /** Whether the SQL uses named parameters (derived from the parsed SQL or the fragment hint). */
        final boolean isNamedQuery;
        /** Whether SQL fragments may introduce named parameters absent from the static SQL. */
        final boolean fragmentsContainNamedParameters;
        private final boolean mappedProcedure;
        private final TimeParameters staticTimeParameters;

        /** Uses the static plan unless the statement can introduce additional aliases at call time. */
        private TimeParameters timeParametersFor(final ParsedSql expanded) {
            return autoSetSysTimeParam && isNamedQuery && expanded != parsedSql && (fragmentsContainNamedParameters || isBatch)
                    ? TimeParameters.of(expanded.namedParameters())
                    : staticTimeParameters;
        }

        /**
         * Constructs a new {@code QueryInfo} from annotation attributes and derived SQL properties.
         *
         * <p>The SQL string is normalized: surrounding whitespace is trimmed and at most one trailing semicolon is
         * stripped, trimming again afterwards. The semicolon is kept when it ends a procedural block: SQL whose first
         * keyword (after whitespace, comments and any leading block labels such as {@code <<outer>>}) is {@code BEGIN} or
         * {@code DECLARE} and which ends with {@code END},
         * optionally followed by a block label, before that semicolon (a PostgreSQL {@code BEGIN;} or
         * {@code BEGIN TRANSACTION;} still loses it). If {@code parsedSql} is {@code null}, the normalized SQL string
         * is parsed; otherwise its original SQL is normalized the same way and, when that changes it, re-parsed. A {@code null}
         * {@code queryOperation} is stored as {@link QueryOperation#DEFAULT}. The {@code isNamedQuery} flag is derived
         * from the presence of named parameters in the parsed SQL or from the {@code fragmentsContainNamedParameters}
         * hint.</p>
         *
         * @param sql the raw SQL string (must not be blank once normalized); surrounding whitespace and at most one
         *        trailing semicolon (not one ending a procedural block) are removed
         * @param parsedSql the pre-parsed SQL, or {@code null} to parse from {@code sql}; its original SQL is normalized
         *        as {@code sql} is, and re-parsed when normalization changes it
         * @param queryTimeout the query timeout in seconds; a negative value means not set (0 is passed through to JDBC as "no limit")
         * @param fetchSize the JDBC fetch size hint; only applied when positive (otherwise SELECT queries get a default derived from the QueryOperation/return type)
         * @param isBatch {@code true} if this query should be executed as a batch operation
         * @param batchSize the number of statements per batch execution
         * @param queryOperation the {@link QueryOperation} operation type controlling execution behavior, or {@code null}
         *        for {@link QueryOperation#DEFAULT}
         * @param isSingleParameter {@code true} if a single method parameter should be bound as-is rather than decomposed
         * @param autoSetSysTimeParam {@code true} to automatically bind the current time to the reserved named parameters
         *        ({@code :now}, {@code :sysTime}, {@code :sysDate}) when they appear in the SQL
         * @param isSelect {@code true} if this is a SELECT statement
         * @param isInsert {@code true} if this is an INSERT statement
         * @param isProcedure {@code true} if this SQL represents a stored procedure call
         * @param fragmentsContainNamedParameters {@code true} if the SQL text injected via {@code @SqlFragment}/{@code @SqlFragmentList} parameters contains named parameters
         * @throws IllegalArgumentException if {@code sql} is blank once normalized, if parsing the normalized {@code sql}
         *         ({@code parsedSql} is {@code null}) or the normalized original SQL of {@code parsedSql} (normalization
         *         changed it) rejects mixed or malformed parameter syntax, or if
         *         {@code fragmentsContainNamedParameters} is {@code true} but the resolved SQL has positional
         *         parameters and no named parameters
         */
        QueryInfo(final String sql, final ParsedSql parsedSql, final int queryTimeout, final int fetchSize, final boolean isBatch, final int batchSize,
                final QueryOperation queryOperation, final boolean isSingleParameter, final boolean autoSetSysTimeParam, final boolean isSelect,
                final boolean isInsert, final boolean isProcedure, final boolean fragmentsContainNamedParameters) throws IllegalArgumentException {
            this.sql = N.checkArgNotBlank(normalizeQuerySql(sql), cs.sql);
            mappedProcedure = isProcedure && parsedSql != null;
            if (parsedSql == null) {
                this.parsedSql = ParsedSql.parse(this.sql);
            } else {
                final String normalizedOrig = normalizeQuerySql(parsedSql.originalSql());
                this.parsedSql = normalizedOrig.equals(parsedSql.originalSql()) ? parsedSql : ParsedSql.parse(normalizedOrig);
            }
            this.queryTimeout = queryTimeout;
            this.fetchSize = fetchSize;
            this.isBatch = isBatch;
            this.batchSize = batchSize;
            this.queryOperation = queryOperation == null ? QueryOperation.DEFAULT : queryOperation;
            this.isSingleParameter = isSingleParameter;
            this.autoSetSysTimeParam = autoSetSysTimeParam;
            this.isSelect = isSelect;
            this.isInsert = isInsert;
            insertTable = isInsert ? insertTargetTable(this.sql) : null;
            this.isProcedure = isProcedure;
            this.fragmentsContainNamedParameters = fragmentsContainNamedParameters;
            isNamedQuery = N.notEmpty(this.parsedSql.namedParameters()) || fragmentsContainNamedParameters;
            staticTimeParameters = autoSetSysTimeParam && isNamedQuery ? TimeParameters.of(this.parsedSql.namedParameters()) : null;

            if (fragmentsContainNamedParameters && (this.parsedSql.parameterCount() > 0 && N.isEmpty(this.parsedSql.namedParameters()))) {
                throw new IllegalArgumentException("'fragmentsContainNamedParameters' is true, but the resolved SQL uses positional parameters");
            }
        }
    }
}
