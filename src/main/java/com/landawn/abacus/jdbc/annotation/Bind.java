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
 * declared with {@link Query @Query} using named placeholders. The resolved name ({@link #value() value},
 * or the compiled Java method parameter name when {@code value} is empty) names the {@code :token}
 * that this argument supplies.</p>
 *
 * <p>The annotation binds a single value (any type with a registered Abacus {@code Type}) to the
 * named parameter whose token matches the resolved name <i>verbatim</i>. It does not traverse or
 * prefix-bind properties of the annotated argument: {@code @Bind("a.b")} supplies the value for
 * that entire token, while {@code @Bind("a")} does not expand a bean into {@code :a.b}.
 * Properties, including nested property paths such as {@code :address.street}, can instead be read
 * automatically from a single <b>unannotated</b> bean parameter (see below). If an intermediate value on
 * such a path is {@code null}, the parameter is bound to SQL {@code NULL}; a token that does not resolve to
 * a property path of the bean fails the call with {@code IllegalArgumentException} when the parameters
 * are bound, except for the reserved system-time tokens ({@code :now}, {@code :sysTime}, {@code :sysDate}),
 * which are exempt from missing-property validation during bean binding and remain unbound if
 * {@link Query#injectCurrentTimeParameters()} is {@code false}. A binding name absent from static named SQL fails DAO creation with
 * {@code IllegalArgumentException} unless {@link Query#fragmentsContainNamedParameters()} is enabled
 * and the method accepts SQL fragments. In that case, a regular query with explicit bindings checks
 * the names against the expanded SQL before acquiring a connection. Batch rows and stored procedures
 * follow their own binding rules (see {@link #value()}).</p>
 *
 * <p>With the built-in stream bindings, repeated uses of one {@link java.io.InputStream} or
 * {@link java.io.Reader} in a call are buffered once. Each SQL occurrence or named procedure
 * input receives an independent copy, including when distinct {@code @Bind} arguments share
 * the input. A single use passes the input directly to the driver. The caller owns the original
 * stream or reader and must close it.</p>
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
 * <p>For a single unannotated bean, record, {@code Map} or {@code EntityId}, the proxy reads named
 * values from properties or keys. With multiple statement arguments in a named query, give each
 * its own {@code @Bind}. A {@link SqlFragment @SqlFragment} or {@link SqlFragmentList @SqlFragmentList}
 * supplies SQL text. Combining either with {@code @Bind} on the same parameter fails DAO creation
 * with {@code UnsupportedOperationException}. Supply any named values in separate parameters.</p>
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
 *   <li>For variable-length lists in positional SQL, use {@link BindList}</li>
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
     * <p>When a named-query method has more than one statement parameter, each one must carry
     * an {@code @Bind} whose resolved name (the explicit {@code value}, or the compiled Java parameter
     * name when {@code value} is empty) is nonblank and matches a named parameter in the SQL verbatim.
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
     * // Falls back to the compiled Java parameter name (requires compiling with '-parameters')
     * @Query("SELECT * FROM users WHERE email = :email")
     * User findByEmail(@Bind String email) throws SQLException;
     *
     * // Multiple scalar parameters, each bound by an explicit name
     * @Query("SELECT * FROM orders WHERE customer_id = :customerId AND status = :orderStatus")
     * List<Order> findOrders(@Bind("customerId") Long customerId, @Bind("orderStatus") String status) throws SQLException;
     * }</pre>
     *
     * <p><b>Empty and blank names.</b> When {@code value} is empty ({@code ""}, the default), the
     * compiled Java method parameter name is used — matching {@link BindList}, {@link SqlFragment}, and
     * {@link SqlFragmentList}. This requires compiling with the {@code -parameters} {@code javac} flag;
     * if compiled parameter names are unavailable, DAO creation fails with
     * {@code UnsupportedOperationException}. A whitespace-only {@code value} (for example {@code " "})
     * does not fall back to the parameter name and is always rejected at DAO creation with
     * {@code UnsupportedOperationException}. A resolved name absent
     * from static named SQL fails with {@code IllegalArgumentException}. Positional queries other than
     * stored procedures reject any {@code @Bind} with {@code UnsupportedOperationException}.</p>
     *
     * <p><b>Named queries.</b> Duplicate bindings and unbound named markers fail with
     * {@code UnsupportedOperationException}. The proxy supplies the reserved system-time parameters
     * when {@link Query#injectCurrentTimeParameters()} is enabled.</p>
     *
     * <p><b>Stored procedures.</b> Give every input a distinct, nonblank resolved name (explicit or
     * derived from the Java parameter name via {@code -parameters}) or omit {@code @Bind}
     * from all inputs. Mixing the two forms fails DAO creation with {@code UnsupportedOperationException}.
     * With {@code ?} placeholders, or with {@code :name} markers when
     * {@link Query#fragmentsContainNamedParameters()} is enabled on a method with SQL fragments, the JDBC
     * driver resolves the names. With static {@code :name} markers, each binding must match a marker in the
     * SQL. A marker can be left unbound for an {@code OUT} parameter
     * registered through {@link OutParameter @OutParameter}.</p>
     *
     * <p><b>Batch methods.</b> The elements of the {@code Collection} parameter of a
     * {@link Query#batch() batch} method supply the statement parameters, so {@code @Bind} is not
     * supported on any parameter of a batch method (including the {@code Collection} rows parameter or an
     * optional {@code int batchSize} parameter) and fails DAO creation with
     * {@code UnsupportedOperationException}.</p>
     *
     * @return the named-parameter token to bind to (without the leading colon); empty means use the
     *         method parameter name (requires {@code -parameters})
     */
    String value() default "";
}
