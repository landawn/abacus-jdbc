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

/**
 * Triggers invalidation of the DAO's result cache after the annotated method completes. Use it on
 * write-side operations (on a cacheable DAO these are the built-in insert/save methods and custom
 * {@code INSERT} queries) so that subsequent read-side calls marked with {@link CacheResult}
 * re-issue the SQL instead of returning stale results.
 *
 * <p>After a matching method finishes, including when it throws, the proxy calls the
 * {@code Jdbc.DaoCache.update(...)} invalidation hook. A refresh takes precedence over a matching
 * {@link CacheResult} policy so that a cached result cannot skip the method. Each distinct cache in
 * the active thread scopes and the DAO cache receives one update per invalidation. Built-in caches
 * invalidate entries for the DAO's own table, regardless of the table a custom query writes to, and
 * clear all their entries when the invalidation key has no table name.
 * The built-in join delete helpers also invalidate scoped entries for the referenced table and
 * known junction tables, as described by {@link com.landawn.abacus.jdbc.JdbcUtil#openDaoCacheScope()}.
 * A custom cache controls its own invalidation policy. If an immediate invalidation fails and the caller cannot
 * receive the method's result, the proxy closes a live result under the same rules as {@link Handler#impl()}.
 * A method-level {@code @RefreshCache(enabled = false)} overrides a type-level policy for the DAO cache.
 * Writes still invalidate active thread scopes independently of this annotation.</p>
 *
 * <p>Inside a transaction on the DAO's data source, the proxy registers invalidation after
 * commit or a failed commit of uncertain outcome. The built-in caches coalesce these requests
 * once per transaction and table. A built-in or {@code @Query} write that joins a transaction
 * owned by {@code JdbcUtil} waits until commit to invalidate. This includes methods with
 * {@code REQUIRED}, {@code SUPPORTS} or {@code MANDATORY} propagation. If a custom cache's
 * {@code update} then throws a {@code RuntimeException}, the proxy logs it. An {@code Error}
 * propagates from the commit.</p>
 *
 * <p>A {@link Transactional @Transactional} method using {@code REQUIRES_NEW} or
 * {@code NOT_SUPPORTED} runs independently of the enclosing transaction and invalidates immediately
 * upon completion. A {@code NEVER} method rejects an existing transaction before executing the write.
 * None of these policies registers a post-commit invalidation on the enclosing transaction.</p>
 *
 * <p>Other writes inside a transaction invalidate immediately and register invalidation after
 * commit. These include writes in Spring-managed transactions and application {@code default}
 * methods that can also commit independent work. The proxy registers the callback even if
 * immediate invalidation fails because the caller can catch the failure and commit the write.
 * Spring synchronization reports completion of the innermost transaction only. See {@link CacheResult}
 * for how pending writes affect reads.</p>
 *
 * <p>Database work in Spring's {@code afterCommit} and {@code afterCompletion} callbacks must use an independent
 * transaction, such as Spring's {@code PROPAGATION_REQUIRES_NEW} or DAO {@code REQUIRES_NEW}. Statement execution does not
 * enforce this requirement. Cache invalidation cannot guarantee consistency for writes on the completing transaction:
 * its original outcome does not cover the additional work, and another thread can cache old rows before that work commits
 * during cleanup. See {@link CacheResult} and {@link com.landawn.abacus.jdbc.JdbcUtil} for details and Spring's guidance.</p>
 *
 * <p><b>Filter semantics (type-level only):</b> each {@link #filter()} entry matches when the
 * method name starts with that entry (case-insensitive), or when the entry matches the full method name
 * as a regular expression. The filter is ignored entirely for method-level usage. The default value
 * already covers the common write-method names emitted by the Abacus DAO base interfaces. Type-level
 * {@code @RefreshCache} skips custom read-only {@link Query @Query} methods and built-in
 * {@code CrudReadOps}/{@code UncheckedCrudReadOps} {@code refresh}/{@code batchRefresh} methods even when their names match
 * the filter (for example {@code executeLookup}, {@code updateCount}, or {@code batchRefresh}). When several
 * interfaces of the DAO (the DAO interface itself first, then its super-interfaces) declare a type-level
 * {@code @RefreshCache}, a method uses the first one whose filter matches its name, as for
 * {@link CacheResult @CacheResult} and {@link PerfLog @PerfLog}; if that one is disabled, the method does not
 * invalidate the cache.</p>
 *
 * <p><strong>Note:</strong> Marked {@link Beta} along with {@link Cache}, {@link CacheResult}, and
 * {@link CacheSerialization}.</p>
 *
 * <p><strong>Init-time validation:</strong> if cache invalidation is enabled for at least one
 * eligible DAO method, caching must also be enabled for at least one eligible method through
 * {@link CacheResult @CacheResult}; otherwise DAO initialization fails with
 * {@code UnsupportedOperationException}. Disabled annotations, type-level filters matching no
 * methods, and {@link NonDBOperation} methods do not satisfy that requirement.</p>
 *
 * <p>Note: caching (and therefore cache invalidation) is only honored on cacheable DAOs
 * ({@code NonUpdateDao} or {@code ReadOnlyDao} subtypes and their {@code Unchecked} variants), whose only write operations are the built-in
 * insert/save methods and custom {@code INSERT} queries — a custom {@code UPDATE}/{@code DELETE}
 * {@code @Query} fails DAO initialization on such DAOs.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @Cache(capacity = 1000)
 * @RefreshCache                                   // type-level: defaults cover insert/save/...
 * public interface ProductDao extends NonUpdateCrudDao<Product, Long, ProductDao> {
 *
 *     @CacheResult(maxLiveTimeMillis = 600_000)
 *     @Query("SELECT * FROM product WHERE id = :id")
 *     Product findById(@Bind("id") Long id) throws SQLException;
 *
 *     @Query("INSERT INTO product (name, price) VALUES (:name, :price)")
 *     void addProduct(@Bind("name") String name, @Bind("price") BigDecimal price) throws SQLException;
 *     // ← falls under the type-level filter; cache is invalidated after each call.
 *
 *     // High-frequency insert that is intentionally exempt from cache invalidation.
 *     @RefreshCache(enabled = false)
 *     @Query("INSERT INTO product_view_log (product_id) VALUES (:id)")
 *     void addProductViewLog(@Bind("id") Long id) throws SQLException;
 * }
 * }</pre>
 *
 * @see Cache
 * @see CacheResult
 * @see CacheSerialization
 */
