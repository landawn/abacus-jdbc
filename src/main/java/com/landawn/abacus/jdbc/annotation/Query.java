/*
 * Copyright (c) 2025, Haiyang Li.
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
import com.landawn.abacus.jdbc.QueryOperation;
import com.landawn.abacus.util.RegExUtil;

/**
 * Declares how a DAO method should execute SQL.
 *
 * <p>Place this annotation on an abstract method of a DAO interface to bind that method to a SQL
 * statement. A {@code default} method executes its own body; when its last parameter is a
 * {@code String[]}, this annotation can supply SQL to that parameter for the body to execute.
 * The SQL may be written inline through {@link #value()} or referenced by id
 * from an external SQL mapper through {@link #id()} (see {@link SqlSource}). Ordinary abstract methods
 * must supply exactly one of the two: declaring both, or neither, causes DAO initialization to fail with an
 * {@code IllegalArgumentException}. A default method ending in a {@code String[]} parameter can collect
 * entries from both sources, as described by {@link #value()}. On any other {@code default} method the
 * annotation is not used: at most one {@code value} entry and at most one {@code id} entry are ignored and the
 * body runs unchanged, while more than one {@code value} entry, or more than one {@code id} entry, fails DAO
 * initialization with {@code UnsupportedOperationException} (checked before blank-entry filtering and {@code id}
 * resolution).</p>
 *
 * <p>For abstract methods on a {@link com.landawn.abacus.jdbc.dao.ReadOnlyDao ReadOnlyDao}, the SQL must
 * be a {@code SELECT}. A {@link com.landawn.abacus.jdbc.dao.NonUpdateDao NonUpdateDao} also accepts
 * {@code INSERT}. DAO creation rejects other statement kinds with {@link UnsupportedOperationException}.
 * These restrictions also apply to the corresponding CRUD and unchecked interfaces.</p>
 *
 * <p>Beyond the SQL itself, the annotation lets a method choose an {@link QueryOperation execution mode}
 * ({@link #op()}), flag a stored-procedure call ({@link #procedure()}), enable batching
 * ({@link #batch()} / {@link #batchSize()}), and supply runtime hints such as {@link #fetchSize()}
 * and {@link #queryTimeoutSeconds()}. The method's return type still participates in the final execution
 * strategy: for example, with {@link QueryOperation#DEFAULT} a
 * {@link com.landawn.abacus.util.stream.Stream} return type triggers lazy streaming while a
 * {@link com.landawn.abacus.util.u.Optional} return type normally triggers "find first" semantics.
 * Method-name prefixes such as {@code findOnlyOne}, {@code selectOnlyOne}, and {@code queryForUnique}
 * instead require at most one result and reject duplicates. Either way, an {@code Optional} result is empty only when
 * no row is found: a found row whose mapped value is {@code null} (a SQL {@code NULL} read as the scalar of, for
 * example, an {@code Optional<Integer>}) fails the call with {@code NullPointerException}. Declare
 * {@link com.landawn.abacus.util.u.Nullable Nullable} to receive such a value.</p>
 *
 * <p>Every non-procedure INSERT method uses the generated-key path regardless of {@link #op()} (consistent with
 * {@link QueryOperation#update}); query-only {@link QueryOperation} values ({@code exists}, {@code findFirst},
 * {@code findOnlyOne}, {@code list}, {@code query}, {@code stream}, {@code queryForSingle}, and
 * {@code queryForUnique}) are rejected on non-procedure INSERT statements with {@code UnsupportedOperationException}.
 * An INSERT method whose sole statement argument (each element of the batch for {@link #batch()}) may be the
 * DAO entity, judged from the parameter's declared type,
 * writes back and returns the entity's id when inserting into the DAO's own table. An entity used as parameters
 * for another destination retains its original ID; that destination's key is converted to the declared return type.
 * Such a non-batch INSERT method may return {@code void}, {@code Void}, the DAO ID type (or a
 * supertype capable of holding that ID), or {@link com.landawn.abacus.util.u.Optional Optional&lt;ID&gt;}; a
 * return type narrower than the DAO ID type is rejected during DAO creation because a generated ID could not be
 * returned safely. When such an entity argument inserts into the DAO's own table and the driver returns no generated
 * key, an {@code Optional<ID>} holds the entity's own id unless that id is unset or the statement inserted no row (for
 * example {@code INSERT ... SELECT ... WHERE} matching no row), in which case it is empty; inserts into another
 * destination and scalar-argument INSERTs remain empty. Such a batch INSERT may return {@code void}, {@code Void}, or {@code List<ID>}; raw lists and incompatible
 * element types are rejected. The ID type is the one declared by a {@code CrudDao}; for a DAO that declares none
 * it is the entity's id property type ({@link com.landawn.abacus.util.EntityId EntityId} for a composite id).
 * For an INSERT whose arguments cannot be DAO entities (such as scalars or batch rows declared as {@code T[]}),
 * the generated key is converted to the declared key type. A batch INSERT returns a {@code List} of keys.
 * For these non-entity INSERTs, {@code void} and {@code Void} request no generated keys.
 * The proxy resolves the INSERT destination after substituting fragments, using the connection's namespace
 * and identifier case rules. When a key is needed for the DAO's own table, the proxy requests the ID
 * columns by name even with scalar arguments.
 * For another destination whose key is returned, a single primary-key column is selected only if JDBC reports it as
 * auto-incremented or generated. Otherwise,
 * complete column metadata must identify exactly one identity column, or (when there are no identities) exactly one
 * generated column. Column metadata is looked up using the stored table identifiers returned by primary-key metadata,
 * so case-insensitive SQL names can differ from the stored spelling without conflating distinct quoted tables.
 * Defaults alone do not establish generation: the caller may have supplied that value. Unknown or
 * ambiguous generation metadata for a known primary key, and composite primary keys, are rejected before execution.
 * Primary-key rows with a missing column name or conflicting table identifiers also fail before execution.
 * Duplicate rows for the same key are accepted even when a driver omits a catalog or schema.
 * If primary-key lookup is unsupported or returns no key, the driver's generated-key result
 * must have exactly one column. A failure reading or closing a returned metadata cursor stops the INSERT.
 * Multiple returned columns cause {@code SQLException} rather than guessing which is the
 * key. That fallback check happens after execution: an auto-committed single INSERT may already be stored, while a
 * multi-row batch rolls back. Use {@link JdbcUtil#prepareQuery(java.sql.Connection, String, String[])} with explicit key
 * columns when automatic selection is unsuitable. Other-table keys are read independently of the DAO's ID type or
 * custom ID extractor, and converted to the declared return type (the element type for {@code Optional} or {@code List});
 * unset-key checks likewise use that returned value. Inserts into the DAO's own table retain its ID extraction.
 * When the statement binds the whole entity as a single value, a placeholder named {@code :id} still
 * refers to the entity. The proxy assigns a returned key without first comparing it to the ID property.
 * Binding the value or recording rollback state may still read the original ID.
 * On a DAO whose entity class has no id property, every INSERT method must return {@code void} or {@code Void}. Each of
 * those return-type rules is enforced at DAO creation and a violation fails with
 * {@code UnsupportedOperationException}.</p>
 *
 * <p>A query method may return {@code void} (or {@code Void}) when it runs only for its side effect, for example
 * {@code SELECT ... FOR UPDATE}: the statement is executed and its rows are discarded. Non-unique void queries read
 * all rows to the end; queries with {@code findOnlyOne}/{@code queryForUnique} semantics stop as soon as a second
 * row is observed and throw {@code DuplicateResultException}. Lazy results are supported only through the Abacus
 * {@link com.landawn.abacus.util.stream.Stream}; a {@code java.util.stream} stream, an {@code Iterator}, a
 * {@code Seq}, an open query (e.g. {@code PreparedQuery}) or another Abacus stream type (e.g. {@code IntStream})
 * as the return type fails DAO initialization with {@code UnsupportedOperationException}. Likewise,
 * {@code java.util.Optional}, {@code OptionalInt}, {@code OptionalLong}, and {@code OptionalDouble} are rejected
 * with {@code UnsupportedOperationException}; use {@code com.landawn.abacus.util.u.Optional*} or {@code Nullable}
 * instead.</p>
 *
 * <p>On a checked {@code Dao} interface, every non-{@code Stream} abstract {@code @Query} method must declare
 * either {@code throws SQLException} or {@code throws UncheckedSQLException}. Declaring both on any method, or
 * declaring either on a {@code Stream}-returning method, fails DAO initialization with
 * {@code UnsupportedOperationException}.</p>
 *
 * <p>Use {@link Bind} for named values and {@link BindList} for variable-length lists in positional SQL.
 * Declare stored-procedure outputs with {@link OutParameter} or {@link OutParameters}. Each query argument
 * may have only one of {@link Bind}, {@link BindList}, {@link SqlFragment} and {@link SqlFragmentList}.
 * Combining them on the same argument fails DAO creation with {@code UnsupportedOperationException}.</p>
 *
 * <p>When multiple positions in one parameter set use the same input stream or reader, built-in
 * stream bindings buffer it once in memory, including positions expanded from {@link BindList}.
 * Use separate streams for large values and fresh inputs for each batch row.</p>
 *
 * <p><b>&#9888; Warning:</b> A method returning a stream transfers ownership of its JDBC resources to
 * the caller. Consume it in try-with-resources or close it explicitly. Database failures raised while
 * the stream is consumed are reported as unchecked SQL exceptions.</p>
 *
 * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned as single values,
 * in datasets or as cells in array, list or map rows. This includes optional rows and collections of
 * rows. The proxy skips caching these results. If a read or cache inspection fails, or a handler
 * rejects the result, the proxy releases the original query-owned handles. A handle bound as an
 * input remains the caller's responsibility if the driver returns the same object, including
 * during lazy stream consumption. Keep those inputs valid until the stream closes. This also
 * applies to {@link java.sql.Blob} and {@link java.sql.Clob} locators converted to bytes or text.
 * The proxy does not walk bean properties or the contents of a vendor object read as a single
 * column.</p>
 *
 * <p>In an eager collection, a {@link java.util.Set} can reject an equal row and a repeated
 * map key can overwrite a column value. The query releases these discarded handles only
 * if no returned row refers to the same objects. If a custom collection's iterator
 * fails during cleanup, the proxy attempts indexed access or a snapshot where
 * available. It can release only the handles it can reach.</p>
 *
 * <p><b>&#9888; Warning:</b> SQL fragments are textual substitutions, not bind parameters. Never place
 * untrusted input in a fragment; validate against an application-controlled allowlist. Fetch size and
 * query timeout are JDBC driver hints and may be ignored or interpreted differently by a driver.</p>
 *
 * <p><b>Batch transactions:</b> an INSERT or UPDATE/DELETE batch of more than one element runs in a
 * transaction started or joined by the proxy (participating in a Spring-managed transaction that owns
 * the data source), split into chunks of {@link #batchSize()}; this also covers a batch that fits in
 * one chunk, so that a partially executed batch is rolled back. A batch of one element runs without
 * a transaction of its own. If the DAO's {@code dataSource()} returns {@code null}, a batch of more than one
 * element throws {@link IllegalStateException} before any statement runs.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *     // Inline SQL with a named parameter
 *     @Query("SELECT * FROM users WHERE email = :email")
 *     com.landawn.abacus.util.u.Optional<User> findByEmail(@Bind("email") String email) throws SQLException;
 *
 *     // Scalar aggregate via an explicit execution mode
 *     @Query(value = "SELECT COUNT(*) FROM users WHERE active = true", op = QueryOperation.queryForSingle)
 *     long countActiveUsers() throws SQLException;
 *
 *     // Streaming a large result set with a fetch-size hint
 *     // (Stream-returning methods must NOT declare 'throws SQLException' or 'throws UncheckedSQLException')
 *     @Query(value = "SELECT * FROM users ORDER BY id", fetchSize = 1000)
 *     com.landawn.abacus.util.stream.Stream<User> streamAllUsers();
 *
 *     // Batch insert with a custom batch size: the single Collection parameter supplies the batch
 *     // rows; a batch INSERT may return void or List<ID> (the generated keys)
 *     @Query(value = "INSERT INTO users (name, email) VALUES (:name, :email)",
 *            batch = true, batchSize = 500)
 *     List<Long> batchInsert(List<User> users) throws SQLException;
 *
 *     // SQL stored in an external mapper, referenced by id; the single unannotated bean parameter
 *     // supplies the mapped SQL's named parameters from its properties (@Bind would bind it as one value)
 *     @Query(id = "findUsersByComplexCriteria")
 *     List<User> findUsers(SearchCriteria criteria) throws SQLException;
 * }
 * }</pre>
 *
 * <p>This annotation is retained at runtime ({@link RetentionPolicy#RUNTIME}) and may only be applied
 * to methods ({@link ElementType#METHOD}).</p>
 *
 * @see Bind
 * @see BindList
 * @see SqlFragment
 * @see SqlFragmentList
 * @see SqlScript
 * @see SqlSource
 * @see Handler
 * @see QueryOperation
 * @see OutParameter
 * @see OutParameters
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Query {

    /**
     * Specifies the inline SQL statement(s) to execute.
     * This can contain any valid SQL, including SELECT, INSERT, UPDATE, DELETE, or stored procedure calls.
     *
     * <p>An ordinary abstract DAO method must specify exactly one entry; supplying more than one entry
     * (in {@code value} or {@link #id()}) fails DAO initialization with {@code UnsupportedOperationException}
     * (checked before blank-entry filtering and {@code id} resolution), while supplying one entry in both
     * {@code value} and {@link #id()} fails with {@link IllegalArgumentException}.
     * When the annotated method is a {@code default} method whose last parameter is a {@code String[]}, all
     * non-blank entries from {@code value} and all entries from {@link #id()} are collected, dereferenced through
     * the SQL mapper if applicable, and passed to that {@code String[]} parameter at runtime. Blank {@code value}
     * entries are dropped; if no entries remain, the argument check and injection are skipped and caller-supplied
     * {@code String[]} values pass through. Otherwise, the caller must leave that
     * parameter empty; passing any SQL in it fails the call with {@code IllegalArgumentException}. Inline
     * SQL is passed as written (only trimmed and without a trailing {@code ;}, as described below), but SQL resolved
     * from an id is passed in its parameterized form, with named parameters already replaced by {@code ?} markers, so the
     * body must bind it positionally (for example through {@code prepareQuery}, not {@code prepareNamedQuery}).</p>
     *
     * <p>The SQL can include:</p>
     * <ul>
     *   <li>Named parameters using {@code :paramName} syntax for value binding</li>
     *   <li>Template variables using {@code {variableName}} syntax (defined by {@link SqlFragment} or {@link SqlFragmentList}); set {@link #fragmentsContainNamedParameters()} to {@code true} if the replaced fragments contain named parameters</li>
     *   <li>Standard SQL features like JOINs, subqueries, CTEs (Common Table Expressions), window functions, etc.</li>
     *   <li>Database-specific SQL extensions and functions</li>
     * </ul>
     *
     * <p>Surrounding whitespace and at most one trailing {@code ;} are removed from inline SQL (SQL resolved from an id,
     * and named-parameter SQL, run in their parameterized form, which has no trailing {@code ;}), except the {@code ;}
     * ending a procedural block: SQL whose first keyword (after whitespace, comments and Oracle block labels such as
     * {@code <<outer>>}) is {@code BEGIN} or {@code DECLARE} and that ends with {@code END;}, optionally with a block
     * label ({@code END my_block;}), keeps it, inline or resolved from an id, as Oracle requires for an anonymous PL/SQL
     * block. The {@code ;} of such a block is kept on every database and none is added: for a driver that rejects the
     * final {@code ;}, write the block without it. A PostgreSQL {@code BEGIN;} or {@code BEGIN TRANSACTION;} still loses its semicolon, and so does a
     * stored-program definition such as {@code CREATE OR REPLACE PROCEDURE p AS BEGIN ... END;}, which is no anonymous
     * block (Oracle then compiles the unit with errors); for such inline SQL without named parameters, end it with
     * {@code ;;} to keep one semicolon. Parameters in a procedural block are bound positionally ({@code ?}): its named
     * parameters are not recognized.</p>
     *
     * <p>Named parameter examples:</p>
     * <pre>{@code
     * // Simple parameter binding
     * @Query("SELECT * FROM users WHERE age > :minAge")
     * List<User> findByAge(@Bind("minAge") int minAge) throws SQLException;
     *
     * // Multiple parameters
     * @Query("SELECT * FROM users WHERE age BETWEEN :minAge AND :maxAge")
     * List<User> findByAgeRange(@Bind("minAge") int min, @Bind("maxAge") int max) throws SQLException;
     *
     * // A single unannotated bean parameter supplies its properties by name, including nested
     * // property paths (filter.getUser().getId() and filter.getStatus() supply the values; a null
     * // filter.getUser() binds :user.id as SQL NULL)
     * @Query("SELECT * FROM orders WHERE user_id = :user.id AND status = :status")
     * List<Order> findOrders(OrderFilter filter) throws SQLException;
     *
     * // IN clause with collection (uses {ids} template variable expanded via @BindList)
     * @Query("SELECT * FROM users WHERE id IN ({ids})")
     * List<User> findByIds(@BindList("ids") List<Long> ids) throws SQLException;
     * }</pre>
     *
     * <p>Complex SQL examples:</p>
     * <pre>{@code
     * // JOIN with aggregation
     * @Query("SELECT u.*, COUNT(o.id) as order_count " +
     *               "FROM users u LEFT JOIN orders o ON u.id = o.user_id " +
     *               "WHERE u.created_date > :startDate " +
     *               "GROUP BY u.id HAVING COUNT(o.id) > :minOrders")
     * List<UserStats> findUserStats(@Bind("startDate") Date startDate,
     *                               @Bind("minOrders") int minOrders) throws SQLException;
     *
     * // Common Table Expression (CTE)
     * @Query("WITH recent_orders AS ( " +
     *               "  SELECT user_id, COUNT(*) as order_count " +
     *               "  FROM orders WHERE order_date > :since " +
     *               "  GROUP BY user_id " +
     *               ") " +
     *               "SELECT u.*, ro.order_count " +
     *               "FROM users u JOIN recent_orders ro ON u.id = ro.user_id")
     * List<UserOrderSummary> findActiveUserSummary(@Bind("since") Date since) throws SQLException;
     *
     * // Window function
     * @Query("SELECT *, ROW_NUMBER() OVER (PARTITION BY department ORDER BY salary DESC) as rank " +
     *               "FROM employees WHERE department = :dept")
     * List<Employee> rankEmployeesByDepartment(@Bind("dept") String department) throws SQLException;
     * }</pre>
     *
     * <p>A single {@code value} entry that contains no whitespace and equals an id defined through
     * {@link SqlSource}, a {@link SqlScript} field, or the SQL mapper supplied when the DAO is created is treated
     * as that id: the referenced SQL, and any mapper attributes of that id (timeout, fetch size, batch size), are
     * used instead of the literal text. On a {@code default} method ending in {@code String[]}, every
     * {@code value} entry matching a mapper id is dereferenced to SQL text, while mapper attributes are not
     * applied.</p>
     *
     * <p>Note: On an abstract method exactly one of {@code value} or {@link #id()} must be non-empty; specifying both
     * or neither causes initialization to fail with an {@code IllegalArgumentException}. The only exception is
     * a {@code default} method whose last parameter is a {@code String[]} (see above), which collects every
     * entry from both {@code value} and {@link #id()} at runtime.</p>
     *
     * @return inline SQL statement lines; empty by default when using {@link #id()}
     */
    String[] value() default {};

    /**
     * Specifies SQL statement identifier lines referencing SQL defined in an external SQL mapper
     * (see {@link SqlSource}) or in a {@link SqlScript} field on the DAO.
     * Referencing SQL by id keeps complex or reused statements out of the annotated method,
     * enabling better organization and reusability.
     * Each id entry must be a valid Java identifier as per {@link RegExUtil#JAVA_IDENTIFIER_MATCHER}, and
     * must resolve to a non-empty SQL statement; an id that is not a Java identifier, or that no
     * {@link SqlSource} entry, no {@link SqlScript} field and no SQL mapper supplied when the DAO is created defines, fails DAO
     * initialization with
     * {@code IllegalArgumentException}.
     *
     * <p>An ordinary abstract DAO method must specify exactly one entry; supplying more than one entry
     * (in {@link #value()} or {@code id}) fails DAO initialization with {@code UnsupportedOperationException}
     * (checked before blank-entry filtering and {@code id} resolution), while supplying one entry in both
     * {@link #value()} and {@code id} fails with {@link IllegalArgumentException}.
     * When the annotated method is a {@code default} method whose last parameter is a {@code String[]}, all
     * non-blank entries from {@link #value()} and all entries from {@code id} are collected, dereferenced through
     * the SQL mapper if applicable, and passed to that {@code String[]} parameter at runtime. Blank {@code value}
     * entries are dropped; if no entries remain, the argument check and injection are skipped and caller-supplied
     * {@code String[]} values pass through. Otherwise, the caller must leave that
     * parameter empty; passing any SQL in it fails the call with {@code IllegalArgumentException}. SQL
     * resolved from an id is passed in its parameterized form ({@code ?} markers in place of named
     * parameters), so the body must bind it positionally.</p>
     *
     * <p>The SQL mapper can be specified at the DAO interface level using the {@link SqlSource} annotation,
     * which points to XML files or other configuration sources containing SQL definitions.</p>
     *
     * <p>Benefits of using external SQL mappers:</p>
     * <ul>
     *   <li>Better separation of concerns (SQL separate from Java)</li>
     *   <li>Easier maintenance of complex multi-line SQL statements</li>
     *   <li>SQL reusability across multiple DAO methods or interfaces</li>
     *   <li>Simplified SQL formatting and readability</li>
     *   <li>Support for SQL variants based on database type</li>
     *   <li>Centralized SQL management and version control</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // In DAO interface
     * @SqlSource("user-queries.xml")
     * public interface UserDao extends CrudDao<User, Long, UserDao> {
     *     // The single unannotated bean parameter supplies :status and :minAge from its properties
     *     @Query(id = "findUsersByComplexCriteria")
     *     List<User> findUsers(SearchCriteria criteria) throws SQLException;
     *
     *     @Query(id = "updateUserStatus")
     *     int updateStatus(@Bind("userId") Long userId, @Bind("status") String status) throws SQLException;
     *
     *     @Query(id = "getUserStatistics")
     *     UserStats getStatistics(@Bind("startDate") Date start, @Bind("endDate") Date end) throws SQLException;
     * }
     *
     * // In user-queries.xml or similar SQL mapper file:
     * // <sql id="findUsersByComplexCriteria">
     * //   SELECT u.*, p.profile_data
     * //   FROM users u
     * //   LEFT JOIN profiles p ON u.id = p.user_id
     * //   WHERE u.status = :status AND u.age >= :minAge
     * // </sql>
     * }</pre>
     *
     * <p>Note: On an abstract method exactly one of {@link #value()} or {@code id} must be non-empty; specifying both
     * or neither causes initialization to fail with an {@code IllegalArgumentException}. The only exception is
     * a {@code default} method whose last parameter is a {@code String[]} (see above), which collects every
     * entry from both {@link #value()} and {@code id} at runtime.</p>
     *
     * @return SQL statement id lines resolved through the SQL mapper or a {@link SqlScript} field;
     *         empty by default when using {@link #value()}
     * @see RegExUtil#JAVA_IDENTIFIER_MATCHER
     */
    String[] id() default {};

    /**
     * Specifies the operation type for this query.
     * This determines how the SQL statement is executed and how results are processed.
     *
     * <p>The operation type influences:</p>
     * <ul>
     *   <li>Result set processing strategy</li>
     *   <li>Return type handling and conversion</li>
     *   <li>Performance optimizations applied by the framework</li>
     *   <li>Expected behavior for edge cases (e.g., empty results)</li>
     * </ul>
     *
     * <p>Common operation types:</p>
     * <ul>
     *   <li>{@link QueryOperation#DEFAULT} - Framework determines operation based on SQL and return type (recommended for most cases)</li>
     *   <li>{@link QueryOperation#list} - Returns all results as a List</li>
     *   <li>{@link QueryOperation#stream} - (Deprecated) Returns results as an Abacus
     *       {@link com.landawn.abacus.util.stream.Stream}; prefer {@link QueryOperation#DEFAULT} with that return type</li>
     *   <li>{@link QueryOperation#findFirst} - Returns the first result (wrapped in an Abacus
     *       {@link com.landawn.abacus.util.u.Optional} when the method has that return type, otherwise the bare value or the return
     *       type's empty/default value when none)</li>
     *   <li>{@link QueryOperation#findOnlyOne} - Returns at most one result (wrapped in an Abacus
     *       {@link com.landawn.abacus.util.u.Optional} when the method has that return type, otherwise the bare value or the return type's default value when none);
     *       throws {@code DuplicateResultException} if more than one is found</li>
     *   <li>{@link QueryOperation#exists} - Returns boolean indicating if any results exist</li>
     *   <li>{@link QueryOperation#queryForSingle} - Returns a single scalar value</li>
     *   <li>{@link QueryOperation#queryForUnique} - Returns at most one scalar value using the declared optional/nullable wrapper,
     *       or the bare value and its type's default value when no row exists; throws {@code DuplicateResultException} if more than one row is found</li>
     *   <li>{@link QueryOperation#update} - Executes a non-INSERT data-modification statement and returns its row count;
     *       declaring it (or {@code largeUpdate}) on a plain read-only SELECT fails DAO initialization with
     *       {@code UnsupportedOperationException}. On a non-procedure INSERT, the statement still uses the generated-key
     *       path rather than returning the affected row count</li>
     *   <li>{@link QueryOperation#largeUpdate} - For updates affecting potentially more than {@code Integer.MAX_VALUE} rows</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Existence check
     * @Query(value = "SELECT 1 FROM users WHERE email = :email", op = QueryOperation.exists)
     * boolean emailExists(@Bind("email") String email) throws SQLException;
     *
     * // Single scalar value
     * @Query(value = "SELECT COUNT(*) FROM users WHERE active = true", op = QueryOperation.queryForSingle)
     * long countActiveUsers() throws SQLException;
     *
     * // First result from ordered query
     * @Query(value = "SELECT * FROM users ORDER BY created_date DESC", op = QueryOperation.findFirst)
     * com.landawn.abacus.util.u.Optional<User> findLatestUser() throws SQLException;
     *
     * // At most one match (throws DuplicateResultException if more than one matches; null if none)
     * @Query(value = "SELECT * FROM users WHERE id = :id", op = QueryOperation.findOnlyOne)
     * User getUserById(@Bind("id") Long id) throws SQLException;
     *
     * // An Abacus Stream return type makes the framework stream automatically
     * @Query(value = "SELECT * FROM large_table", fetchSize = 1000)
     * com.landawn.abacus.util.stream.Stream<AuditRecord> streamAllRecords();
     *
     * // Explicit update operation
     * @Query(value = "DELETE FROM audit_logs WHERE created_date < :cutoff", op = QueryOperation.update)
     * int purgeOldLogs(@Bind("cutoff") Date cutoff) throws SQLException;
     * }</pre>
     *
     * <p>When to specify explicitly:</p>
     * <ul>
     *   <li>For existence checks: use {@code QueryOperation.exists} for performance</li>
     *   <li>For scalar aggregates: use {@code QueryOperation.queryForSingle}</li>
     *   <li>When you need strict validation: use {@code QueryOperation.findOnlyOne}</li>
     *   <li>For large result sets: return an Abacus {@link com.landawn.abacus.util.stream.Stream}
     *       with an appropriate fetch size (the framework streams automatically)</li>
     * </ul>
     *
     * <p>Note: In most cases, {@link QueryOperation#DEFAULT} is sufficient as the framework intelligently
     * determines the appropriate operation based on the SQL statement type and method return type.</p>
     *
     * @return the operation type, defaults to {@link QueryOperation#DEFAULT}
     * @see QueryOperation
     */
    QueryOperation op() default QueryOperation.DEFAULT;

    /**
     * Indicates whether the SQL statement is a stored procedure call.
     * When {@code true}, the framework treats the SQL as a callable statement
     * and handles input/output parameters accordingly.
     * A single unannotated {@link java.util.Map} parameter supplies callable parameter names as its keys
     * (unless {@link #collectionAsSingleParameter()} is {@code true}, in which case it is bound as one value).
     * Both these keys and {@link Bind @Bind} names use the JDBC driver's named setters.
     * Even with {@code ?} markers, each {@code @Bind} must resolve to a distinct, nonblank name.
     * A single bean, record or {@link com.landawn.abacus.util.EntityId} parameter cannot supply procedure
     * parameters in positional {@code ?} SQL and causes DAO initialization to throw {@link UnsupportedOperationException}
     * even when {@link #collectionAsSingleParameter()} is {@code true} or {@code @Bind} is present; in named-parameter
     * procedure SQL it can be bound as one value via {@code @Bind} or {@link #collectionAsSingleParameter()}, and
     * without either of them it also causes DAO initialization to throw {@link UnsupportedOperationException}.
     * Otherwise (no {@code @Bind}, no {@code Map}) the IN values are bound to positions {@code 1..n} in
     * method-parameter order, regardless of the positions declared by {@link OutParameter#position()}, so
     * OUT-only positions must follow every IN position. Likewise, with {@link #injectCurrentTimeParameters()} the
     * system-time markers ({@code :now}, {@code :sysTime}, {@code :sysDate}) of named procedure SQL must follow every
     * position filled this way (or bind the IN values with {@code @Bind}); a system-time marker among those positions
     * causes DAO initialization to throw {@link UnsupportedOperationException}. When the number of those positions is
     * only known per call (a single {@code Collection} or reference array argument without {@link #collectionAsSingleParameter()},
     * or the rows of a variable-width {@link #batch()} call, which are always bound by position), only other
     * system-time markers and registered OUT parameters may follow the first system-time marker.
     * {@code collectionAsSingleParameter} binds only one fixed position, so another input marker may follow a clock
     * marker in that layout. An argument or batch row that reaches a system-time position
     * causes {@link IllegalArgumentException} before statement preparation. Layouts determined by SQL fragments
     * are also checked at invocation time.
     *
     * <p>Inline callable SQL retains its marker spelling. For a call loaded by SQL id, the mapper
     * supplies JDBC {@code ?} markers. With {@link #fragmentsContainNamedParameters()} enabled,
     * the proxy expands the original template before converting markers, so a named parameter
     * introduced by a fragment can coexist with one in the template. Driver support for named
     * callable setters is required for {@link Bind} and {@link #injectCurrentTimeParameters()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stored procedure call with an output parameter (positional binding to match the '?' placeholders).
     * // Registered OUT parameters are surfaced through Jdbc.OutParamResult with
     * // op = QueryOperation.executeAndGetOutParameters (or op = QueryOperation.DEFAULT, which infers
     * // executeAndGetOutParameters when the declared return type is Jdbc.OutParamResult; OUT parameters
     * // are not returned as the method result directly).
     * @Query(value = "{call calculate_bonus(?, ?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
     * @OutParameter(position = 3, sqlType = Types.DECIMAL)  // bonus (OUT)
     * Jdbc.OutParamResult calculateBonus(long employeeId, int performanceScore) throws SQLException;
     *
     * // BigDecimal bonus = dao.calculateBonus(1L, 95).getOutParamValue(3);
     * }</pre>
     *
     * <p>When to use:</p>
     * <ul>
     *   <li>Calling stored procedures or functions in the database</li>
     *   <li>When the SQL syntax follows the callable statement format (e.g., {@code {call procedure_name(?, ?)}})</li>
     *   <li>When using output parameters that need to be registered and retrieved</li>
     * </ul>
     *
     * <p><b>Procedure-only features:</b> {@link OutParameter @OutParameter}/{@link OutParameters @OutParameters}
     * and the {@link QueryOperation#listAll}, {@link QueryOperation#queryAll}, {@link QueryOperation#streamAll}
     * and {@link QueryOperation#executeAndGetOutParameters} operations all require {@code procedure = true};
     * using any of them while this element is {@code false} fails DAO initialization with
     * {@code UnsupportedOperationException}. Conversely, {@link BindList @BindList} is <em>not</em> supported
     * on a procedure call, also failing with {@code UnsupportedOperationException}.</p>
     *
     * <p>The same ownership rules apply to procedure results with or without OUT parameters. Free
     * any {@link java.sql.Array} and {@link java.sql.SQLXML} handles returned in the
     * {@link com.landawn.abacus.jdbc.Jdbc.OutParamResult}, including materialized cursor cells.
     * These handles also prevent caching. If reading another output fails or an after-invocation
     * handler rejects the result, the proxy frees query-owned handles and preserves inputs.
     * A handle shared by a result row and an OUT value is released once.</p>
     *
     * @return {@code true} if the SQL is a stored procedure call; {@code false} (default) otherwise
     * @see OutParameter
     * @see OutParameters
     */
    boolean procedure() default false;

    /**
     * Enables JDBC batching. When {@code true}, the DAO binds each element of the input collection as one parameter set
     * for the same SQL statement. It submits up to {@link #batchSize()} parameter sets per JDBC batch.
     * The driver decides how to send each batch to the database.
     *
     * <p>Basic batch insert examples:</p>
     * <pre>{@code
     * // Batch insert with entity list: the single Collection parameter supplies one entity per batch row
     * @Query(value = "INSERT INTO users (name, email, status) " +
     *               "VALUES (:name, :email, :status)",
     *        batch = true)
     * List<Long> batchInsertUsers(List<User> users) throws SQLException;
     * // Returns the generated keys (or declare void if they are not needed)
     * }</pre>
     *
     * <p>Batch update/delete examples:</p>
     * <pre>{@code
     * // Batch update with entity list
     * @Query(value = "UPDATE users SET status = :status WHERE id = :id",
     *        batch = true)
     * int batchUpdateStatus(List<User> users) throws SQLException;
     * // Returns the sum of positive row counts reported by the driver
     *
     * // Batch delete: for positional SQL each element of the Collection is one row's value
     * // (or an Object[]/List of values for multi-parameter SQL)
     * @Query(value = "DELETE FROM temp_records WHERE id = ?",
     *        batch = true)
     * int batchDelete(List<Long> ids) throws SQLException;
     * }</pre>
     *
     * <p>Advanced batch examples:</p>
     * <pre>{@code
     * // Large batch with custom batch size
     * @Query(value = "INSERT INTO event_log (timestamp, event_type, data) " +
     *               "VALUES (:timestamp, :eventType, :data)",
     *        batch = true, batchSize = 1000)
     * void batchLogEvents(List<EventLog> events) throws SQLException;
     * // Submits up to 1000 records per JDBC batch
     *
     * // Batch with timeout for large operations; the optional second int parameter
     * // overrides batchSize() at call time (0 falls back to the default batch size)
     * @Query(value = "INSERT INTO historical_data (date, metric, value) " +
     *               "VALUES (:date, :metric, :value)",
     *        batch = true, queryTimeoutSeconds = 300)
     * void importHistoricalData(List<HistoricalData> rows, int batchSize) throws SQLException;
     * }</pre>
     *
     * <p>Return type requirements:</p>
     * <ul>
     *   <li>Batch INSERT: {@code void}/{@code Void}, or {@code List<ID>} to receive the generated keys</li>
     *   <li>Batch UPDATE/DELETE: {@code int}/{@code Integer}, {@code long}/{@code Long},
     *       {@code boolean}/{@code Boolean} or {@code void}/{@code Void} — positive affected-row counts are summed
     *       across all batch rows (a per-row {@code int[]} result is not supported). JDBC sentinel
     *       values such as {@link java.sql.Statement#SUCCESS_NO_INFO} do not contribute to the sum;
     *       a boolean result reports whether that sum is positive, so it can be {@code false} even when
     *       the driver reports successful execution without row counts.</li>
     * </ul>
     *
     * <p>Batch INSERT checks generated keys across the entire call. If any key is set, the key list retains
     * every returned position, including null or zero keys in other chunks. For an insert of DAO entities
     * into their own table, a key count mismatch or a list of only unset keys leaves the entities' IDs
     * unchanged and returns their existing IDs. Other inserts return the keys in driver order or an empty
     * list if all are unset. For multiple rows, a failed conversion to the declared key type rolls back
     * the batch. An INSERT that omits the ID property can assign the returned key without first
     * comparing it with an unassigned ID. Recording rollback state can still read the original ID.</p>
     *
     * <p>Batch UPDATE and DELETE throw {@link ArithmeticException} if the sum across all chunks exceeds
     * {@link Long#MAX_VALUE}, or exceeds {@link Integer#MAX_VALUE} for an {@code int} or {@code Integer}
     * result. For multiple input rows the DAO checks the total before committing its transaction, so an
     * overflow rolls back the batch. A single row can execute in auto-commit mode.</p>
     *
     * <p>Parameter requirements:</p>
     * <ul>
     *   <li>Exactly one {@code Collection} parameter supplies the rows, one element per batch row.
     *       With named SQL, entities and maps bind properties by name. Reference arrays (including {@code T[]}) and
     *       collections supply values in parameter order unless {@link #collectionAsSingleParameter()}
     *       is enabled. A single value can also supply a row. A procedure batch can mix these row shapes.
     *       Each scalar (including {@code null}) supplies one position, and each collection or reference
     *       array supplies its elements in order, independently of the batch size. With
     *       {@code collectionAsSingleParameter = true} every row supplies just one value. The DAO takes a shallow snapshot of
     *       the rows and any {@link SqlFragmentList} arguments before routing or expanding the SQL.
     *       Keep the row objects and fragment elements stable during execution.</li>
     *   <li>For an INSERT that can write generated IDs back to DAO entities, a batch declared to hold
     *       entities or containing any DAO entity must consist entirely of non-null DAO entities. Mixing
     *       entities with maps or other rows fails before any chunk executes. The DAO uses the
     *       collection's declared element type, including a method type variable's collection bound.
     *       The original rows receive any generated IDs in encounter order.</li>
     *   <li>An optional second {@code int} parameter overrides {@link #batchSize()} at call time</li>
     *   <li>No other statement parameters are supported; {@link SqlFragment} and {@link SqlFragmentList}
     *       parameters may additionally supply SQL text shared by the batch</li>
     *   <li>A {@code null} or empty batch {@code Collection} executes no statement: a batch INSERT
     *       returns nothing for {@code void}, {@code null} for {@code Void}, or an empty list for a list return type.
     *       A batch UPDATE/DELETE reports
     *       {@code 0} ({@code false} for a boolean return type, {@code null} for {@code Void})</li>
     * </ul>
     *
     * <p>A batch method whose statement parameters do not have that exact shape, or that carries a
     * {@link BindList @BindList} parameter (the {@code Collection} already supplies the batch rows and
     * cannot also be expanded into {@code IN}-clause placeholders), fails DAO initialization with
     * {@code UnsupportedOperationException}. So does a batch method whose statement is executed as a query
     * (a SELECT, or a procedure call that is not executed as an update): batching applies only to INSERT,
     * UPDATE/DELETE and procedures executed as updates.</p>
     *
     * <p>Choose a {@link #batchSize()} with the target driver and realistic input. Larger batches
     * can reduce network traffic at the cost of additional buffering.</p>
     *
     * <p>Error handling:</p>
     * <ul>
     *   <li>If a batch item fails, the driver may report partial execution. The proxy starts or joins
     *       a transaction for INSERT and UPDATE/DELETE batches of more than one element, so the batch is rolled back.</li>
     *   <li>Use {@link Transactional} to include the batch in a larger unit of work</li>
     *   <li>Validate data before batching to minimize mid-batch failures</li>
     * </ul>
     *
     * <p>Best practices:</p>
     * <ul>
     *   <li>Use batch operations for bulk data loading and imports</li>
     *   <li>Set appropriate {@link #batchSize()} based on your data and environment</li>
     *   <li>Use {@link #queryTimeoutSeconds()} for long-running batch operations</li>
     *   <li>Monitor memory usage with large batches</li>
     *   <li>Consider using transactions to ensure all-or-nothing semantics</li>
     *   <li>Validate that each batch row supplies every SQL parameter required by the statement</li>
     * </ul>
     *
     * @return {@code true} for batch operations; {@code false} (default) for single operations
     * @see #batchSize()
     */
    boolean batch() default false;

    /**
     * Controls whether the sole statement argument is bound once as a single JDBC value.
     * For a variable-length {@code IN} list, leave this option disabled and use {@link BindList}.
     * Enabling both fails DAO creation with {@code UnsupportedOperationException}.
     *
     * <p>Default behavior ({@code collectionAsSingleParameter = false}):</p>
     * <ul>
     *   <li>A sole, unannotated {@code Collection} or reference array used with positional
     *       {@code ?} SQL supplies the individual positional values; primitive arrays are passed
     *       as one value unless expanded explicitly with {@link BindList}</li>
     *   <li>A sole, unannotated {@code Map}, bean, record, or {@link com.landawn.abacus.util.EntityId}
     *       supplies named-parameter values from its entries or properties rather than being bound as a
     *       single value</li>
     *   <li>For batch operations, the outer collection supplies the rows to process</li>
     * </ul>
     *
     * <p>When {@code collectionAsSingleParameter = true}:</p>
     * <ul>
     *   <li>The sole statement argument &mdash; whether a {@code Collection}, array, {@code Map}, bean,
     *       record, or {@link com.landawn.abacus.util.EntityId} (except a bean, record, or {@code EntityId}
     *       in positional {@code ?} stored-procedure SQL, which is still rejected; see {@link #procedure()})
     *       &mdash; is bound once, the same way as
     *       {@code AbstractQuery.setObject(int, Object)}: through the Abacus {@code Type} of its runtime
     *       class. It is bound to its {@code @Bind} name if it has one (named SQL or a stored-procedure
     *       call). Otherwise, with positional ({@code ?}) SQL or on a stored-procedure call,
     *       it is bound to parameter 1, and with named SQL by the name of the SQL's only named parameter, at
     *       every occurrence of that parameter;
     *       the reserved system-time parameters do not count when {@link #injectCurrentTimeParameters()} is
     *       enabled, and any other number of named parameters fails DAO initialization with
     *       {@code UnsupportedOperationException} (with {@link #fragmentsContainNamedParameters()} and fragment
     *       parameters, the call fails with {@code IllegalArgumentException} once the expanded SQL is known, before
     *       a connection is obtained or any statement is prepared; a batch call also before a transaction scope
     *       begins, also for an empty batch)</li>
     *   <li>The default type for a Java array or collection binds the value's text form with
     *       {@code PreparedStatement.setString}, for example {@code ["a", "b"]} for
     *       {@code new String[] { "a", "b" }}; it is not converted to a database-native {@code ARRAY}.
     *       A {@code byte[]} or {@code Byte[]} is the exception: it is bound as binary data with
     *       {@code PreparedStatement.setBytes}</li>
     * </ul>
     *
     * <p>Common use cases:</p>
     * <pre>{@code
     * // Store the array's text form in one column instead of spreading it over several placeholders
     * @Query(value = "UPDATE configs SET options = ? WHERE name = 'default'",
     *        collectionAsSingleParameter = true)
     * int updateDefaultConfigOptions(String[] options) throws SQLException;
     * // updateDefaultConfigOptions(new String[] { "a", "b" }) binds the single string ["a", "b"]
     *
     * // Batch: each List element is bound as one value instead of supplying one row's values
     * @Query(value = "INSERT INTO tag_sets (tags) VALUES (?)", batch = true, collectionAsSingleParameter = true)
     * void insertTagSets(List<List<String>> tagSets) throws SQLException;
     * }</pre>
     *
     * <p>Contrast with default behavior:</p>
     * <pre>{@code
     * // Default: a sole array (or Collection) supplies one value per positional placeholder
     * @Query(value = "SELECT * FROM users WHERE id = ? OR manager_id = ?")
     * List<User> findByIdOrManager(Long[] ids) throws SQLException;   // ids[0] -> 1st ?, ids[1] -> 2nd ?
     *
     * // Variable-length IN expansion is a separate @BindList feature
     * @Query(value = "SELECT * FROM users WHERE id IN ({ids})")
     * List<User> findByIds(@BindList("ids") List<Long> ids) throws SQLException;
     * // Becomes: SELECT * FROM users WHERE id IN (?, ?, ?, ...)
     * }</pre>
     *
     * <p>Important notes:</p>
     * <ul>
     *   <li>The parameter must be the method's only statement/query parameter, apart from an
     *       optional {@code int} batch-size argument for batch methods; fragment and other
     *       framework-recognized auxiliary parameters are not statement parameters. Setting this
     *       element on a method with any other number of statement parameters fails DAO initialization
     *       with {@code UnsupportedOperationException}</li>
     *   <li>For batch methods, each element of the batch collection is bound as one value, even when the
     *       element is itself a collection or array: at parameter 1 with positional SQL or on a stored-procedure
     *       call, and by the name of the only named parameter (as above; {@code @Bind} is rejected on batch
     *       methods) with named SQL, so the injected system-time parameters are still set for every row.
     *       Procedure batches also pass the original element to its registered JDBC type. Keep each element
     *       stable during execution. Only the outer collection is copied in this mode</li>
     *   <li>This option does not call {@code Connection.createArrayOf}; to bind a database-native array,
     *       create the {@link java.sql.Array} yourself and bind it with {@code prepareQuery(...).setArray(...)}</li>
     * </ul>
     *
     * @return {@code true} if the sole statement argument should be bound once as a single value;
     *         {@code false} (default) to use the normal positional/batch decomposition rules
     */
    boolean collectionAsSingleParameter() default false;

    /**
     * Indicates whether the query fragments substituted for {@link SqlFragment}/{@link SqlFragmentList}
     * template variables themselves contain named parameters that must also be parsed and bound.
     *
     * <p>By default ({@code false}), a query whose static SQL declares no named parameters is treated as
     * positional/parameterless and is not parsed as a named query after fragment substitution, while {@code @Bind}
     * names on a named query are validated strictly against the static SQL at DAO initialization time. Set
     * this to {@code true} when a replaced fragment itself introduces named parameters, so the framework
     * treats the method as a named query, re-parses the merged SQL, and binds fragment-supplied parameters
     * as well.</p>
     *
     * <p>Enabling this flag makes the method a named query even when the static SQL declares no named
     * parameter of its own, so its statement parameters follow the named-binding rules of {@link Bind}
     * and names introduced by the fragments are verified after expansion. If the method has no
     * {@code @SqlFragment} or {@code @SqlFragmentList} parameter, the proxy can check all {@code @Bind}
     * names against the static SQL when it creates the DAO. SQL with only positional {@code ?} markers
     * fails DAO initialization with {@code IllegalArgumentException}.</p>
     *
     * <p>For non-batch statements other than procedures, the proxy checks explicit {@code @Bind} names
     * against the expanded SQL before obtaining a connection. Every supplied name must appear, and each
     * marker needs a value. Repeated names share a binding. An unused name or a missing binding fails
     * the call with {@code IllegalArgumentException}. This check also applies when there are only fragments
     * and no statement arguments. Automatically supplied time values count as bindings when enabled.
     * An unannotated bean, record, map or entity ID supplies its values during binding.</p>
     *
     * <p><strong>Note:</strong> This feature is marked as {@link Beta} and may change in future versions.</p>
     *
     * <p>Basic examples:</p>
     * <pre>{@code
     * // Finding records with dynamic conditions containing named parameters
     * @Query(value = "SELECT * FROM promotions WHERE {whereClause}", fragmentsContainNamedParameters = true)
     * List<Promotion> findActivePromotions(@SqlFragment("whereClause") String whereClause,
     *                                      @Bind("minDiscount") int minDiscount) throws SQLException;
     * // Call: dao.findActivePromotions("discount >= :minDiscount AND status = 'ACTIVE'", 10);
     * }</pre>
     *
     * @return {@code true} if template variables defined by {@link SqlFragment} or {@link SqlFragmentList} will be replaced with query fragments
     *         containing named parameters; {@code false} otherwise
     * @see SqlFragment
     * @see SqlFragmentList
     */
    @Beta
    boolean fragmentsContainNamedParameters() default false;

    /**
     * Enables automatic system-time parameter injection for named-parameter queries.
     * When {@code true}, the named parameters {@code :now} and {@code :sysTime} are automatically set to the current
     * system timestamp, and the named parameter {@code :sysDate} is automatically set to the current system date,
     * without requiring any of them to be passed as method parameters. This option applies only to
     * named-parameter SQL (including named stored-procedure calls); it is ignored on positional ({@code ?}) SQL.
     *
     * <p>This feature is useful for:</p>
     * <ul>
     *   <li>Audit logging with automatic timestamp capture</li>
     *   <li>Filtering by current time without manual parameter passing</li>
     *   <li>Time-based record selection (e.g., active records, current events)</li>
     *   <li>Consistency in timestamp usage across operations</li>
     *   <li>Reducing boilerplate code for time-related queries</li>
     * </ul>
     *
     * <p><strong>Note:</strong> This feature is marked as {@link Beta} and may change in future versions.</p>
     *
     * <p>Basic examples:</p>
     * <pre>{@code
     * // Finding currently active records
     * @Query(value = "SELECT * FROM promotions " +
     *               "WHERE start_date <= :sysTime AND end_date >= :sysDate",
     *        injectCurrentTimeParameters = true)
     * List<Promotion> findActivePromotions() throws SQLException;
     * // :sysTime and :sysDate are automatically set to current timestamp and date
     *
     * // Audit logging
     * @Query(value = "INSERT INTO audit_log (action, user_id, timestamp) " +
     *               "VALUES (:action, :userId, :sysTime)",
     *        injectCurrentTimeParameters = true)
     * void logAction(@Bind("action") String action, @Bind("userId") Long userId) throws SQLException;
     *
     * // Updating with timestamp
     * @Query(value = "UPDATE users SET last_login = :sysTime WHERE id = :id",
     *        injectCurrentTimeParameters = true)
     * int updateLastLogin(@Bind("id") Long id) throws SQLException;
     * }</pre>
     *
     * <p>Advanced examples:</p>
     * <pre>{@code
     * // Complex time-based filtering
     * @Query(value = "SELECT e.* FROM events e " +
     *               "WHERE e.start_time <= :sysTime " +
     *               "  AND e.end_time >= :sysTime " +
     *               "  AND e.category = :category",
     *        injectCurrentTimeParameters = true)
     * List<Event> findCurrentEvents(@Bind("category") String category) throws SQLException;
     *
     * // Combining with other parameters
     * @Query(value = "SELECT * FROM subscriptions " +
     *               "WHERE user_id = :userId " +
     *               "  AND start_date <= :sysTime " +
     *               "  AND (end_date IS NULL OR end_date >= :sysTime)",
     *        injectCurrentTimeParameters = true)
     * List<Subscription> findActiveSubscriptions(@Bind("userId") Long userId) throws SQLException;
     *
     * // Data archival based on current time
     * @Query(value = "INSERT INTO archive_logs " +
     *               "SELECT *, :sysTime as archived_at FROM logs " +
     *               "WHERE created_date < :cutoffDate",
     *        injectCurrentTimeParameters = true)
     * void archiveOldLogs(@Bind("cutoffDate") Date cutoffDate) throws SQLException;
     *
     * // Scheduled task execution tracking
     * @Query(value = "UPDATE scheduled_tasks " +
     *               "SET last_run = :sysTime, run_count = run_count + 1 " +
     *               "WHERE task_id = :taskId",
     *        injectCurrentTimeParameters = true)
     * int updateTaskExecution(@Bind("taskId") String taskId) throws SQLException;
     * }</pre>
     *
     * <p>Multiple timestamp usage:</p>
     * <pre>{@code
     * // Using :sysTime multiple times in the same query
     * @Query(value = "INSERT INTO user_sessions (user_id, created_at, last_activity) " +
     *               "VALUES (:userId, :sysTime, :sysTime)",
     *        injectCurrentTimeParameters = true)
     * void createSession(@Bind("userId") Long userId) throws SQLException;
     *
     * // Combining automatic and manual timestamps
     * @Query(value = "SELECT * FROM bookings " +
     *               "WHERE booking_date >= :startDate " +
     *               "  AND booking_date <= :sysDate",
     *        injectCurrentTimeParameters = true)
     * List<Booking> findBookingsSince(@Bind("startDate") Date startDate) throws SQLException;
     * }</pre>
     *
     * <p>Important considerations:</p>
     * <ul>
     *   <li>The system-time parameters ({@code :now}, {@code :sysTime}, {@code :sysDate}) derive from
     *       one clock reading per execution. A batch captures a separate reading for each row,
     *       so timestamps may differ between rows.</li>
     *   <li>The value is obtained from the application server's system time, not the database server</li>
     *   <li>For database server time, use SQL functions like {@code CURRENT_TIMESTAMP} or {@code NOW()} instead</li>
     *   <li>The timestamp format and precision depend on the database column type and JDBC driver</li>
     *   <li>Applies only to named-parameter SQL (ignored on positional {@code ?} SQL)</li>
     *   <li>Explicitly binding a reserved name with {@code @Bind("now")}, {@code @Bind("sysTime")}, or
     *       {@code @Bind("sysDate")} (or a Java parameter of those names when {@code @Bind} is empty) on a
     *       named query fails DAO creation with {@code UnsupportedOperationException}</li>
     *   <li>For an unannotated bean, record, {@code Map} or {@code EntityId}, the injected value
     *       takes precedence over a property or key named {@code now}, {@code sysTime} or {@code sysDate}
     *       when binding the statement. The proxy leaves the caller's object unchanged.</li>
     * </ul>
     *
     * <p>When not to use this feature:</p>
     * <ul>
     *   <li>When you need explicit control over the timestamp value</li>
     *   <li>When you need database server time instead of application time</li>
     *   <li>When the timestamp should be passed in from external sources</li>
     *   <li>When you need different timestamps for different parts of a complex operation</li>
     * </ul>
     *
     * @return {@code true} to automatically inject current timestamp as {@code :sysTime} or {@code :now},
     *         and current date as {@code :sysDate}, without requiring them as method parameters;
     *         {@code false} (default) for no automatic injection
     */
    @Beta
    boolean injectCurrentTimeParameters() default false;

    /**
     * Sets the statement timeout in seconds. The proxy forwards non-negative values to
     * {@link java.sql.Statement#setQueryTimeout(int)}. Zero disables the statement timeout and a
     * negative value leaves it unchanged. A {@link com.landawn.abacus.query.SqlMapper#TIMEOUT}
     * attribute on an externally mapped statement takes precedence.
     *
     * <p>The driver controls cancellation timing and reports failures through
     * {@link java.sql.SQLException}. This setting gives no deadline for obtaining a connection
     * or for completing all statements and callbacks in a DAO method.</p>
     *
     * <pre>{@code
     * @Query(value = "SELECT * FROM users WHERE id = :id", queryTimeoutSeconds = 2)
     * User getUserById(@Bind("id") Long id) throws SQLException;
     * }</pre>
     *
     * @return the statement timeout in seconds, or a negative value (default {@code -1})
     *         to leave it unchanged
     */
    int queryTimeoutSeconds() default -1;

    /**
     * Sets a row-count hint for {@link java.sql.Statement#setFetchSize(int)}. A
     * {@link com.landawn.abacus.query.SqlMapper#FETCH_SIZE} attribute on an externally mapped
     * SQL entry takes precedence over this value.
     *
     * <p>Only positive values are forwarded. With the default {@code -1} or a value of {@code 0},
     * the DAO may still set an operation-specific hint, such as one row for a first-result query
     * or two rows for a uniqueness check. These automatic hints respect a known positive statement
     * row limit and are skipped if unsupported. Explicit positive settings go to the driver unchanged,
     * and a rejected setting fails the call. To request a driver-specific negative fetch size, configure
     * a prepared query directly.</p>
     *
     * <p>The driver can adjust or ignore the hint. A larger fetch may reduce network traffic
     * while increasing buffering. It does not limit the total rows returned or guarantee a server-side
     * cursor. A {@code List} retains every mapped row regardless of fetch size. For incremental
     * processing, consume an Abacus stream in a try-with-resources block.</p>
     *
     * <pre>{@code
     * @Query(value = "SELECT * FROM event_log ORDER BY id", fetchSize = 500)
     * com.landawn.abacus.util.stream.Stream<Event> streamEvents();
     * }</pre>
     *
     * @return the fetch size in rows, or a non-positive value to leave the choice to the DAO and driver
     */
    int fetchSize() default -1;

    /**
     * Limits the number of parameter sets submitted in each JDBC batch when {@link #batch()} is enabled.
     * For example, a batch size of 500 divides 1,200 input rows into groups of 500, 500 and 200.
     * The driver may send multiple requests for a group, so the group count does not determine
     * the number of network round trips.
     *
     * <p>All groups of a multi-row batch share one transaction. Smaller batches can reduce driver
     * buffering without changing the transaction boundary. The DAO retains one reference per
     * input row across the whole call. Generated keys and entity-ID snapshots needed for
     * rollback can also grow with the full input size.</p>
     *
     * <p>A {@link com.landawn.abacus.query.SqlMapper#BATCH_SIZE} attribute on an externally mapped SQL entry overrides this value, and
     * an optional second {@code int} statement parameter overrides both at invocation time.
     * A resolved value of zero uses {@link JdbcUtil#DEFAULT_BATCH_SIZE}; a negative value fails
     * the invocation with {@code IllegalArgumentException}.</p>
     *
     * <pre>{@code
     * @Query(value = "INSERT INTO users (name, email) VALUES (:name, :email)",
     *        batch = true, batchSize = 500)
     * void insertUsers(List<User> users) throws SQLException;
     *
     * @Query(value = "DELETE FROM staging WHERE batch_id = ?", batch = true)
     * int deleteBatches(List<Long> batchIds, int batchSize) throws SQLException;
     * }</pre>
     *
     * @return the maximum number of items per batch, defaulting to {@value JdbcUtil#DEFAULT_BATCH_SIZE}
     * @see #batch()
     * @see JdbcUtil#DEFAULT_BATCH_SIZE
     */
    int batchSize() default JdbcUtil.DEFAULT_BATCH_SIZE;

}
