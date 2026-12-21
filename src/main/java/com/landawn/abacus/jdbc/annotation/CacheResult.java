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
package com.landawn.abacus.jdbc.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Caches results of eligible DAO reads. Caching is enabled by default; set {@code enabled = false} to opt out.
 * This {@link com.landawn.abacus.annotation.Beta} API can change between releases.
 *
 * <h2>Choosing which reads to cache</h2>
 * <p>Use this annotation on a method, or on a DAO interface to select methods by {@link #filter()}.
 * A method annotation replaces every type-level setting for that method, including defaults.
 * Among type-level annotations, the first matching filter wins, starting at the DAO interface and
 * continuing through its superinterfaces. A disabled annotation can therefore opt out of inherited caching.</p>
 *
 * <p>Only {@code NonUpdateDao} and {@code ReadOnlyDao} subtypes and their {@code Unchecked} variants
 * support DAO caches. Use {@link Cache} to configure the shared pool and {@link RefreshCache} to
 * invalidate reads affected by a write. Writes never use a cached result: type-level
 * {@code @CacheResult} skips write methods and built-in {@code CrudReadOps}/{@code UncheckedCrudReadOps} {@code refresh}/{@code batchRefresh},
 * whereas an explicit method-level {@code @CacheResult(enabled = true)} on a write method or on built-in
 * {@code CrudReadOps}/{@code UncheckedCrudReadOps} {@code refresh}/{@code batchRefresh} fails DAO creation with {@link UnsupportedOperationException}.
 * For a custom {@link Query}, the execution operation determines whether the method writes. A SELECT
 * named {@code executeLookup} or {@code updateCount} can still be cached. An enabled {@link RefreshCache}
 * takes precedence when both policies match a method. The method executes on every call and its result
 * is neither read from nor written to a cache.</p>
 *
 * <p>An eligible result is reused until expiration or invalidation. A {@code null} result is never
 * stored. To cache an empty result, return a non-null empty optional or collection. Choose a
 * {@link #serialization()} strategy appropriate to the result's mutability. The default shares the
 * same instance with every caller.</p>
 *
 * <p>A multi-batch {@code batchGet} may need the original mapped IDs and JDBC handles to match rows and
 * release discarded duplicates. During capture, reads on that DAO and delegated reads targeting or
 * returning the same entity class bypass both caches. This includes rows declared through a supertype,
 * an optional, map keys or values, either element of a {@code Tuple2} or nested procedure result sets.
 * For {@code Object} results the DAO checks the values for matching rows. The completed
 * {@code batchGet} result follows its own cache policy.</p>
 *
 * <p>Built-in reads that request join entities bypass both caches, including the nested lookup of
 * the parent. The helper populates the parent in place, and a write to a related table can change
 * the assembled result without changing the parent row. Passing {@code false} or an empty collection
 * of join classes keeps ordinary caching available. The same rules apply to default methods that
 * override these helpers. A redeclaration with an explicit {@code @Query} uses its own query and
 * cache policy. Explicitly loading associations into a caller-supplied entity still modifies that
 * instance, including any copies of the reference held in a cache.</p>
 *
 * <p>A separate application method that delegates to a join helper keeps its own cache policy.
 * The helper protects the parent lookup even when entered through {@code Interface.super}, but
 * caching the wrapper's return value can keep an outdated association after a child changes.
 * Exclude such wrappers from result caching. With a thread-local cache scope, also choose a
 * method name outside the query prefixes listed below.</p>
 *
 * <h2>Cache keys</h2>
 * <p>A key identifies the method and overload, table, DAO proxy, and {@code DataSource} selected for
 * this invocation, including a source selected by an overriding {@code dataSource()} method.
 * The serialized arguments distinguish different JDBC conversions for DAO-generated conditions.
 * For example, binding an enum by name and by ordinal can select different rows. Default serializers
 * distinguish enum constants with identical labels and retain JDBC timestamp nanoseconds.
 * Kryo also records the JDBC conversion when a typed predicate is nested in a container or bean.
 * Opaque typed values, JDBC handles and binary or character streams supplied directly or in a predicate
 * bypass caching. The default key serializers also skip streams and JDBC handles nested in parameter containers.
 * Building the key must leave those streams unread for JDBC.</p>
 *
 * <p>A bean property can supply a JDBC value even when its serialized representation omits it.
 * The default Kryo field serializer therefore skips caching application arguments with transient
 * fields, including classes registered by type or numeric ID alone. If the key parser cannot inspect
 * Kryo's class registrations, complex argument graphs bypass caching. An explicitly supplied
 * serializer remains responsible for representing every bound value.
 * The JSON path skips beans with transient, ignored, input-only or specially formatted properties
 * that may lose information. An intentional cache bypass does not log a serialization error.</p>
 *
 * <p>Without Kryo, the key records runtime types and temporal precision in arguments and their array,
 * collection, map and ID components. Thus {@code 2} and {@code 2L} remain distinct even though both
 * serialize as the same JSON number. Keys also distinguish an empty {@code Nullable} from a present
 * {@code null}, including inside nested optionals. The JSON path skips unsupported temporal values, excessively deep
 * or large containers, and bean arguments whose complex or temporal properties may lose information.
 * It also skips conditions binding a collection, map or entity ID as a single operand because rendering
 * and binding can encounter the elements in different orders. Condition-owned {@code IN} and {@code NOT IN}
 * lists and tuple rows of scalar operands remain eligible. Conditions with non-finite floating-point
 * operands are skipped. Other exclusions include application-defined conditions and raw subqueries with bound parameters. A raw
 * subquery renders only the SQL template, so distinct bindings can produce identical text.
 * Kryo key serialization limits nesting to 64 levels so recursive containers cannot exhaust the stack
 * through repeated serialization. When a serializer reports a failure, the proxy logs a warning and
 * executes the method without caching.</p>
 *
 * <h2>Transactions and invalidation</h2>
 * <p>Inside a transaction on the DAO's data source, reads bypass both the DAO and thread-local caches.
 * This includes read-only transactions and Spring transactions that own the JDBC connection. A write
 * with {@link RefreshCache} invalidates affected results after commit, including an uncertain commit
 * that failed. It also invalidates immediately unless it joins a {@code JdbcUtil} transaction of its own.
 * See {@link RefreshCache} for the timing rules. A read that overlaps invalidation of its table,
 * including invalidation by a nested write, cannot populate the cache.</p>
 *
 * <p>Run database work in Spring's {@code afterCommit} and {@code afterCompletion} callbacks in an
 * independent transaction. Use Spring's {@code PROPAGATION_REQUIRES_NEW} or DAO {@code REQUIRES_NEW}.
 * See {@link JdbcUtil} for Spring's guidance. A callback write on the completing transaction can commit
 * during cleanup after another thread has cached older rows. Statement execution permits these writes,
 * but even a transaction tracker cannot guarantee cache consistency for them.</p>
 *
 * <h3>Spring transaction tracking</h3>
 * <p>While a Spring transaction that wrote a table is pending, outside reads of that table bypass
 * the caches when the connection holder records transaction completion. Distinct holders are
 * tracked independently even if their {@code equals} methods say they are equal. This includes
 * {@code DataSourceTransactionManager} and {@code JdbcTransactionManager}, even while Spring runs
 * another transaction's synchronizations. A holder flag alone cannot detect failed cleanup. For
 * example, a failed commit can leave pending work on a pre-bound connection with auto-commit disabled,
 * even after Spring clears the holder.</p>
 *
 * <p>For explicit completion reports, register {@link com.landawn.abacus.jdbc.SpringTransactionTracker}
 * first with every manager on the data source, following its registration requirements. This works for
 * JDBC and JPA managers that expose their JDBC connection holder. A failed or unreported completion
 * keeps the affected caches disabled across threads until a clean completion report or explicit
 * transaction-specific {@link com.landawn.abacus.jdbc.SpringTransactionTracker#confirmSettled(long)}
 * confirmation. Holder flags, entity-manager closure and garbage collection cannot establish that the
 * pending work will never commit.</p>
 *
 * <p>A successful rollback report following a failed commit releases the block automatically.
 * {@code JdbcTransactionManager} rolls back failed commits that it translates, such as a deadlock or
 * serialization failure. Managers configured with {@code setRollbackOnCommitFailure(true)} also roll
 * back. By default {@code DataSourceTransactionManager} reports an unknown outcome for a failed commit.</p>
 *
 * <p>Tracking starts at the first cache-affecting write. Records retain no database resources. Monitor
 * {@link com.landawn.abacus.jdbc.SpringTransactionTracker#unresolvedTransactions()} because unresolved
 * blocks have no timeout. Each block covers the affected table names, ignoring case, across all data
 * sources in the process and any other names sharing their hashed slots. An empty table name blocks
 * every table.</p>
 *
 * <p>Without a tracker, JPA holders that record no outcome rely on the innermost Spring transaction's
 * synchronization. With synchronization disabled, both invalidations run immediately. A write to an
 * outer transaction's data source while another manager's transaction runs can therefore invalidate
 * at the inner commit or miss the second invalidation if the inner transaction rolls back. A result
 * fetched outside the transaction before the outer commit may then remain cached until expiration.</p>
 *
 * <h2>Validation at DAO creation</h2>
 * <p>An unsupported DAO rejects any type-level {@code @CacheResult}, even when disabled.
 * Enabling caching on a method of such a DAO, declaring explicit method-level
 * {@code @CacheResult(enabled = true)} on a write method or built-in {@code CrudReadOps}/{@code UncheckedCrudReadOps} {@code refresh}/{@code batchRefresh},
 * or enabling caching for a return type of {@code void}, {@code Void},
 * {@link com.landawn.abacus.jdbc.AbstractQuery}, {@code Iterator}, {@code Seq},
 * {@link java.util.stream.BaseStream} or an Abacus stream fails with {@link UnsupportedOperationException}.
 * If a broader return type or a value holder hides a live result, the caller receives that result and
 * both caches skip it. Both caches also skip input streams, readers and JDBC handles (connections,
 * statements, result sets, large objects, SQL references, arrays and SQL XML), including inside optionals
 * and procedure outputs returned alone or as the final tuple element. A live handle in a cursor
 * output or a generated {@link Query} result also excludes the entire result from caching.
 * This includes datasets, individual rows and collections of scalar, array, list or map rows,
 * with or without OUT parameters. If a generated query reads a collection, map, object array,
 * dataset or mutable holder as a single column, the caches skip the result because that value
 * may conceal a live handle. The check does not inspect application bean properties.
 * Each call receives its own result to consume, close or free. If inspection of a generated row
 * fails, the proxy releases the undelivered JDBC handles it can recover from the row, excluding
 * any handles the caller supplied as inputs.</p>
 *
 * <p>The built-in {@link com.landawn.abacus.jdbc.Jdbc.DefaultDaoCache} requires positive
 * {@link #maxLiveTimeMillis()} and {@link #maxIdleTimeMillis()}. Other implementations can accept zero.
 * All caches require non-negative time limits and {@code 0 <= minSize() <= maxSize()}. Invalid limits
 * on an effectively enabled method cause {@link UnsupportedOperationException} during DAO creation.
 * Limits on disabled methods are ignored.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends NonUpdateCrudDao<User, Long, UserDao> {
 *     // Cache individual user lookups for 30 minutes
 *     @CacheResult(enabled = true, maxLiveTimeMillis = 1800000, maxIdleTimeMillis = 600000)
 *     @Query("SELECT * FROM users WHERE id = :id")
 *     User findById(@Bind("id") Long id) throws SQLException;
 *
 *     // Cache list results with size restrictions
 *     @CacheResult(enabled = true, maxLiveTimeMillis = 300000, minSize = 1, maxSize = 100)
 *     @Query("SELECT * FROM users WHERE status = :status")
 *     List<User> findByStatus(@Bind("status") String status) throws SQLException;
 *
 *     // Use Kryo serialization for complex objects
 *     @CacheResult(enabled = true, maxLiveTimeMillis = 3600000, serialization = CacheSerialization.KRYO)
 *     @Query("SELECT * FROM user_profiles WHERE user_id = :userId")
 *     UserProfile getProfile(@Bind("userId") Long userId) throws SQLException;
 * }
 *
 * // Apply caching to all matching methods at type level
 * @CacheResult(enabled = true, maxLiveTimeMillis = 600000, filter = {"find.*", "get.*"})
 * public interface ProductDao extends NonUpdateCrudDao<Product, Long, ProductDao> {
 *     // All find* and get* methods will be cached
 * }
 * }</pre>
 *
 * <p>The default cache expires an entry when either its live time or its idle time elapses.
 * A cache created by {@link com.landawn.abacus.jdbc.Jdbc.DaoCache#createByMap()} ignores both
 * time limits. Arrange invalidation with {@link RefreshCache} when writes can change cached results.
 * The proxy checks {@link #minSize()} and {@link #maxSize()} before storing a collection,
 * object array, map or dataset in the DAO-level cache. A thread-local cache scope applies
 * its own admission rules.</p>
 *
 * <p>When DAO cache scopes are nested, the innermost active scope handles reads and each distinct
 * cache receives write invalidations. A scope opened by {@code JdbcUtil.openDaoCacheScope()}
 * takes precedence on that thread for query-named methods whose names start with any
 * of the framework's query prefixes ({@code query}, {@code list}, {@code get}, {@code batchGet},
 * {@code find}, {@code load}, {@code exist}, {@code notExist}, {@code count} — which also cover
 * names such as {@code queryFor*}, {@code findFirst*}, {@code findOnlyOne*}, {@code exists*}, and
 * {@code notExists*}) — for those methods this annotation's DAO-level cache is neither read from nor
 * written to until the scope is closed. The thread-local cache uses its own lifetime and
 * admission rules. Neither {@code enabled = false} nor this annotation's time or size limits
 * exclude a result from that cache. An enabled {@code @CacheResult} still selects how results
 * are copied, and the default {@code serialization = CacheSerialization.NONE} shares the instance.
 * Unannotated methods and methods with {@code enabled = false} use Kryo when available and JSON
 * otherwise.</p>
 *
 * @see Cache
 * @see RefreshCache
 * @see <a href="https://github.com/EsotericSoftware/kryo">Kryo Serialization</a>
 */
@Documented
@Beta
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.TYPE })
public @interface CacheResult {

    /**
     * Enables caching when set to {@code true} (the default).
     *
     * <p>The default is {@code true}, matching {@link RefreshCache#enabled()}, {@link SqlLogEnabled#value()},
     * and {@link FetchColumnByEntityClass#value()}. A bare {@code @CacheResult} or an attribute-only
     * override such as {@code @CacheResult(maxLiveTimeMillis = 60_000)} enables caching. At the method level,
     * {@code enabled = false} opts a method back out of a type-level {@code @CacheResult} declaration for the
     * DAO-level cache; it does <em>not</em> opt a query-named method out of an active thread-local
     * cache scope opened by {@code JdbcUtil.openDaoCacheScope()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @CacheResult(enabled = false)  // Temporarily disable for debugging
     * @Query("SELECT * FROM users WHERE id = :id")
     * User findById(@Bind("id") Long id) throws SQLException;
     * }</pre>
     *
     * @return {@code true} (default) to enable caching, {@code false} to disable it
     */
    boolean enabled() default true;

    /**
     * Specifies the maximum lifetime in milliseconds for a DAO cache entry.
     * The default cache expires the entry after this interval. A map-backed DAO cache ignores it.
     *
     * <p>The default is {@link JdbcUtil#DEFAULT_CACHE_LIVE_TIME} (30 minutes). The built-in
     * {@link com.landawn.abacus.jdbc.Jdbc.DefaultDaoCache} requires a positive value at DAO creation.
     * A custom cache can define its own meaning for {@code 0}.</p>
     *
     * <p>Common time duration values:</p>
     * <ul>
     *   <li>5 minutes: {@code 300000}</li>
     *   <li>30 minutes: {@code 1800000}</li>
     *   <li>1 hour: {@code 3600000}</li>
     *   <li>24 hours: {@code 86400000}</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Cache for 15 minutes
     * @CacheResult(enabled = true, maxLiveTimeMillis = 900000)
     * @Query("SELECT * FROM configurations WHERE key = :key")
     * Config getConfig(@Bind("key") String key) throws SQLException;
     * }</pre>
     *
     * @return the maximum cache entry lifetime in milliseconds; defaults to
     *         {@link JdbcUtil#DEFAULT_CACHE_LIVE_TIME} (30 minutes)
     */
    long maxLiveTimeMillis() default JdbcUtil.DEFAULT_CACHE_LIVE_TIME;

    /**
     * Specifies the maximum idle time in milliseconds for a DAO cache entry.
     * The default cache expires an entry when either this interval since its last access or
     * {@link #maxLiveTimeMillis()} since its creation elapses. A map-backed DAO cache ignores both.
     *
     * <p>The default is {@link JdbcUtil#DEFAULT_CACHE_MAX_IDLE_TIME} (3 minutes). The built-in
     * {@link com.landawn.abacus.jdbc.Jdbc.DefaultDaoCache} requires a positive value at DAO creation.
     * A custom cache can define its own meaning for {@code 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Expire if not accessed for 10 minutes
     * @CacheResult(enabled = true, maxLiveTimeMillis = 3600000, maxIdleTimeMillis = 600000)
     * @Query("SELECT * FROM user_sessions WHERE token = :token")
     * UserSession getSession(@Bind("token") String token) throws SQLException;
     * }</pre>
     *
     * @return the maximum idle time in milliseconds; defaults to
     *         {@link JdbcUtil#DEFAULT_CACHE_MAX_IDLE_TIME} (3 minutes)
     */
    long maxIdleTimeMillis() default JdbcUtil.DEFAULT_CACHE_MAX_IDLE_TIME;

    /**
     * Specifies the minimum result size for the DAO-level cache.
     * Results with fewer elements than this value will not be cached.
     * The size bound applies to {@code Collection} and object-array results (their element count),
     * {@code Map} results (their entry count) and {@code Dataset} results (their row count); any other
     * single-valued result, including a primitive array such as a {@code byte[]} column value, is cached
     * regardless of {@code minSize}.
     *
     * <p>This is useful to avoid caching overhead for very small result sets
     * that are cheap to query.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Only cache if result has at least 10 items
     * @CacheResult(enabled = true, minSize = 10)
     * @Query("SELECT * FROM products WHERE category = :category")
     * List<Product> findByCategory(@Bind("category") String category) throws SQLException;
     * }</pre>
     *
     * @return the minimum result size to cache; the default {@code 0} means no minimum
     */
    int minSize() default 0;

    /**
     * Specifies the maximum result size for the DAO-level cache.
     * Results with more elements than this value will not be cached.
     * The size bound applies to {@code Collection} and object-array results (their element count),
     * {@code Map} results (their entry count) and {@code Dataset} results (their row count); any other
     * single-valued result, including a primitive array such as a {@code byte[]} column value, is cached
     * regardless of {@code maxSize}.
     *
     * <p>This caps the number of elements per cached result. Memory usage still depends on the
     * size of the elements and the number of entries.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Don't cache if result has more than 1000 items
     * @CacheResult(enabled = true, maxSize = 1000)
     * @Query("SELECT * FROM orders WHERE date >= :startDate")
     * List<Order> findOrdersSince(@Bind("startDate") Date date) throws SQLException;
     * }</pre>
     *
     * @return the maximum result size to cache; the default {@link Integer#MAX_VALUE} means no maximum
     */
    int maxSize() default Integer.MAX_VALUE;

    /**
     * Specifies the serialization strategy for cache storage and retrieval.
     * This determines how objects are copied when stored in or retrieved from cache.
     *
     * <p>Available options:</p>
     * <ul>
     *   <li>{@link CacheSerialization#NONE} (default) - No serialization, stores direct references</li>
     *   <li>{@link CacheSerialization#KRYO} - Uses Kryo to deep-copy result graphs</li>
     *   <li>{@link CacheSerialization#JSON} - Uses JSON round trips to create copies</li>
     * </ul>
     *
     * <p>With {@link CacheSerialization#KRYO} or {@link CacheSerialization#JSON}, copying is bypassed only for values
     * on an explicit deeply-immutable allowlist: {@code null}, {@code String}, boxed primitives, exact
     * {@link java.math.BigInteger}, exact {@link java.math.BigDecimal}, {@link java.util.UUID}, {@code Enum} constants,
     * primitive optional wrappers, empty {@code Optional}/{@code Nullable} wrappers, and present-{@code null}
     * {@code Nullable} wrappers. A {@link com.landawn.abacus.jdbc.Jdbc.OutParamResult} containing only
     * these immutable values can also be shared. Its definitions and index or name keys are immutable.
     * All other values—including types implementing {@link com.landawn.abacus.util.Immutable}
     * (such as {@code ImmutableList}, {@code ImmutableEntry}, or user-defined {@code Immutable} types), which may hold
     * mutable elements or state—are copied through the selected serializer, except that {@link CacheSerialization#JSON}
     * additionally shares {@code java.time} values and top-level {@code Optional}/{@code Nullable} wrappers holding an
     * allowlisted value as-is. Selecting
     * {@link CacheSerialization#KRYO} requires an available Kryo parser whenever copying is needed; this is
     * not checked at DAO creation, so missing dependencies or parser initialization failures surface at
     * invocation time with {@code UnsupportedOperationException}, whose message quotes the failure and states
     * whether Kryo, one of its dependencies, or its initialization is at fault. Copying the supported immutable wrappers
     * also requires Kryo's Unsafe support and permission for its memory-access operations under the JVM's
     * runtime policy. See {@link CacheSerialization#KRYO} for the supported copying contracts.</p>
     *
     * <p>The default of this annotation is {@link CacheSerialization#NONE}. Unannotated methods (and
     * methods with {@code @CacheResult(enabled = false)}) used with the thread-local DAO cache select
     * Kryo when its parser is available and JSON otherwise, whereas an enabled
     * {@code @CacheResult} (whose {@code enabled} defaults to {@code true}) with the default
     * {@link CacheSerialization#NONE} also skips deep copying inside a thread-local cache scope.</p>
     *
     * <p>JSON copying preserves comparator instances for supported standard and library sorted containers
     * reached through array, collection, map and optional/nullable container paths, while copying their contents.
     * Custom concrete sorted classes reached by this comparator-preserving copy retain their constructor-created
     * comparator and state; the copied contents are checked for changes in size, comparison keys and order.
     * Plain {@code ImmutableSet}, {@code ImmutableMap} and {@code ImmutableBiMap} copies keep the source's
     * iteration order, and a {@code null} map key in such a container tree stays a {@code null} key.
     * See {@link CacheSerialization#JSON} for the container types and values that require special copying.
     * A {@code java.sql.Timestamp}, {@code Calendar} or {@code java.time} value is
     * copied exactly (nanos, zone and offset included) as the result, as an optional/nullable's value and anywhere
     * in such a container tree. A top-level collection or map whose non-public class the parser cannot construct
     * (for example that of {@code List.of(...)}) is rebuilt as the default container of its kind when the method's
     * return type accepts it, and an {@code EnumSet} or {@code EnumMap}, as the result, as an optional/nullable's
     * value or anywhere in a container, is copied as an {@code EnumSet} or {@code EnumMap} (see
     * {@link CacheSerialization#JSON}).
     * JSON does not preserve shared object identity
     * or cycles. Shared comparator state and bean-property copying retain the limitations described in
     * {@link CacheSerialization#JSON}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use Kryo for deep copying complex objects
     * @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
     * @Query("SELECT * FROM user_profiles WHERE user_id = :userId")
     * UserProfile getComplexProfile(@Bind("userId") Long userId) throws SQLException;
     *
     * // Use JSON copying for cache isolation
     * @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
     * @Query("SELECT * FROM audit_logs WHERE id = :id")
     * AuditLog getAuditLog(@Bind("id") Long id) throws SQLException;
     * }</pre>
     *
     * @return the serialization strategy
     * @see <a href="https://github.com/EsotericSoftware/kryo">Kryo Serialization</a>
     */
    CacheSerialization serialization() default CacheSerialization.NONE;

    /**
     * Whether calls made by this cached method may also use inherited type-level result caching.
     * The default preserves caching at every matching method, including forwarding overloads.
     * Set this to {@code false} to cache the outer result without also retaining copies at each
     * nested forwarding method, for example:
     *
     * <pre>{@code
     * @CacheResult(enabled = true, serialization = CacheSerialization.JSON, cacheNestedResults = false)
     * public interface UserDao extends ReadOnlyCrudDao<User, Long, UserDao> {
     * }
     * }</pre>
     *
     * <p>Suppression lasts only while the method body executes on the current thread and also applies
     * to calls to other DAO proxies. Explicit method-level {@code @CacheResult} annotations remain
     * effective for the annotated method itself; they do not lift an outer method's suppression of
     * inherited caching on further nested calls. {@code @RefreshCache} invalidation, {@code @Handler}
     * invocation and local thread caches are unaffected. Calls on another thread have their own scope.
     * A custom cache receives no result lookup or insertion for suppressed inherited methods.</p>
     *
     * @return {@code true} to preserve nested type-level result caching; {@code false} to suppress it
     */
    boolean cacheNestedResults() default true;

    /**
     * Specifies filter patterns for methods when the annotation is applied at the type level.
     * Only methods whose names match at least one of these patterns will be cached.
     *
     * <p>Each entry matches when the method name starts with that entry (case-insensitive), or when the
     * entry matches the full method name as a regular expression. Multiple patterns are combined with OR logic.</p>
     *
     * <p>This filter is ignored when the annotation is applied at the method level.</p>
     *
     * <p>When the annotation is applied at the type level, methods whose names contain
     * {@code "page"} or {@code "paginate"} (case-insensitive) are always skipped from caching,
     * regardless of this filter.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @CacheResult(enabled = true,
     *              maxLiveTimeMillis = 600000,
     *              filter = {"find.*", "get.*", "load.*", "fetch.*"})
     * public interface UserDao extends NonUpdateCrudDao<User, Long, UserDao> {
     *     // Matched by the filter - results are cached:
     *     @Query("SELECT * FROM users WHERE status = :status")
     *     List<User> findByStatus(@Bind("status") String status) throws SQLException;
     *
     *     @Query("SELECT * FROM users WHERE email = :email")
     *     User getByEmail(@Bind("email") String email) throws SQLException;
     * }
     *
     * // Inherited built-in reads also match the filter and are cached, for example:
     * //     User user = userDao.getOrNull(userId);                 // matches "get.*"
     * //     com.landawn.abacus.util.u.Optional<User> first = userDao.findFirst(cond); // matches "find.*"
     * }</pre>
     *
     * @return array of method name patterns to cache; the default targets common read methods:
     *         {@code query}, {@code list}, {@code get}, {@code batchGet}, {@code find}, {@code exists},
     *         {@code notExists}, and {@code count}
     */
    String[] filter() default { "query", "list", "get", "batchGet", "find", "exists", "notExists", "count" };
}