@Documented
@Beta
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.TYPE })
public @interface RefreshCache {

    /**
     * Specifies whether cache refresh is enabled for the annotated element.
     *
     * <p>At the method level, {@code enabled = false} opts that single method back out of the
     * cache-invalidation set declared by a type-level {@code @RefreshCache} (and its {@link #filter()}).</p>
     *
     * <p>This is useful for:</p>
     * <ul>
     *   <li>Excluding specific methods from triggering cache refresh</li>
     *   <li>Operations that don't affect cached query results (e.g., audit logging)</li>
     *   <li>High-frequency updates where immediate consistency isn't required</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @RefreshCache
     * public interface UserDao extends NonUpdateCrudDao<User, Long, UserDao> {
     *     @CacheResult   // at least one @CacheResult is required alongside @RefreshCache
     *     @Query("SELECT * FROM users WHERE id = :id")
     *     User findById(@Bind("id") Long id) throws SQLException;
     *
     *     @Query("INSERT INTO user_activity_log (user_id) VALUES (:id)")
     *     @RefreshCache(enabled = false) // Don't refresh cache for this frequent insert
     *     void addActivity(@Bind("id") long id) throws SQLException;
     *
     *     @Query("INSERT INTO users (email) VALUES (:email)")
     *     void addUser(@Bind("email") String email) throws SQLException;   // Will refresh cache
     * }
     * }</pre>
     *
     * @return {@code true} (default) to enable cache refresh, {@code false} to disable it.
     */
    boolean enabled() default true;

    /**
     * Specifies the type-level method-name filter.
     *
     * <p>Each entry matches when the method name starts with that entry (case-insensitive) or when the
     * entry matches the full method name as a regular expression. This filter is ignored for
     * method-level usage.</p>
     *
     * @return array of filter patterns for method names that should trigger cache refresh;
     *         the default targets common write methods ({@code update}, {@code delete}, {@code insert},
     *         {@code save}, {@code add}, {@code remove}, {@code upsert}, their {@code batch*} variants,
     *         and {@code execute})
     */
    String[] filter() default { "update", "delete", "insert", "save", "add", "remove", "upsert", "batchUpdate", "batchDelete", "batchInsert", "batchSave",
            "batchAdd", "batchRemove", "batchUpsert", "execute" };
}
