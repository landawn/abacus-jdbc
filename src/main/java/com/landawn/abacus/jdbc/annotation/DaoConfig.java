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

import com.landawn.abacus.jdbc.dao.CrudDao;

/**
 * Provides DAO-level configuration options that affect query generation and execution behavior.
 * This annotation allows fine-tuning of various framework behaviors at the DAO interface level,
 * overriding global defaults for specific use cases.
 *
 * <p>Configuration options include:</p>
 * <ul>
 *   <li>Automatic LIMIT clause addition for single-result queries</li>
 *   <li>ID generation behavior for insert operations</li>
 *   <li>Join condition handling with {@code null} values</li>
 *   <li>Column fetching strategies for Dataset queries</li>
 * </ul>
 *
 * <p>Only one {@code @DaoConfig} applies to a DAO: the one on the DAO interface itself or, when it has
 * none, the first one found on its super-interfaces. Annotations on several interfaces are not merged.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @DaoConfig(
 *     addLimitForSingleQuery            = true,
 *     callGenerateIdForInsertIfIdNotSet = true
 * )
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *     // The inherited Condition-based single-result methods (e.g. findFirst, findOnlyOne, exists)
 *     // will have a LIMIT clause appended automatically, for example:
 *     //     com.landawn.abacus.util.u.Optional<User> user = userDao.findFirst(Filters.eq("email", email)); // LIMIT 1 added automatically
 *     // User-supplied SQL in @Query methods is left untouched.
 *
 *     // Override generateId() to get a different ID for each row, including rows in the same batch.
 *     // This example assumes an existing user_ids sequence.
 *     @Override
 *     default Long generateId() throws SQLException {
 *         return prepareQuery("SELECT NEXT VALUE FOR user_ids").queryForLong().get();
 *     }
 *
 *     // generateId() will be called if user.id is null or 0
 *     default User createUser(String name, String email) throws SQLException {
 *         User user = new User(name, email);
 *         insert(user);   // generateId() called automatically if needed
 *         return user;
 *     }
 * }
 *
 * @DaoConfig(allowNullOrDefaultJoinKeys = true)
 * public interface OrderDao extends CrudDao<Order, Long, OrderDao>, CrudJoinEntityHelper<Order, Long, OrderDao> {
 *     // Framework-managed @JoinedBy joins are allowed even when the join key is null:
 *     // the join methods (for example, loadJoinEntities or loadAllJoinEntities) come from the
 *     // CrudJoinEntityHelper interface, which the DAO must extend explicitly.
 * }
 * }</pre>
 *
 * @see CrudDao
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface DaoConfig {

    /**
     * Controls whether to automatically add a LIMIT clause (or its database equivalent) to
     * single-result {@link com.landawn.abacus.query.condition.Condition Condition}-based query
     * methods declared by {@code Dao}/{@code CrudDao}, and to the {@code CrudDao} single-value
     * lookups by ID.
     *
     * <p>When {@code true}, the framework appends:</p>
     * <ul>
     *   <li>{@code LIMIT 1} for {@code exists(Condition)}, {@code notExists(Condition)}, {@code findFirst(...)}, the typed single-value
     *       {@code queryForBoolean(...)} through {@code queryForBytes(...)} methods, and the
     *       {@code queryForSingleValue(...)}/{@code queryForSingleNonNull(...)} variants</li>
     *   <li>{@code LIMIT 2} for {@code findOnlyOne(...)} and the {@code queryForUniqueValue(...)}/{@code queryForUniqueNonNull(...)}
     *       variants (so duplicates can still be detected)</li>
     * </ul>
     *
     * <p>The single-value {@code queryForXxx} methods get the limit both in their {@code Condition} form and
     * in the {@code CrudDao} form that looks a value up by ID.</p>
     *
     * <p>The LIMIT is <em>not</em> added for {@code count(Condition)} (which already issues a
     * {@code SELECT COUNT(*)}) or for arbitrary user-supplied SQL in {@link Query @Query} methods.</p>
     *
     * <p>On SQL Server the limit renders as {@code OFFSET/FETCH}, whose grammar requires an
     * {@code ORDER BY} clause, so this best-effort limit is only added when the supplied condition
     * carries one, including in a literal predicate. An existing outer row limit is preserved.</p>
     *
     * <p>The check skips quoted text according to the configured or detected dialect, including
     * PostgreSQL escape strings and Oracle alternative quotes such as {@code q'[O'Brien]'}.
     * For MySQL and MariaDB, the check recognizes backslash escapes
     * and {@code #} line comments, and treats {@code --} as a comment only before whitespace,
     * a control character or the end of the literal.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @DaoConfig(addLimitForSingleQuery = true)
     * public interface ProductDao extends CrudDao<Product, Long, ProductDao> {
     *     // Built-in Condition-based single-result methods receive a limit when needed:
     *     // one row for find-first/exists, two rows for duplicate detection in find-only-one.
     * }
     * }</pre>
     *
     * @return {@code true} to auto-append the LIMIT clause to built-in single-result methods,
     *         {@code false} (default) otherwise
     */
    boolean addLimitForSingleQuery() default false;

    /**
     * Controls whether to automatically call {@code generateId()} for entity inserts
     * when the ID field is not set or has a default value.
     *
     * <p>This applies to {@code CrudDao.insert(T entity)} and {@code CrudDao.batchInsert(Collection<T> entities)}
     * methods (including the {@code batchSize} overloads), and to their {@code propNamesToInsert} overloads
     * when the ID property is among the properties to insert. A null or default ID (for example, numeric
     * zero) is treated as unset. A composite ID is unset only if all its components are unset.
     * If the ID is still unset after generation, single and batch inserts omit its columns when other
     * insertable properties exist. An explicit property list or SQL statement fixes the columns to bind.</p>
     *
     * <p>When the DAO overrides {@code dataSource()}, calls on the same DAO from {@code generateId()}
     * use the data source selected for the insert. All generators for a batch share that selection.
     * Generation precedes any transaction opened by the batch itself.</p>
     *
     * <p>The proxy writes generated IDs to the entities before binding them. If generation or statement
     * preparation fails, the proxy attempts to restore the original IDs. A rollback of an enclosing
     * transaction also restores IDs still holding the values written by the insert.</p>
     *
     * <p>The DAO must override {@code generateId()}: the inherited default implementation throws
     * {@code UnsupportedOperationException}, so with this flag enabled an insert of an entity whose ID is
     * not set fails with that exception.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
     * public interface UserDao extends CrudDao<User, Long, UserDao> {
     *     @Override
     *     default Long generateId() throws SQLException {
     *         // Requires an existing user_ids sequence.
     *         return prepareQuery("SELECT NEXT VALUE FOR user_ids").queryForLong().get();
     *     }
     * }
     *
     * static Long register(UserDao dao, String name, String email) throws SQLException {
     *     // insert calls generateId() when the new user's ID is unset.
     *     return dao.insert(new User(name, email));
     * }
     * }</pre>
     *
     * @return {@code true} to auto-generate IDs for insert operations
     */
    boolean callGenerateIdForInsertIfIdNotSet() default false;

    /**
     * Controls whether to automatically call {@code generateId()} for SQL-based entity inserts
     * when the ID field is not set or has a default value.
     *
     * <p>This applies to {@code CrudDao.insert(String sql, T entity)} and
     * {@code CrudDao.batchInsert(String sql, Collection<T> entities)} methods (including the {@code batchSize} overload).
     * The proxy rejects positional {@code ?} parameters before calling {@code generateId()}. As with
     * {@link #callGenerateIdForInsertIfIdNotSet()}, the generator uses the insert's data source when
     * it queries through the same DAO. Override {@code generateId()} to supply an ID. Its inherited
     * implementation throws {@code UnsupportedOperationException}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @DaoConfig(callGenerateIdForInsertWithSqlIfIdNotSet = true)
     * public interface OrderDao extends CrudDao<Order, Long, OrderDao> {
     *     @Override
     *     default Long generateId() throws SQLException {
     *         // Requires an existing order_ids sequence.
     *         return prepareQuery("SELECT NEXT VALUE FOR order_ids").queryForLong().get();
     *     }
     *
     *     default void insertWithAudit(Order order) throws SQLException {
     *         String sql = "INSERT INTO orders (id, customer_id, total, created_by) " +
     *                     "VALUES (:id, :customerId, :total, CURRENT_USER())";
     *         insert(sql, order);   // generateId() called if order.id not set
     *     }
     * }
     * }</pre>
     *
     * @return {@code true} to auto-generate IDs for SQL-based insert operations
     */
    boolean callGenerateIdForInsertWithSqlIfIdNotSet() default false;

    /**
     * Controls whether framework-managed join operations (driven by {@code @JoinedBy} entity annotations)
     * can be performed when the join key value is {@code null} or the type's default value.
     * When {@code false} (default), an {@code IllegalArgumentException} is thrown at runtime if a
     * {@code null} or default join key is encountered. When {@code true}, the join query is executed with the
     * null/default key instead of raising an error. The generated predicates still use SQL equality: a null key, or
     * any null component of a composite key, matches no joined row. A non-null default such as numeric zero can
     * match a row storing that value.
     *
     * <p>This applies to the built-in join methods provided by {@code JoinEntityHelper}
     * (for example, {@code loadJoinEntities}, {@code loadAllJoinEntities}, and the
     * {@code findFirst(...)} overloads that accept join-entity arguments), which are only available
     * on a DAO that also extends {@code JoinEntityHelper}/{@code CrudJoinEntityHelper} or one of their
     * read-only or unchecked counterparts.
     * It does not affect user-written SQL in {@link Query @Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @DaoConfig(allowNullOrDefaultJoinKeys = true)
     * public interface CustomerDao extends CrudDao<Customer, Long, CustomerDao>, CrudJoinEntityHelper<Customer, Long, CustomerDao> {
     *     // @JoinedBy-driven joins are allowed even if the join key is null or zero:
     *     // loadJoinEntities/loadAllJoinEntities are inherited from CrudJoinEntityHelper.
     * }
     * }</pre>
     *
     * @return {@code true} to allow framework-managed joins when join key values are {@code null} or default;
     *         {@code false} (default) to throw an exception in that case
     */
    boolean allowNullOrDefaultJoinKeys() default false;

    /**
     * Controls the default column-value typing of built-in and {@link Query @Query}-based
     * {@code Dataset}-returning methods (e.g., {@code query(Condition)},
     * {@code query(Collection<String>, Condition)}, and custom {@code @Query} methods returning {@code Dataset})
     * when the method itself does not override it with {@link FetchColumnByEntityClass @FetchColumnByEntityClass},
     * as well as the built-in {@code Dataset}-page {@code paginate(...)} overloads.
     *
     * <p>When {@code true} (default), columns whose labels match properties of the DAO's target entity class
     * are read with those properties' types. When {@code false}, every column is read with the default
     * column-value mapping. In both cases the {@code Dataset} contains every column produced by the SQL
     * (including joined, calculated, or aggregated columns without a corresponding entity property), under its
     * SQL column label.</p>
     *
     * <p>This setting applies to every built-in <em>and</em> {@link Query @Query}-based method that returns a
     * {@code Dataset} and does not carry a method-level {@link FetchColumnByEntityClass @FetchColumnByEntityClass}
     * (which always wins over this default), and to the built-in {@code paginate(...)} overloads that stream
     * {@code Dataset} pages. The SQL text declared by {@code @Query} is never rewritten.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @DaoConfig(fetchColumnByEntityClassForDatasetQuery = false)
     * public interface ReportDao extends CrudDao<Report, Long, ReportDao> {
     *     // Reads every column, including calculated ones, with the default column-value mapping
     *     @Query("SELECT r.*, COUNT(d.id) as detail_count, SUM(d.amount) as total_amount " +
     *             "FROM reports r LEFT JOIN report_details d ON r.id = d.report_id " +
     *             "GROUP BY r.id")
     *     Dataset getReportSummaries() throws SQLException;
     * }
     * }</pre>
     *
     * @return {@code true} (default) to read entity-mapped columns with the entity property types;
     *         {@code false} to read every column with the default column-value mapping
     */
    boolean fetchColumnByEntityClassForDatasetQuery() default true;
}
