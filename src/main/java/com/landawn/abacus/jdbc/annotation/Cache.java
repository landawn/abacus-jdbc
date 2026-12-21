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
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.Jdbc.DaoCache;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Configures the shared DAO cache used by methods with {@link CacheResult} enabled.
 * This annotation is typically used for DAOs that interact with static or rarely-changing tables,
 * where caching can significantly improve performance by reducing database queries.
 *
 * <p><strong>Note:</strong> This feature is marked as {@code @Beta} and may change in future versions.</p>
 *
 * <p>Implementing cache at the Data Access Layer (DAL) can lead to data consistency issues if not
 * managed properly. Consider whether caching should be implemented at a higher layer instead.</p>
 *
 * <p><strong>What {@code @Cache} does:</strong> {@code @Cache} is a type-level annotation that only
 * configures the cache pool (capacity, eviction sweep interval, and implementation) shared by the DAO.
 * It does not, by itself, cache any method result; methods must opt in to caching via
 * {@link CacheResult @CacheResult}, and cached entries are invalidated/refreshed via
 * {@link RefreshCache @RefreshCache}.</p>
 *
 * <p><strong>Restriction:</strong> {@code @Cache}, {@code @CacheResult}, and {@code @RefreshCache}
 * (whether declared at the type or method level) are only honored on cacheable DAOs &mdash; that is,
 * {@code NonUpdateDao} or {@code ReadOnlyDao} subtypes (and their {@code Unchecked} variants). Declaring
 * {@code @Cache}, or a type-level {@code @CacheResult}/{@code @RefreshCache}, on a DAO that supports
 * update/delete operations, or enabling a method-level one there, fails with
 * {@code UnsupportedOperationException} at DAO initialization time.</p>
 *
 * <p>The configured {@link #capacity()} and {@link #evictDelayMillis()} must both be non-negative;
 * invalid values fail DAO initialization with {@code UnsupportedOperationException}.</p>
 *
 * <p>{@code @Cache} is optional: a cacheable DAO without it that enables {@link CacheResult @CacheResult}
 * gets a {@link Jdbc.DefaultDaoCache} with the default capacity and eviction interval. Only one
 * {@code @Cache} applies to a DAO: the one declared on the DAO interface itself or, when it has none,
 * the first one found while traversing its super-interfaces (annotations on multiple interfaces are not
 * merged, matching {@link DaoConfig}). A cache supplied
 * through {@link JdbcUtil.DaoCreationOptions} ({@code cache}) is used instead of one configured here:
 * {@link #capacity()}, {@link #evictDelayMillis()} and {@link #impl()} are then ignored, although
 * negative values still fail DAO initialization.</p>
 *
 * <p>When applied to such a DAO interface, methods annotated with {@link CacheResult} (whose
 * {@code enabled} attribute defaults to {@code true}) or eligible methods when {@code @CacheResult} is
 * applied at the type level (unless opted out with {@code @CacheResult(enabled = false)}) will have their
 * results cached according to the specified configuration. The cache key is automatically derived from the
 * fully-qualified method name, the DAO's table name, the identity of the DAO proxy and of the
 * {@code DataSource} returned for that invocation, and the serialized method arguments.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @Cache(capacity = 1000, evictDelayMillis = 60000) // Run eviction sweep every 60 seconds
 * public interface CountryDao extends NonUpdateCrudDao<Country, String, CountryDao> {
 *     // Results will be cached when annotated with @CacheResult
 *     @CacheResult
 *     @Query("SELECT * FROM countries WHERE continent = :continent")
 *     List<Country> findByContinent(@Bind("continent") String continent) throws SQLException;
 * }
 *
 * // Using custom cache implementation
 * @Cache(capacity = 500, evictDelayMillis = 30000, impl = MyCustomDaoCache.class)
 * @CacheResult
 * public interface ConfigDao extends ReadOnlyDao<Config, ConfigDao> {
 *     // Query results cached with custom implementation
 * }
 * }</pre>
 *
 * @see CacheResult
 * @see RefreshCache
 * @see DaoCache
 */
@Documented
@Beta
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Cache {

    /**
     * Specifies the maximum number of entries the cache can hold.
     * When the cache is at capacity, the underlying pool's eviction policy determines
     * which entries are removed to make room for new ones (the default
     * {@link Jdbc.DefaultDaoCache} relies on the {@code KeyedObjectPool}'s default policy
     * combined with TTL/idle-time-based eviction; see {@link CacheResult#maxLiveTimeMillis()} and
     * {@link CacheResult#maxIdleTimeMillis()}).
     *
     * <p>The default value is {@link JdbcUtil#DEFAULT_CACHE_CAPACITY} (1000 entries), which is
     * typically suitable for most use cases. For DAOs handling large amounts
     * of frequently accessed data, consider increasing this value. With the default
     * {@link Jdbc.DefaultDaoCache}, a capacity of {@code 0} passes DAO initialization but stores no
     * entries, so every call executes its query.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Cache(capacity = 5000) // Large cache for frequently accessed data
     * public interface ProductDao extends NonUpdateCrudDao<Product, Long, ProductDao> {
     *     // Methods here
     * }
     * }</pre>
     *
     * @return the maximum number of cache entries
     */
    int capacity() default JdbcUtil.DEFAULT_CACHE_CAPACITY;

    /**
     * Specifies the interval (in milliseconds) at which the background eviction scheduler
     * runs to remove expired entries from the cache. This is <em>not</em> the per-entry
     * time-to-live; entry expiration is controlled by {@link CacheResult#maxLiveTimeMillis()} and
     * {@link CacheResult#maxIdleTimeMillis()} when the {@link CacheResult} annotation is used on
     * individual methods.
     *
     * <p>The default value is {@link JdbcUtil#DEFAULT_CACHE_EVICT_DELAY} (3 seconds).
     * Smaller values cause more frequent sweeps (lower memory footprint, higher CPU cost);
     * larger values reduce sweep overhead at the cost of holding expired entries longer.
     * With the default {@link Jdbc.DefaultDaoCache}, {@code 0} disables the background sweep entirely:
     * an expired entry is still never returned (it is discarded when it is next looked up), but it can
     * keep occupying capacity until it is looked up or evicted to make room.</p>
     *
     * <p>Common interval values:</p>
     * <ul>
     *   <li>1 second: {@code 1000}</li>
     *   <li>3 seconds (default): {@code 3000}</li>
     *   <li>30 seconds: {@code 30000}</li>
     *   <li>1 minute: {@code 60000}</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Cache(evictDelayMillis = 60000) // Sweep expired entries every 60 seconds
     * public interface CurrencyDao extends ReadOnlyDao<Currency, CurrencyDao> {
     *     // Methods here
     * }
     * }</pre>
     *
     * @return the interval in milliseconds between eviction sweeps
     */
    long evictDelayMillis() default JdbcUtil.DEFAULT_CACHE_EVICT_DELAY;

    /**
     * Specifies the implementation class for the DAO cache.
     * The implementation must implement {@link DaoCache} and declare a constructor that accepts
     * two parameters: {@code (int capacity, long evictDelay)}. The DAO proxy resolves that exact
     * constructor signature when it creates the cache; a class that does not declare it fails DAO
     * initialization with {@code IllegalArgumentException} (unlike the {@link #capacity()}/
     * {@link #evictDelayMillis()} range violations, which fail with
     * {@code UnsupportedOperationException}). A constructor that itself throws, or that cannot be
     * invoked reflectively, propagates the corresponding runtime exception.
     *
     * <p>By default, {@link Jdbc.DefaultDaoCache} is used, which is backed by a
     * keyed object pool with TTL and idle-time-based eviction. You can provide
     * a custom implementation for specialized caching requirements. If the implementation also
     * implements {@link AutoCloseable}, an instance created for a DAO proxy is closed when that proxy
     * is discarded because another thread registered an equivalent proxy first, or once the proxy,
     * evicted from the bounded DAO proxy pool, has become unreachable. A cache supplied through
     * {@link JdbcUtil.DaoCreationOptions} is not closed by the DAO proxy; its owner closes it.</p>
     *
     * <p>Example custom cache implementation:</p>
     * <pre>{@code
     * public class MyCustomDaoCache implements Jdbc.DaoCache, AutoCloseable {
     *     // Jdbc.DefaultDaoCache is final, so compose one instead of extending it.
     *     private final Jdbc.DefaultDaoCache delegate;
     *
     *     public MyCustomDaoCache(int capacity, long evictDelay) {
     *         this.delegate = new Jdbc.DefaultDaoCache(capacity, evictDelay);
     *     }
     *
     *     @Override
     *     public Object get(String defaultCacheKey, Object daoProxy, Object[] args,
     *             Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         // Custom cache retrieval logic
     *         return delegate.get(defaultCacheKey, daoProxy, args, methodSignature);
     *     }
     *
     *     @Override
     *     public boolean put(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
     *             Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         return delegate.put(defaultCacheKey, result, daoProxy, args, methodSignature);
     *     }
     *
     *     @Override
     *     public boolean put(String defaultCacheKey, Object result, long liveTime, long maxIdleTime,
     *             Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         return delegate.put(defaultCacheKey, result, liveTime, maxIdleTime, daoProxy, args, methodSignature);
     *     }
     *
     *     @Override
     *     public void update(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
     *             Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         // Invalidation hook: called after write operations (see @RefreshCache).
     *         delegate.update(defaultCacheKey, result, daoProxy, args, methodSignature);
     *     }
     *
     *     @Override
     *     public void clear() {
     *         delegate.clear();
     *     }
     *
     *     @Override
     *     public void close() {
     *         // Releases the delegate's eviction task and JVM shutdown hook.
     *         delegate.close();
     *     }
     * }
     *
     * // Usage
     * @Cache(impl = MyCustomDaoCache.class)
     * public interface UserDao extends NonUpdateCrudDao<User, Long, UserDao> {
     *     // Methods here
     * }
     * }</pre>
     *
     * @return the cache implementation class; defaults to {@link Jdbc.DefaultDaoCache}
     */
    Class<? extends DaoCache> impl() default Jdbc.DefaultDaoCache.class;
}
