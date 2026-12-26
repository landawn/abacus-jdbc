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
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.jdbc.EmptyHandler;
import com.landawn.abacus.jdbc.Jdbc;

/**
 * Defines an interceptor handler for DAO methods or entire DAO interfaces.
 * Handlers run around DAO method invocations, for cross-cutting concerns like logging,
 * performance monitoring, security checks, or inspection/mutation of mutable result objects.
 *
 * <p><strong>Note:</strong> This feature is marked as {@code @Beta} and may change in future versions.</p>
 *
 * <p>Handlers can be applied at two levels:</p>
 * <ul>
 *   <li><strong>Method level:</strong> Applies only to the specific annotated method, in addition to any
 *       matching type-level handlers</li>
 *   <li><strong>Type level:</strong> Applies to all methods in the DAO interface (with filtering options)</li>
 * </ul>
 *
 * <p>This annotation is {@link java.lang.annotation.Repeatable @Repeatable}: multiple {@code @Handler}
 * declarations may be placed on the same method or type, in which case they are collected into a
 * {@link Handlers} container. The proxy calls {@code beforeInvoke()} in declaration order
 * and {@code afterInvoke()} in reverse order. Type-level and method-level handlers are combined, not
 * replaced: the matching type-level handlers (those of the super-interfaces first) run outside the
 * method-level ones (see {@link Handlers}).</p>
 *
 * <p>When creating a proxy, the framework resolves handlers on the thread calling
 * {@link com.landawn.abacus.jdbc.JdbcUtil#createDao(Class, javax.sql.DataSource) createDao}.
 * The proxy retains its handlers across calls, including calls from other threads. A handler that
 * needs request-specific state should look it up during invocation.</p>
 *
 * <p>Handlers wrap the whole proxied invocation: the result-cache lookup, any
 * {@link Transactional @Transactional} transaction and the SQL/performance-logging scopes run inside
 * them. Handlers therefore also run when a result is served from a cache, and {@code afterInvoke()}
 * runs after a transaction owned by the invocation has been committed or rolled back. Methods
 * annotated with {@link NonDBOperation @NonDBOperation} are never intercepted.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Custom handler implementation, typed for DaoBase<?, ?> so that it can be applied to any DAO
 * public class LoggingHandler implements Jdbc.Handler<DaoBase<?, ?>> {
 *     @Override
 *     public void beforeInvoke(DaoBase<?, ?> proxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
 *         logger.info("Calling method: {}", methodSignature._1.getName());
 *     }
 *
 *     @Override
 *     public void afterInvoke(Object result, DaoBase<?, ?> proxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
 *         logger.info("Method completed: {}", methodSignature._1.getName());
 *     }
 * }
 *
 * // Apply handler to entire DAO
 * @Handler(impl = LoggingHandler.class)
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *     // LoggingHandler intercepts the DAO's database operations
 * }
 *
 * // Apply handler to specific method
 * public interface OrderDao extends CrudDao<Order, Long, OrderDao> {
 *     @Handler(impl = PerformanceHandler.class)
 *     @Query("SELECT * FROM orders WHERE total > :amount")
 *     List<Order> findLargeOrders(@Bind("amount") BigDecimal amount) throws SQLException;
 * }
 *
 * // Multiple handlers with filtering
 * @Handler(impl = LoggingHandler.class, filter = {"find.*", "query.*"})
 * @Handler(impl = MetricsHandler.class, filter = {"get.*", "find.*"})
 * public interface ProductDao extends CrudDao<Product, Long, ProductDao> {
 *     // Methods matching filters will be intercepted
 * }
 * }</pre>
 *
 * @see Handlers
 * @see Jdbc.Handler
 * @see NonDBOperation
 */
@Documented
@Beta
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.TYPE })
@Repeatable(Handlers.class)
public @interface Handler {

