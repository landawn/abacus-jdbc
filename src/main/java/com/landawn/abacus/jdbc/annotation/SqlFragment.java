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
 * Performs SQL template substitution for one query fragment. The annotated method parameter's
 * string value replaces the {@code {name}} token in the surrounding {@link Query @Query} SQL
 * <em>before</em> the statement is prepared. A non-{@code String} value is rendered with
 * {@code N.stringOf}, and a {@code null} value replaces the token with an empty string.
 *
 * <p>Unlike {@link Bind} — which sends the value through a JDBC parameter placeholder —
 * {@code @SqlFragment} rewrites the SQL text itself. That makes it the right tool for tokens
 * that JDBC cannot parameterize (table names, column lists, {@code ORDER BY} expressions,
 * sub-conditions) but a dangerous one for untrusted input. Always supply pre-validated or
 * whitelisted strings; otherwise the framework offers no protection against SQL injection at
 * this layer.</p>
 *
 * <p>Use {@code @SqlFragment} for a single value, typically a {@code String}. A collection or array
 * requires {@link SqlFragmentList} or {@link BindList}. Combining {@code @SqlFragment} with another
 * fragment annotation or {@link Bind} on the same argument, or using it on an array or collection,
 * fails DAO creation with {@code UnsupportedOperationException}.</p>
 *
 * <p>The DAO proxy ({@code DaoImpl}) resolves these substitutions when building the SQL for a
 * call. Only tokens in the original SQL template are expanded. If a fragment contains text such
 * as {@code {other}}, that text is preserved even when another parameter supplies {@code {other}}.
 * If the replacement text itself introduces named parameter placeholders (e.g.,
 * {@code "discount >= :minDiscount"}) that are not declared in the static SQL, set
 * {@link Query#fragmentsContainNamedParameters() @Query(fragmentsContainNamedParameters = true)}
 * so DAO initialization accepts their {@link Bind @Bind} bindings and the proxy parses and binds
 * them in the assembled SQL.</p>
 *
 * <p><b>Usage Examples:</b></p>
 *
 * <p><b>Whitelisted table / schema substitution:</b></p>
 * <pre>{@code
 * public interface UserDao extends Dao<User, UserDao> {
 *
 *     @Query("SELECT * FROM {schema}.{table} WHERE id = :id")
 *     User findById(
 *         @SqlFragment("schema") String schema,    // e.g., "tenant_a"
 *         @SqlFragment("table")  String table,     // e.g., "users"
 *         @Bind("id")            long id) throws SQLException;
 * }
 * }</pre>
 *
 * <p><b>Dynamic WHERE clause that itself binds named parameters:</b></p>
 * <pre>{@code
 * public interface PromotionDao extends Dao<Promotion, PromotionDao> {
 *     @Query(value = "SELECT * FROM promotions WHERE {whereClause}",
 *            fragmentsContainNamedParameters = true)
 *     List<Promotion> findActive(@SqlFragment("whereClause") String whereClause,
 *                                @Bind("minDiscount") int minDiscount) throws SQLException;
 * }
 *
 * static List<Promotion> activePromotions(PromotionDao dao, int minimum) throws SQLException {
 *     // The application supplies the SQL. Only the discount varies with the request.
 *     return dao.findActive("discount >= :minDiscount AND status = 'ACTIVE'", minimum);
 * }
 * }</pre>
 *
 * @see SqlFragmentList
 * @see Bind
 * @see Query#fragmentsContainNamedParameters()
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface SqlFragment {

    /**
     * Specifies the name of the query template variable that this parameter replaces.
     * If empty (the default), the actual method parameter name is used; this requires compiling
     * with the {@code -parameters} javac flag, otherwise initialization fails with
     * {@code UnsupportedOperationException}.
     *
     * <p>Template variables are referenced in the SQL using curly braces: {@code {variableName}}.
     * Enclosing curly braces in this attribute are accepted and normalized (for example,
     * {@code @SqlFragment("{schema}")} is equivalent to {@code @SqlFragment("schema")}). A blank or
     * empty-braces value (such as {@code " "}, {@code "{}"}, or {@code "{ }"}) does not fall back to the
     * method parameter name and fails DAO initialization with {@code UnsupportedOperationException}.</p>
     *
     * <p>Example:</p>
     * <pre>{@code
     * @Query("SELECT * FROM {schema}.{table} WHERE id = :id")
     * User findById(
     *     @SqlFragment("schema") String schemaName,
     *     @SqlFragment("table") String tableName,
     *     @Bind("id") long id
     * ) throws SQLException;
     * }</pre>
     *
     * <p>Using the method parameter name (requires {@code -parameters}):</p>
     * <pre>{@code
     * @Query("SELECT {columns} FROM users")
     * List<Map<String, Object>> findWithColumns(@SqlFragment String columns) throws SQLException;
     * // The parameter name "columns" is used as the template-variable name
     * }</pre>
     *
     * <p>The resolved name must correspond to a {@code {name}} token in the surrounding
     * {@link Query @Query} SQL, and each fragment parameter on a method must target a distinct token;
     * a name with no matching token, and two parameters resolving to the same token, both fail DAO
     * initialization with {@code IllegalArgumentException}. Because the substitution rewrites the SQL text
     * (it is not a JDBC bind), supply only trusted, pre-validated strings.</p>
     *
     * @return the template-variable name; empty means use the method parameter name (requires {@code -parameters})
     */
    String value() default "";
}
