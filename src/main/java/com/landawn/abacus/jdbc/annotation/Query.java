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
 * initialization with {@code UnsupportedOperationException}.</p>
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
 * <p>An INSERT method whose sole statement argument (each element of the batch for {@link #batch()}) may be the
 * DAO entity, judged from the parameter's declared type, uses the generated-key path regardless of {@link #op()}
 * and, when inserting into the DAO's own table, returns and writes back the entity's id. An entity used as parameters
 * for another destination retains its original ID; that destination's key is converted to the declared return type.
 * Such a non-batch INSERT method may return {@code void}, the DAO ID type (or a
 * supertype capable of holding that ID), or {@link com.landawn.abacus.util.u.Optional Optional&lt;ID&gt;}; a
 * return type narrower than the DAO ID type is rejected during DAO creation because a generated ID could not be
 * returned safely. Such a batch INSERT may return {@code void} or {@code List<ID>}; raw lists and incompatible
 * element types are rejected. The ID type is the one declared by a {@code CrudDao}; for a DAO that declares none
 * it is the entity's id property type ({@link com.landawn.abacus.util.EntityId EntityId} for a composite id).
 * An INSERT whose statement argument cannot be the DAO entity (e.g. scalar arguments for the entity's table or an audit
 * table) keeps any return type and returns the generated key converted to it (a batch
 * INSERT returns the keys as a {@code List}); when it returns {@code void}, no generated keys are requested.
 * Generated-key column selection follows the resolved INSERT destination, including SQL fragments: an INSERT into the
 * DAO's target table requests its ID columns by name even with scalar arguments. For another destination whose key is
 * returned, a single primary-key column is selected only if JDBC reports it as auto-incremented or generated. Otherwise,
 * complete column metadata must identify exactly one identity column, or (when there are no identities) exactly one
 * generated column. Column metadata is looked up using the stored table identifiers returned by primary-key metadata,
 * so case-insensitive SQL names can differ from the stored spelling without conflating distinct quoted tables.
 * Defaults alone do not establish generation: the caller may have supplied that value. Unknown or
 * ambiguous generation metadata for a known primary key, and composite primary keys, are rejected before execution.
 * If primary-key metadata cannot identify a key, the driver's generated-key result
 * must have exactly one column. Multiple returned columns cause {@code SQLException} rather than guessing which is the
 * key. That fallback check happens after execution: an auto-committed single INSERT may already be stored, while a
 * multi-row batch rolls back. Use {@link JdbcUtil#prepareQuery(java.sql.Connection, String, String[])} with explicit key
 * columns when automatic selection is unsuitable. Other-table keys are read independently of the DAO's ID type or
 * custom ID extractor, and converted to the declared return type (the element type for {@code Optional} or {@code List});
 * unset-key checks likewise use that returned value. Inserts into the DAO's own table retain its ID extraction.
 * On a DAO whose entity class has no id property, every INSERT method must return {@code void}. Each of
 * those return-type rules is enforced at DAO creation and a violation fails with
 * {@code UnsupportedOperationException}.</p>
 *
 * <p>A query method may return {@code void} (or {@code Void}) when it runs only for its side effect, for example
 * {@code SELECT ... FOR UPDATE}: the statement is executed, its rows are read to the end and discarded (with
 * {@code findOnlyOne}/{@code queryForUnique} semantics, more than one row still fails with
 * {@code DuplicateResultException}). Lazy results are supported only through the Abacus
 * {@link com.landawn.abacus.util.stream.Stream}; a {@code java.util.stream} stream, an {@code Iterator}, a
 * {@code Seq} or another Abacus stream type (e.g. {@code IntStream}) as the return type fails DAO initialization
 * with {@code UnsupportedOperationException}.</p>
 *
 * <p>Method parameters are bound to named parameters in the SQL through {@link Bind}.
 * Variable-length lists use the separate {@link BindList} curly-brace template expansion and cannot
 * be mixed with the named-parameter binding rules. Stored-procedure {@code OUT} parameters are
 * declared with {@link OutParameter} / {@link OutParameters}; template placeholders are filled with
 * {@link SqlFragment} / {@link SqlFragmentList}.</p>
 *
 * <p><b>&#9888; Warning:</b> A method returning a stream transfers ownership of its JDBC resources to
 * the caller. Consume it in try-with-resources or close it explicitly. Database failures raised while
 * the stream is consumed are reported as unchecked SQL exceptions.</p>
 *
 * <p><b>&#9888; Warning:</b> SQL fragments are textual substitutions, not bind parameters. Never place
 * untrusted input in a fragment; validate against an application-controlled allowlist. Fetch size and
 * query timeout are JDBC driver hints and may be ignored or interpreted differently by a driver.</p>
 *
 * <p><b>Batch transactions:</b> an INSERT or UPDATE/DELETE batch of more than one element runs in a
 * transaction started or joined by the proxy (participating in a Spring-managed transaction that owns
 * the data source), split into chunks of {@link #batchSize()}; this also covers a batch that fits in
 * one chunk, so that a partially executed batch is rolled back. A batch of one element runs without
 * a transaction of its own.</p>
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
 *     // (Stream-returning methods must NOT declare 'throws SQLException')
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
     * (across {@code value} and {@link #id()}) fails DAO initialization &mdash; with
     * {@link IllegalArgumentException} when both {@code value} and {@link #id()} are supplied, or with
     * {@code UnsupportedOperationException} when multiple entries are declared on an abstract method.
     * When the annotated method is a {@code default} method whose last parameter is a {@code String[]}, all
     * entries from {@code value} and {@link #id()} are collected, dereferenced through the SQL mapper if
     * applicable, and passed to that {@code String[]} parameter at runtime. The caller must leave that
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
     * used instead of the literal text.</p>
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
     * (across {@link #value()} and {@code id}) fails DAO initialization &mdash; with
     * {@link IllegalArgumentException} when both {@link #value()} and {@code id} are supplied, or with
     * {@code UnsupportedOperationException} when multiple entries are declared on an abstract method.
     * When the annotated method is a {@code default} method whose last parameter is a {@code String[]}, all
     * entries from {@link #value()} and {@code id} are collected, dereferenced through the SQL mapper if
     * applicable, and passed to that {@code String[]} parameter at runtime. The caller must leave that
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
     *       {@code UnsupportedOperationException}</li>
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
     * A single {@link java.util.Map} parameter is supported: its keys are callable parameter names,
     * bound through the JDBC driver's named setters rather than colon-style SQL placeholders.
     * A single bean, record or {@link com.landawn.abacus.util.EntityId} parameter cannot supply procedure
     * parameters and causes DAO initialization to throw {@link UnsupportedOperationException}, including when it is
     * annotated with {@code @Bind} in positional ({@code ?}) SQL. Only in named-parameter SQL can such an object be
     * bound as one value, through {@code @Bind} or {@link #collectionAsSingleParameter()}.
     * Otherwise (no {@code @Bind}, no {@code Map}) the IN values are bound to positions {@code 1..n} in
     * method-parameter order, regardless of the positions declared by {@link OutParameter#position()}, so
     * OUT-only positions must follow every IN position.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stored procedure call with an output parameter (positional binding to match the '?' placeholders).
     * // Registered OUT parameters are surfaced through Jdbc.OutParamResult with
     * // op = QueryOperation.executeAndGetOutParameters (they are not returned as the method result directly).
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
     * @return {@code true} if the SQL is a stored procedure call; {@code false} (default) otherwise
     * @see OutParameter
     * @see OutParameters
     */
    boolean procedure() default false;

    /**
     * Indicates whether this query should be executed as a batch operation.
     * When {@code true}, the method should accept collection-type parameters and execute the query
     * multiple times with different parameter sets in a single batch for better performance.
     *
     * <p>Batch operations significantly improve performance when executing the same SQL statement
     * multiple times with different parameters by:</p>
     * <ul>
     *   <li>Reducing network round trips to the database</li>
     *   <li>Allowing the database to optimize execution plans</li>
     *   <li>Minimizing parsing and compilation overhead</li>
     *   <li>Enabling better resource utilization</li>
     * </ul>
     *
     * <p>When to use batch operations:</p>
     * <ul>
     *   <li>Inserting multiple records (most common use case)</li>
     *   <li>Updating multiple records with different values</li>
     *   <li>Deleting multiple records based on different criteria</li>
     *   <li>Any scenario where the same SQL runs many times with different parameters</li>
     * </ul>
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
     * // Processes 1000 records per database round trip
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
     *   <li>Batch INSERT: {@code void}, or {@code List<ID>} to receive the generated keys</li>
     *   <li>Batch UPDATE/DELETE: {@code int}/{@code Integer}, {@code long}/{@code Long},
     *       {@code boolean}/{@code Boolean} or {@code void} — positive affected-row counts are summed
     *       across all batch rows (a per-row {@code int[]} result is not supported). JDBC sentinel
     *       values such as {@link java.sql.Statement#SUCCESS_NO_INFO} do not contribute to the sum;
     *       a boolean result reports whether that sum is positive, so it can be {@code false} even when
     *       the driver reports successful execution without row counts.</li>
     * </ul>
     *
     * <p>Parameter requirements:</p>
     * <ul>
     *   <li>Exactly one {@code Collection} parameter supplies the batch rows: entities/Maps
     *       (or single values/{@code Object[]}/{@code List} rows) whose properties bind to the
     *       named parameters, one element per batch row</li>
     *   <li>An optional second {@code int} parameter overrides {@link #batchSize()} at call time</li>
     *   <li>No other statement parameters are supported; {@link SqlFragment} and {@link SqlFragmentList}
     *       parameters may additionally supply SQL text shared by the batch</li>
     *   <li>A {@code null} or empty batch {@code Collection} executes no statement: a batch INSERT
     *       returns an empty list and a batch UPDATE/DELETE reports {@code 0} ({@code false} for a
     *       boolean return type)</li>
     * </ul>
     *
     * <p>A batch method whose statement parameters do not have that exact shape, or that carries a
     * {@link BindList @BindList} parameter (the {@code Collection} already supplies the batch rows and
     * cannot also be expanded into {@code IN}-clause placeholders), fails DAO initialization with
     * {@code UnsupportedOperationException}. So does a batch method whose statement is executed as a query
     * (a SELECT, or a procedure call that is not executed as an update): batching applies only to INSERT,
     * UPDATE/DELETE and procedures executed as updates.</p>
     *
     * <p>Performance considerations:</p>
     * <ul>
     *   <li>Use {@link #batchSize()} to control how many items are sent per database round trip</li>
     *   <li>Larger batch sizes reduce round trips but increase memory usage</li>
     *   <li>Optimal batch size depends on network latency, row size, and database configuration</li>
     *   <li>Consider database transaction log size and timeout limits</li>
     *   <li>Measure with the target driver and database; batching benefits vary with row size,
     *       network latency, and driver rewrite behavior</li>
     * </ul>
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
     * Controls whether the sole statement argument is bound once as a single JDBC value instead of
     * being decomposed by the DAO proxy. This flag does not rewrite the SQL and does not expand a
     * variable-length {@code IN} list; use {@link BindList} for that purpose.
     *
     * <p>Default behavior ({@code collectionAsSingleParameter = false}):</p>
     * <ul>
     *   <li>A sole, unannotated {@code Collection} or reference array used with positional
     *       {@code ?} SQL supplies the individual positional values; primitive arrays are passed
     *       as one value unless expanded explicitly with {@link BindList}</li>
     *   <li>For batch operations, the outer collection supplies the rows to process</li>
     * </ul>
     *
     * <p>When {@code collectionAsSingleParameter = true}:</p>
     * <ul>
     *   <li>The argument is bound once, the same way as {@code AbstractQuery.setObject(int, Object)}: through the
     *       Abacus {@code Type} of its runtime class. It is bound to its {@code @Bind} name if it has one (named SQL
     *       or a stored-procedure call). Otherwise, with positional ({@code ?}) SQL or on a stored-procedure call,
     *       it is bound to parameter 1, and with named SQL by the name of the SQL's only named parameter, at
     *       every occurrence of that parameter;
     *       the reserved system-time parameters do not count when {@link #injectCurrentTimeParameters()} is
     *       enabled, and any other number of named parameters fails DAO initialization with
     *       {@code UnsupportedOperationException} (with {@link #fragmentsContainNamedParameters()} and fragment
     *       parameters, the call fails with {@code IllegalArgumentException} once the expanded SQL is known, before
     *       a connection is obtained or any statement is prepared; a batch call also before a transaction scope
     *       begins, also for an empty batch)</li>
     *   <li>For a Java array or collection that type binds the value's text form with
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
     *   <li>The collection/array must be the method's only statement/query parameter, apart from an
     *       optional {@code int} batch-size argument for batch methods; fragment and other
     *       framework-recognized auxiliary parameters are not statement parameters. Setting this
     *       element on a method with any other number of statement parameters fails DAO initialization
     *       with {@code UnsupportedOperationException}</li>
     *   <li>For batch methods, each element of the batch collection is bound as one value, even when the
     *       element is itself a collection or array: at parameter 1 with positional SQL or on a stored-procedure
     *       call, and by the name of the only named parameter (as above; an {@code @Bind} on the batch collection
     *       is not used) with named SQL, so the injected system-time parameters are still set for every row</li>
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
     * and the bound names are verified against the SQL only after the fragments have been expanded. The
     * static SQL must not rely on positional placeholders: if it declares parameters but none of them is
     * named (only {@code ?} markers), DAO initialization fails with {@code IllegalArgumentException}.</p>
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
     * Enables automatic system-time parameter injection for the query.
     * When {@code true}, the named parameters {@code :now} and {@code :sysTime} are automatically set to the current
     * system timestamp, and the named parameter {@code :sysDate} is automatically set to the current system date,
     * without requiring any of them to be passed as method parameters.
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
     * <p><strong>Note:</strong> This feature is marked as {@code @Beta} and may change in future versions.</p>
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
     *   <li>Cannot manually override the {@code :now}, {@code :sysTime}, or {@code :sysDate} parameters when this is enabled</li>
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
     * Specifies the query timeout in seconds.
     * Non-negative values are passed to {@link java.sql.Statement#setQueryTimeout(int)}; zero disables
     * the statement timeout. The driver
     * determines the exact cancellation timing and the {@link java.sql.SQLException} it reports.
     * A {@link com.landawn.abacus.query.SqlMapper#TIMEOUT} attribute on an externally mapped SQL
     * entry takes precedence over this value.
     *
     * <p>Setting an appropriate timeout is important for:</p>
     * <ul>
     *   <li>Preventing resource exhaustion from long-running queries</li>
     *   <li>Meeting Service Level Agreement (SLA) requirements</li>
     *   <li>Detecting and failing fast on inefficient queries</li>
     *   <li>Protecting the application from database performance issues</li>
     *   <li>Preventing connection pool starvation</li>
     * </ul>
     *
     * <p>Timeout guidelines (in seconds):</p>
     * <ul>
     *   <li>{@code -1} (default) - This annotation leaves the statement timeout unchanged</li>
     *   <li>{@code 0} - No timeout (wait indefinitely - not recommended)</li>
     *   <li>{@code 1-5} - For simple, well-indexed queries that should be very fast</li>
     *   <li>{@code 10-30} - For complex queries with joins or aggregations</li>
     *   <li>{@code 60+} - For batch operations, data migrations, or reporting queries</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Quick lookup that should complete fast
     * @Query(value = "SELECT * FROM users WHERE id = :id", queryTimeoutSeconds = 2)
     * User getUserById(@Bind("id") Long id) throws SQLException;
     *
     * // Complex reporting query
     * @Query(value = "SELECT SUM(amount) FROM sales WHERE sale_month = :month", queryTimeoutSeconds = 60)
     * double getMonthlySalesTotal(@Bind("month") int month) throws SQLException;
     *
     * // Batch operation with generous timeout
     * @Query(value = "INSERT INTO archive SELECT * FROM data WHERE year = :year",
     *        queryTimeoutSeconds = 300)
     * void archiveYearData(@Bind("year") int year) throws SQLException;
     *
     * // External API call timeout
     * @Query(value = "SELECT get_external_data(:param)", queryTimeoutSeconds = 10)
     * String callExternalService(@Bind("param") String param) throws SQLException;
     * }</pre>
     *
     * <p>Best practices:</p>
     * <ul>
     *   <li>Set timeouts based on expected query performance in production</li>
     *   <li>Consider network latency and database load</li>
     *   <li>Use shorter timeouts for user-facing operations</li>
     *   <li>Log timeout exceptions to identify slow queries</li>
     *   <li>Review and optimize queries that frequently time out</li>
     * </ul>
     *
     * <p>Note: The actual timeout behavior depends on the JDBC driver implementation.
     * Some drivers may not support all timeout values or may have their own minimum/maximum limits.</p>
     *
     * @return the timeout in seconds, or {@code -1} to leave the statement timeout unchanged
     */
    int queryTimeoutSeconds() default -1;

    /**
     * Specifies the JDBC fetch size for the query.
     * This controls how many rows the JDBC driver retrieves from the database in each network round trip.
     *
     * <p>The fetch size is a hint to the JDBC driver about the number of rows that should be fetched
     * from the database when more rows are needed. Setting an appropriate fetch size can significantly
     * improve performance for large result sets by reducing network round trips, but it also affects
     * memory consumption.</p>
     *
     * <p>A {@link com.landawn.abacus.query.SqlMapper#FETCH_SIZE} attribute on an externally mapped
     * SQL entry takes precedence over this value.</p>
     *
     * <p>Fetch size impact:</p>
     * <ul>
     *   <li><strong>Performance:</strong> Larger fetch sizes reduce network round trips but increase memory usage</li>
     *   <li><strong>Memory:</strong> Higher fetch size means more rows buffered in memory</li>
     *   <li><strong>Latency:</strong> Smaller fetch sizes may increase latency for large result sets</li>
     *   <li><strong>Streaming:</strong> Can influence driver buffering while a lazy
     *       {@link com.landawn.abacus.util.stream.Stream} is consumed, but does not by itself guarantee
     *       server-side cursor streaming</li>
     * </ul>
     *
     * <p>Fetch size guidelines (number of rows):</p>
     * <ul>
     *   <li>{@code -1} (default) or {@code 0} - This annotation does not set a positive fetch-size
     *       override; the framework may still apply an operation-specific hint</li>
     *   <li>{@code 10-100} - Small result sets, interactive queries, or small row sizes</li>
     *   <li>{@code 100-1000} - Medium result sets with moderate row sizes</li>
     *   <li>{@code 1000-10000} - Large result sets, batch processing, or reporting queries</li>
     *   <li>{@code 10000+} - Very large result sets with streaming processing</li>
     * </ul>
     *
     * <p>Basic examples:</p>
     * <pre>{@code
     * // Small lookup query (default is fine)
     * @Query(value = "SELECT * FROM users WHERE id = :id")
     * User getUserById(@Bind("id") Long id) throws SQLException;
     *
     * // Large result set with streaming
     * @Query(value = "SELECT * FROM large_table", fetchSize = 1000)
     * com.landawn.abacus.util.stream.Stream<AuditRecord> streamLargeTable();
     *
     * // Batch processing with optimal fetch size
     * @Query(value = "SELECT * FROM orders WHERE status = 'PENDING'", fetchSize = 500)
     * List<Order> listPendingOrders() throws SQLException;
     * }</pre>
     *
     * <p>Advanced examples:</p>
     * <pre>{@code
     * // Processing millions of records with minimal memory
     * @Query(value = "SELECT * FROM transaction_history WHERE date >= :startDate",
     *        fetchSize = 5000)
     * com.landawn.abacus.util.stream.Stream<Transaction> streamTransactions(@Bind("startDate") Date startDate);
     * // Use with try-with-resources to ensure stream is closed
     *
     * // Large export operation
     * @Query(value = "SELECT * FROM users ORDER BY id", fetchSize = 10000)
     * com.landawn.abacus.util.stream.Stream<User> exportAllUsers();
     *
     * // Memory-constrained environment with small fetch size
     * @Query(value = "SELECT * FROM large_documents", fetchSize = 10)
     * com.landawn.abacus.util.stream.Stream<Document> streamDocuments();   // Smaller batches, more round trips
     *
     * // Balancing memory and performance for reporting
     * @Query(value = "SELECT date, SUM(amount) as total FROM sales " +
     *               "GROUP BY date ORDER BY date", fetchSize = 100)
     * List<DailySales> listDailySalesReport() throws SQLException;
     * }</pre>
     *
     * <p>Performance tuning considerations:</p>
     * <pre>{@code
     * // For small, frequent queries - use default or small fetch size
     * @Query(value = "SELECT * FROM products WHERE category = :cat", fetchSize = 50)
     * List<Product> findByCategory(@Bind("cat") String category) throws SQLException;
     *
     * // For batch processing - larger fetch size for efficiency
     * @Query(value = "SELECT * FROM orders WHERE status = 'NEW'", fetchSize = 2000)
     * List<Order> listNewOrders() throws SQLException;
     *
     * // For streaming large datasets - very large fetch size
     * @Query(value = "SELECT * FROM event_log WHERE date = :date", fetchSize = 10000)
     * com.landawn.abacus.util.stream.Stream<Event> streamDailyEvents(@Bind("date") Date date);
     * }</pre>
     *
     * <p>Database-specific behavior:</p>
     * <ul>
     *   <li><strong>PostgreSQL:</strong> Default fetch size is typically 0 (all rows). Set explicit fetch size for large results</li>
     *   <li><strong>MySQL:</strong> Fetches all rows by default. Row-by-row streaming needs {@code Integer.MIN_VALUE},
     *       which this attribute can't express (only positive values are forwarded — see {@code @return});
     *       use {@code prepareQuery(...).setFetchSize(Integer.MIN_VALUE)} instead</li>
     *   <li><strong>Oracle:</strong> Default is 10. Higher values significantly improve performance for large result sets</li>
     *   <li><strong>SQL Server:</strong> Adaptive fetch size based on packet size</li>
     * </ul>
     *
     * <p>Important notes:</p>
     * <ul>
     *   <li>Fetch size is a hint; drivers may ignore or adjust it</li>
     *   <li>Very large fetch sizes can cause OutOfMemoryError if rows are large</li>
     *   <li>Optimal fetch size depends on network latency, row size, and available memory</li>
     *   <li>For Abacus {@link com.landawn.abacus.util.stream.Stream} return types, fetch size is a buffering hint; actual cursor and
     *       prefetch behavior remains driver-specific</li>
     *   <li>Profile and test with realistic data to find optimal values</li>
     *   <li>Consider using different fetch sizes for different environments (dev vs. production)</li>
     * </ul>
     *
     * <p>Memory calculation example:</p>
     * <pre>
     * Memory usage ≈ fetchSize × averageRowSize
     * Example: 1000 rows × 2KB/row = 2MB buffered in memory
     * </pre>
     *
     * @return the fetch size hint for the JDBC driver; only positive values are forwarded to the
     *         statement ({@code -1} and {@code 0} both leave it unset). When unset, the framework may
     *         still apply its own per-operation fetch size for SELECTs (e.g. 1 for find-first/exists
     *         style queries, 2 for find-only-one/unique queries, and a large-result configuration for
     *         streaming) rather than the raw driver default
     */
    int fetchSize() default -1;

    /**
     * Specifies the number of items to process in each database round trip for batch operations.
     * Only applicable when {@link #batch()} is {@code true}.
     *
     * <p>The batch size determines how many SQL statements are grouped together and sent to the database
     * in a single batch execution. This is a critical performance tuning parameter that balances:</p>
     * <ul>
     *   <li><strong>Network efficiency:</strong> Larger batches mean fewer round trips</li>
     *   <li><strong>Memory usage:</strong> Larger batches consume more memory</li>
     *   <li><strong>Transaction scope:</strong> All chunks of a batch of more than one element share one
     *       transaction; reducing this size does not commit each chunk independently</li>
     *   <li><strong>Error recovery:</strong> Smaller batches may be easier to retry on failure</li>
     * </ul>
     *
     * <p>Batch size selection guidelines (items per batch):</p>
     * <ul>
     *   <li>{@code 50-100} - Small batches, good for high-frequency operations or limited memory</li>
     *   <li>{@code 100-500} - Medium batches, good default for most use cases (framework default)</li>
     *   <li>{@code 500-1000} - Large batches, good for bulk imports with moderate row sizes</li>
     *   <li>{@code 1000-10000} - Very large batches, for massive data loads with small rows</li>
     * </ul>
     *
     * <p>The default value is {@link JdbcUtil#DEFAULT_BATCH_SIZE}, which is typically optimized for
     * common use cases and provides a good balance between performance and resource usage.</p>
     *
     * <p>This setting limits the number of statements submitted in each driver batch, not the total memory
     * retained by the invocation. The caller's input collection remains live until the operation completes;
     * returned generated keys and entity-ID snapshots needed for rollback also grow with the full input size.
     * Reducing the batch size does not bound those allocations.</p>
     *
     * <p>A {@link com.landawn.abacus.query.SqlMapper#BATCH_SIZE} attribute on an externally mapped SQL entry overrides this value, and
     * an optional second {@code int} statement parameter overrides both at invocation time.
     * A resolved value of zero uses {@link JdbcUtil#DEFAULT_BATCH_SIZE}; a negative value fails
     * the invocation with {@code IllegalArgumentException}.</p>
     *
     * <p>Basic examples:</p>
     * <pre>{@code
     * // Using default batch size
     * @Query(value = "INSERT INTO users (name, email) VALUES (:name, :email)",
     *        batch = true)
     * void insertUsers(List<User> users) throws SQLException;
     * // Uses JdbcUtil.DEFAULT_BATCH_SIZE
     *
     * // Small batch size for memory-constrained environment
     * @Query(value = "INSERT INTO large_documents (title, content) VALUES (:title, :content)",
     *        batch = true, batchSize = 50)
     * void insertDocuments(List<Document> documents) throws SQLException;
     * // Processes 50 documents per round trip
     *
     * // Large batch size for bulk import
     * @Query(value = "INSERT INTO event_log (timestamp, type, data) VALUES (:timestamp, :type, :data)",
     *        batch = true, batchSize = 5000)
     * void importEvents(List<Event> events) throws SQLException;
     * // Processes 5000 events per round trip
     * }</pre>
     *
     * <p>Performance tuning examples:</p>
     * <pre>{@code
     * // Optimize for network latency (high latency, use larger batches)
     * @Query(value = "INSERT INTO metrics (name, value, timestamp) VALUES (:name, :value, :timestamp)",
     *        batch = true, batchSize = 2000)
     * void insertMetrics(List<Metric> metrics) throws SQLException;
     *
     * // Batch many small rows when the available buffering budget permits it
     * @Query(value = "INSERT INTO simple_logs (timestamp, message) VALUES (:timestamp, :message)",
     *        batch = true, batchSize = 10000)
     * void insertLogs(List<LogEntry> logs) throws SQLException;
     *
     * // Optimize for large rows (documents, blobs)
     * @Query(value = "INSERT INTO files (filename, content) VALUES (:filename, :content)",
     *        batch = true, batchSize = 10)
     * void insertFiles(List<FileData> files) throws SQLException;
     * }</pre>
     *
     * <p>Advanced configuration examples:</p>
     * <pre>{@code
     * // Batch with timeout for very large operations
     * // A scalar batch collection uses positional SQL: each element supplies the single '?'.
     * @Query(value = "INSERT INTO archive_data SELECT * FROM staging WHERE batch_id = ?",
     *        batch = true, batchSize = 1000, queryTimeoutSeconds = 600)
     * void archiveData(List<String> batchIds) throws SQLException;
     *
     * // Balance batch size with transaction scope: the entity list supplies both named parameters
     * @Transactional
     * @Query(value = "UPDATE inventory SET quantity = quantity - :amount WHERE product_id = :productId",
     *        batch = true, batchSize = 500)
     * int decrementInventory(List<InventoryAdjustment> adjustments) throws SQLException;
     * }</pre>
     *
     * <p>How batch size affects execution:</p>
     * <pre>
     * Example: Inserting 10,000 records with batchSize = 500
     * - Total database round trips: 10,000 / 500 = 20 trips
     * - Each trip processes 500 INSERT statements
     * - Memory per trip: ~500 × row size
     *
     * vs. batchSize = 100
     * - Total database round trips: 10,000 / 100 = 100 trips
     * - Each trip processes 100 INSERT statements
     * - Memory per trip: ~100 × row size
     * - More round trips but less memory per trip
     * </pre>
     *
     * <p>Factors to consider when choosing batch size:</p>
     * <ul>
     *   <li><strong>Row size:</strong> Larger rows require smaller batch sizes to avoid memory issues</li>
     *   <li><strong>Network latency:</strong> High latency benefits from larger batches</li>
     *   <li><strong>Database limits:</strong> Some databases have maximum transaction sizes or statement counts</li>
     *   <li><strong>Available memory:</strong> Limited memory requires smaller batches</li>
     *   <li><strong>Concurrent operations:</strong> Consider memory usage across all concurrent operations</li>
     *   <li><strong>Error handling:</strong> Smaller batches may be easier to retry on partial failures</li>
     * </ul>
     *
     * <p>Database-specific considerations:</p>
     * <ul>
     *   <li><strong>PostgreSQL:</strong> Can handle very large batches efficiently; consider 1000-5000</li>
     *   <li><strong>MySQL:</strong> May have max_allowed_packet limit; typically 500-2000</li>
     *   <li><strong>Oracle:</strong> Efficient with batches of 100-1000</li>
     *   <li><strong>SQL Server:</strong> Generally efficient with 500-1000</li>
     * </ul>
     *
     * <p>Memory usage estimation:</p>
     * <pre>
     * Approximate memory per batch = batchSize × averageRowSize × 2
     * (×2 accounts for driver buffering and object overhead)
     *
     * Example calculations:
     * - Small rows (100 bytes), batchSize 5000   → ~1MB per batch
     * - Medium rows (1KB), batchSize 1000        → ~2MB per batch
     * - Large rows (10KB), batchSize 100         → ~2MB per batch
     * - Very large rows (100KB), batchSize 10    → ~2MB per batch
     * </pre>
     *
     * <p>Best practices:</p>
     * <ul>
     *   <li>Start with the default and measure performance</li>
     *   <li>Profile with realistic data volumes and row sizes</li>
     *   <li>Monitor memory usage under load</li>
     *   <li>Consider different values for different environments (dev vs. prod)</li>
     *   <li>Document the rationale for non-default batch sizes</li>
     *   <li>Test with edge cases (very small and very large datasets)</li>
     * </ul>
     *
     * <p>Common anti-patterns to avoid:</p>
     * <ul>
     *   <li>Using batch size of 1 (defeats the purpose of batching)</li>
     *   <li>Using extremely large batch sizes without memory testing</li>
     *   <li>Ignoring database-specific limitations</li>
     *   <li>Not adjusting batch size when row size changes significantly</li>
     * </ul>
     *
     * @return the number of items to process per batch, defaults to {@link JdbcUtil#DEFAULT_BATCH_SIZE}
     * @see #batch()
     * @see JdbcUtil#DEFAULT_BATCH_SIZE
     */
    int batchSize() default JdbcUtil.DEFAULT_BATCH_SIZE;

}