    /**
     * Specifies the name of an existing handler instance, for example one created with custom
     * configuration or dependencies and referenced from multiple DAO interfaces or methods.
     * When non-empty, the qualifier takes precedence over {@link #impl()}.
     *
     * <p>The name is resolved at DAO initialization time, in this order:</p>
     * <ol>
     *   <li>a {@code static final} {@link Jdbc.Handler} field of that name declared in the DAO interface, one of its
     *       super-interfaces, or their directly nested classes;</li>
     *   <li>a handler registered under that qualifier with {@code Jdbc.HandlerFactory};</li>
     *   <li>when Spring is available, a {@code Jdbc.Handler} Spring bean of that name.</li>
     * </ol>
     * <p>If none is found, DAO initialization fails with {@code IllegalArgumentException}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Register handler instances at startup (e.g., Jdbc.HandlerFactory.register("auditHandler", new AuditHandler(...)))
     * @Handler(qualifier = "auditHandler")
     * public interface ConfigDao extends CrudDao<Config, Long, ConfigDao> {
     *     // The handler registered under "auditHandler" will be applied
     * }
     * }</pre>
     *
     * <p>For a selected field, DAO initialization checks both the field's declared handler type and
     * the implementation's handler type. For example, a field declared as {@code Jdbc.Handler<UserDao>}
     * requires a proxy implementing {@code UserDao}, even if a factory created the handler and its
     * runtime class no longer identifies {@code UserDao}. An incompatible type causes
     * {@code IllegalArgumentException} before the DAO can execute a statement.</p>
     *
     * <p>Those {@link Jdbc.Handler}-typed fields are collected whether or not any qualifier references
     * them, and each must be non-null and {@code static final} (automatic for an interface field, but not for one
     * declared in a nested class) with a name unique across the DAO, its super-interfaces and their
     * directly nested classes. Violating any of these rules fails DAO initialization with
     * {@code IllegalArgumentException}.</p>
     *
     * @return the handler qualifier name; empty (default) means resolve a handler by {@link #impl()} instead
     */
    String qualifier() default "";

    /**
     * Specifies the handler implementation class.
     * The class must implement {@link Jdbc.Handler} for a type that accepts the DAO proxy.
     * When the handler class exposes a concrete proxy type, initialization rejects an incompatible
     * DAO with {@link IllegalArgumentException}. If neither the implementation nor a selected
     * field exposes the proxy type, an incompatible callback can still fail at invocation time. Use a common
     * supertype such as {@code DaoBase<?, ?>} or {@code Object} for a handler shared by multiple DAO types.
     *
     * <p>The class is resolved through {@code Jdbc.HandlerFactory.getOrCreate(Class)} at DAO initialization time, which
     * checks its registry and, when Spring is available, the Spring application context (by handler class and
     * canonical class name) before instantiating via the no-argument constructor. Registered or framework-created
     * instances are shared by declarations referencing the same class, while Spring-resolved beans retain their
     * configured Spring scope (for example, prototype beans are not shared). If no instance is already registered
     * or provided by Spring, the class must be concrete and have a usable no-argument constructor; invalid
     * construction requirements fail with {@code IllegalArgumentException}, while constructor or reflective-access
     * failures can propagate other runtime exceptions.</p>
     *
     * <p>The handler lifecycle methods are called in this order:</p>
     * <ol>
     *   <li>{@code beforeInvoke()} - Before the actual method invocation</li>
     *   <li>Actual DAO method execution</li>
     *   <li>{@code afterInvoke()} runs for each handler whose {@code beforeInvoke()} completed normally,
     *       even when a later handler prevents the method from running. Its result argument is
     *       {@code null} if the invocation failed, was skipped, returned {@code null} or returned
     *       {@code void}. The callback can inspect the result but cannot replace its reference.</li>
     * </ol>
     * <p>When the invocation or a {@code beforeInvoke()} call fails, that failure remains primary
     * while distinct {@code afterInvoke()} failures are attached as suppressed exceptions, unless an
     * {@code afterInvoke()} throws a {@code VirtualMachineError}, which propagates with the primary failure
     * suppressed. Rethrowing that same primary failure from a handler does not add it to a suppression chain.</p>
     *
     * <p>If an {@code afterInvoke()} failure prevents the caller from receiving a JDBC query, an
     * {@code AutoCloseable} lazy result (a JDK or Abacus stream, {@code Seq} or iterator), or a live JDBC
     * result handle ({@link java.sql.ResultSet}, {@link java.sql.Blob}, {@link java.sql.Clob},
     * {@link java.sql.Array}, or {@link java.sql.SQLXML} &mdash; freed via {@code free()} where applicable),
     * whether returned directly, inside {@code Optional}/{@code Nullable} wrappers, inside generated query rows
     * ({@code Dataset}, {@code Collection}, {@code Map}, {@code Object[]}), or inside
     * {@link com.landawn.abacus.jdbc.Jdbc.OutParamResult} procedure outputs (standalone or as the last tuple
     * element), the proxy releases that result. The proxy captures DAO-created handles before calling
     * {@code afterInvoke()} so handler mutations cannot leak them or release handler-supplied replacements.
     * This includes built-in non-null scalar reads with an owned mapper and JDBC handles mapped into
     * batch lookup or refresh rows whose delivery a handler prevents. Custom mappers retain handles they lend.
     * Any resource or handle supplied as a query-bound input argument (including inside bean or map arguments)
     * remains under the caller's control.</p>
     *
     * <p>Example handler implementation:</p>
     * <pre>{@code
     * public class SecurityHandler implements Jdbc.Handler<UserDao> {
     *     @Override
     *     public void beforeInvoke(UserDao proxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         // Check user permissions
     *         if (!hasPermission(methodSignature._1)) {
     *             throw new SecurityException("Access denied");
     *         }
     *     }
     *
     *     @Override
     *     public void afterInvoke(Object result, UserDao proxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
     *         // Can filter or log results
     *         filterSensitiveData(result);
     *     }
     * }
     * }</pre>
     *
     * @return the handler class, defaults to {@link EmptyHandler} (no-op)
     */
    Class<? extends Jdbc.Handler<?>> impl() default EmptyHandler.class;

