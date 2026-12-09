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

/**
 * Binds a method parameter to a named parameter in SQL queries.
 * This annotation enables the use of named parameters (e.g., {@code :paramName})
 * in SQL statements, providing better readability and maintainability compared
 * to positional parameters.
 *
 * <p>It is applied to a parameter of a DAO interface method (per its
 * {@link java.lang.annotation.ElementType#PARAMETER PARAMETER} target), typically one whose SQL is
 * declared with {@link Query @Query} using named placeholders. The {@link #value() value} names the
 * {@code :token} that this argument supplies.</p>
 *
 * <p>The annotation binds a single value (any type with a registered Abacus {@code Type}) to the
 * named parameter whose token matches {@link #value()} <i>verbatim</i>. It does not traverse or
 * prefix-bind properties of the annotated argument: {@code @Bind("a.b")} supplies the value for
 * that entire token, while {@code @Bind("a")} does not expand a bean into {@code :a.b}.
 * Properties, including nested property paths such as {@code :address.street}, can instead be read
 * automatically from a single <b>unannotated</b> bean parameter (see below). If an intermediate value on
 * such a path is {@code null}, the parameter is bound to SQL {@code NULL}; a token that does not resolve to
 * a property path of the bean fails the call with {@code IllegalArgumentException} when the parameters
 * are bound. A binding name absent from static SQL fails DAO initialization with
 * {@code IllegalArgumentException} unless
 * {@link Query#fragmentsContainNamedParameters()} is enabled, in which case the name may be
 * supplied by an SQL fragment and is checked when binding the expanded query.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *     // Simple parameter binding
 *     @Query("SELECT * FROM users WHERE email = :email")
 *     User findByEmail(@Bind("email") String email) throws SQLException;
 *
 *     // Multiple parameters
 *     @Query("SELECT * FROM users WHERE status = :status AND age >= :minAge")
 *     List<User> findActiveAdults(@Bind("status") String status, @Bind("minAge") int minAge) throws SQLException;
 *
 *     // Binding entity properties: single unannotated bean parameter, :tokens resolve to its properties
 *     @Query("SELECT * FROM users WHERE first_name = :firstName AND last_name = :lastName")
 *     List<User> findByName(User probe) throws SQLException;
 *
 *     // Nested property paths also work through the single-bean form (user.getAddress().getStreet(), ...)
 *     @Query("UPDATE users SET street = :address.street, city = :address.city WHERE id = :id")
 *     int updateAddress(User user) throws SQLException;
 * }
 * }</pre>
 *
 * <p>When the method has a single bean/record/{@code Map}/{@code EntityId} parameter, named placeholders are bound directly
 * to its properties or keys without {@code @Bind}. When there are multiple statement parameters in a named query,
 * each must carry an {@code @Bind} (a {@link SqlFragment @SqlFragment} or {@link SqlFragmentList @SqlFragmentList}
 * parameter supplies SQL text, not a statement parameter, and needs none; {@link BindList @BindList} is not
 * supported on a named query):</p>
 * <pre>{@code
 * // Single bean parameter: properties auto-bound, no @Bind required
 * @Query("INSERT INTO users (name, email, age) VALUES (:name, :email, :age)")
 * void insertUser(User user) throws SQLException;
 *
 * // NOT supported: prefix-binding an entity with @Bind("u") and then referring to :u.name.
 * // DAO initialization fails with IllegalArgumentException; use the single unannotated bean
 * // parameter form above instead.
 * }</pre>
 *
 * <p>Best practices:</p>
 * <ul>
 *   <li>Use descriptive parameter names for clarity</li>
 *   <li>Be consistent with naming conventions</li>
 *   <li>Consider using explicit names for better refactoring support</li>
 *   <li>For collections, use {@link BindList} instead</li>
 *   <li>For dynamic SQL structure, use {@link SqlFragment} instead</li>
 * </ul>
 *
 * @see BindList
 * @see SqlFragment
 * @see Query
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface Bind {

    /**
     * Specifies the named-parameter token (the part after {@code :}) that this method parameter
     * should be bound to in the SQL.
     *
     * <p>An explicit value is normally required: when a named-query method has more than one
     * statement parameter, every such parameter must carry an {@code @Bind} with a non-empty
     * {@code value} that matches a named parameter in the SQL verbatim.
     * (A single bean/record/{@code Map}/{@code EntityId} parameter is auto-bound by property or key names without any {@code @Bind}.)</p>
     *
     * <p>The parameter is referenced in SQL using colon notation: {@code :paramName}</p>
     *
     * <p>Examples:</p>
     * <pre>{@code
     * // Explicit parameter name
     * @Query("SELECT * FROM users WHERE id = :userId")
     * User findById(@Bind("userId") Long id) throws SQLException;
     *
     * // Multiple scalar parameters, each bound by an explicit name
     * @Query("SELECT * FROM orders WHERE customer_id = :customerId AND status = :orderStatus")
     * List<Order> findOrders(@Bind("customerId") Long customerId, @Bind("orderStatus") String status) throws SQLException;
     * }</pre>
     *
     * <p><b>Empty value:</b> an empty {@code value} (the default) is effectively invalid and fails
     * DAO initialization (batch methods aside, see below), but the exception type depends on which check the
     * method reaches first. An empty name matches no named parameter, so a named query whose {@code @Bind}
     * names are verified against the
     * static SQL reports {@code IllegalArgumentException}; the binding setup that rejects an empty
     * {@code @Bind} name outright reports {@code UnsupportedOperationException}, and is the only check left
     * for a positional stored-procedure call or when {@link Query#fragmentsContainNamedParameters()} defers
     * the static-SQL check. On a non-procedure positional query any {@code @Bind} at all &mdash; empty or
     * not &mdash; is rejected with {@code UnsupportedOperationException}. On a stored procedure,
     * {@code @Bind} is all-or-nothing:
     * either give <i>every</i> statement parameter a non-empty {@code @Bind} name, or omit {@code @Bind}
     * from all of them for purely positional binding &mdash; an empty-valued {@code @Bind}, or one present
     * on only some of the parameters, fails DAO initialization with {@code UnsupportedOperationException}.
     * (This differs from {@code @SqlFragment}/{@code @BindList}, where an empty value falls back to the
     * method parameter name &mdash; which requires compiling with the {@code -parameters} flag.)</p>
     *
     * <p><b>Non-empty value:</b> on a named query a name that does not appear in the static SQL fails DAO
     * initialization with {@code IllegalArgumentException}, while two parameters bound to the same name, or
     * a named parameter of the SQL left unbound (the reserved system-time parameters excepted when
     * {@link Query#injectCurrentTimeParameters()} is enabled), fail with
     * {@code UnsupportedOperationException}. A stored-procedure call with {@code ?} placeholders skips all three
     * static-SQL checks and forwards {@code @Bind} names directly to the JDBC driver; when the procedure SQL
     * itself uses {@code :name} markers, only the first check runs while the last two are skipped (since unbound
     * markers may be {@code OUT} parameters registered by name through {@link OutParameter @OutParameter}).</p>
     *
     * <p><b>Batch methods:</b> the elements of the {@code Collection} parameter of a
     * {@link Query#batch() batch} method supply the statement parameters, so an {@code @Bind} on it is not
     * used for binding. It is still checked against the static SQL of a named query and still rejected on a
     * non-procedure positional query, but the binding-setup checks above do not run.</p>
     *
     * @return the named-parameter token to bind to (without the leading colon); empty by default
     */
    String value() default "";
}