    /**
     * Specifies filter patterns for methods when the annotation is applied at the type level.
     * Only methods whose names match at least one of these patterns will be intercepted by this handler.
     *
     * <p>Each entry matches when the method name starts with that entry (case-insensitive) or when the
     * entry matches the full method name as a (case-sensitive) regular expression. This filter is ignored for
     * method-level usage.</p>
     *
     * <p>Entries are tested in order. Empty entries are ignored, and a filter left without an entry matches no method.
     * An entry that is not a valid regular expression still matches as a prefix; DAO initialization fails with
     * {@link java.util.regex.PatternSyntaxException} only if a method name has to be matched against it as an
     * expression (no earlier entry matched the name, and the name does not start with the entry).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Handler(impl = ReadOnlyHandler.class, filter = {"find.*", "get.*", "query.*"})
     * @Handler(impl = AuditHandler.class, filter = {"save.*", "update.*", "delete.*"})
     * public interface UserDao extends CrudDao<User, Long, UserDao> {
     *     // Read methods will use ReadOnlyHandler
     *     // Write methods will use AuditHandler
     * }
     * }</pre>
     *
     * @return array of filter patterns (default matches all methods)
     */
    String[] filter() default { ".*" };

    /**
     * Specifies whether this handler should only be applied to external invocations of the DAO.
     * When {@code true}, the handler will not be triggered for internal method calls within the DAO.
     *
     * <p>This is useful for handlers that should only apply when the DAO is called from
     * outside code, not when DAO methods call each other internally.</p>
     *
     * <p>More precisely, a call counts as internal when it is made on the same thread while another
     * DAO method that has at least one {@code @Handler} applied is still executing &mdash; on this DAO
     * or on any other DAO proxy. A calling method with no applicable handler (for example, a
     * {@code default} method that no type-level {@link #filter()} matches) does not mark its nested
     * calls as internal, so a handler with {@code externalCallsOnly = true} still runs for them.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Handler(impl = TracingHandler.class, externalCallsOnly = true)
     * public interface UserDao extends CrudDao<User, Long, UserDao> {
     *     @Query("SELECT * FROM users WHERE id = :id")
     *     User findById(@Bind("id") Long id) throws SQLException;
     *
     *     default User findActiveById(Long id) throws SQLException {
     *         User user = findById(id);   // Internal call skips TracingHandler
     *         return user != null && user.isActive() ? user : null;
     *     }
     * }
     *
     * static User lookup(UserDao dao, long id) throws SQLException {
     *     // The external call runs TracingHandler once.
     *     return dao.findActiveById(id);
     * }
     * }</pre>
     *
     * @return {@code true} if handler only applies to external calls, {@code false} (default) otherwise
     */
    boolean externalCallsOnly() default false;
}
