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
package com.landawn.abacus.jdbc.dao;

import java.sql.SQLException;
import java.util.Collection;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * Provides the data source, SQL mapper, executor and statement factories shared by all DAO variants.
 * Entity read, insert, update and delete operations are exposed through the subinterfaces
 * {@link ReadOnlyDao}, {@link NonUpdateDao}, {@link Dao}, {@link CrudDao}, and their unchecked counterparts.
 *
 * <p>Use try-with-resources for prepared queries, including those that are abandoned before execution.
 * Statement preparation and configuration can throw {@link SQLException}. Direct connection acquisition
 * can throw {@link UncheckedSQLException}, and Spring can throw {@code CannotGetJdbcConnectionException}.
 * Unchecked DAOs translate SQL failures, including SQL causes of Spring acquisition failures.</p>
 *
 * <p><b>Literals and comments.</b> Write literal predicates, projections, update values and raw subqueries
 * in the target database's quoting and comment syntax. Keep comments out of column expressions, join
 * sources and {@code USING} column names. An ambiguous comment marker, an unterminated comment or an
 * unbalanced expression that could hide part of the statement can cause an {@link IllegalArgumentException}
 * during SQL construction.</p>
 *
 * <p>The SQL builder may discard comments. On MySQL and MariaDB the DAO therefore rejects executable
 * comments ({@code /*!} or {@code /*M!}) in the expressions it processes, since removing one can change
 * which rows a statement affects. On these databases and Oracle, it also rejects an optimizer hint that
 * contains a second block comment opener. Use a complete SQL statement if you need the server to
 * interpret these directives.</p>
 *
 * <p><b>Rewritten literals.</b> A generated statement may replace a literal with an equivalent expression so
 * that its content survives SQL parsing. The caller's expression and the binding order do not change.</p>
 * <ul>
 *   <li>A dollar-quoted string or an Oracle alternative literal may be rendered with single quotes. One placed
 *       directly next to another string literal is left for the database to reject.</li>
 *   <li>A string with a backslash immediately before an apostrophe may be rewritten, for example in H2, HSQLDB,
 *       SQLite, PostgreSQL and Oracle. In PostgreSQL this assumes standard-conforming ordinary strings.</li>
 *   <li>A PostgreSQL string continued on the next line is rewritten as a whole, keeping the character type of a
 *       national ({@code N'...'}) string.</li>
 *   <li>H2 rejects two string literals separated by a nonbreaking space or a {@code --} comment. The DAO can
 *       reject such a pair with {@link IllegalArgumentException} rather than let the builder join the values.</li>
 * </ul>
 *
 * <p>In Oracle, a string with a backslash before an apostrophe becomes a {@code REPLACE} call, cast back to
 * {@code CHAR} or {@code NCHAR} of the literal's length to keep blank-padded comparison. The cast is omitted
 * when that length cannot be known for certain: an ordinary string with non-ASCII characters, a national string
 * with supplementary characters or more than 666 characters, or a string longer than 2000 characters. The result
 * is then a {@code VARCHAR2}, so trailing blanks matter when it is compared with a {@code CHAR} column. The same
 * applies to a shorter value bound with
 * {@link java.sql.PreparedStatement#setString(int, String) PreparedStatement.setString}. To account for padding,
 * cast the parameter to the column's type and width (for example, {@code CAST(? AS CHAR(10))}) or use
 * {@code OraclePreparedStatement.setFixedCHAR} where supported.</p>
 *
 * <p><b>Column labels.</b> Use an explicit, unquoted alias such as {@code AS item_label} when reading an
 * expression by its label. The SQL builder can derive a label from the rendered expression, so rewriting a
 * literal can change it. For a single rewritten H2 or HSQLDB string followed by a simple alias, the DAO makes the
 * alias explicit so that the naming policy does not rename it as a property. For HSQLDB, it also normalizes
 * separators around {@code AS} that the driver accepts as whitespace, such as the next-line character (U+0085).</p>
 *
 * <p><b>Syntax detection.</b> If no database product was specified, the DAO may consult JDBC metadata to
 * resolve a quote or comment boundary. For example, H2 treats {@code //} as a line comment
 * while DuckDB uses it for division. The operation uses the same data source for this lookup
 * and for its statement. The DAO reuses the detected syntax for later calls, including calls
 * routed to another source of the same product and version.</p>
 *
 * <p><b>Custom conditions.</b> When adapting a predicate, the DAO takes a snapshot of a custom {@code Where},
 * {@code Junction} or {@code SqlExpression}, so validation and rendering use the same children and SQL. Each
 * clause and each call has its own snapshot. An {@link IllegalArgumentException} is thrown for a cycle, an invalid
 * expression operator, a {@code Where} whose operator is not {@code WHERE}, and a clause, join constraint,
 * subquery or quantifier used in place of a predicate inside a logical condition or {@code WHERE}. Other custom
 * conditions supply their own values to the SQL builder. Keep accessors stable when reusing a condition or using
 * result caching.</p>
 *
 * <p>{@link #callAsync(Throwables.Function)} and {@link #runAsync(Throwables.Consumer)} submit work to
 * the configured executor. Observe the returned futures to detect failures. A transaction belongs to the
 * executing thread. If the executor runs an action inline, that action participates in the caller's
 * transaction. Actions on worker threads do not inherit it.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see Dao
 * @see ReadOnlyDao
 * @see CrudDao
 * @see UncheckedDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
public sealed interface DaoBase<T, TD extends DaoBase<T, TD>> permits ReadOps, InsertOps, UpdateOps, DeleteOps, UncheckedDaoBase {

    /**
     * Retrieves the underlying data source used by this DAO for database connections.
     * This data source is used for all database operations performed by this DAO instance.
     *
     * <p>A DAO interface may override this method with a {@code default} method, for example to route its statements to
     * another data source: the DAO's statements and join operations then use the data source it returns, and so do its
     * transaction checks (the result caches kept out of transactions, the generated IDs put back when a transaction rolls back). Such an override
     * is a non-DB operation, as this method is. It must return a data source of the same database as the one the DAO was
     * created with (the same product and version, and the same schema): the DAO's SQL, its dialect handling, its type
     * mappings and the metadata of its join properties are built from that one, once, when the DAO is created.</p>
     *
     * <p>The generated DAO keeps the selected source for the duration of each upsert, including the
     * transaction check, lookup and write. Multi-query ID lookups, counts and refreshes also use the
     * same source across batches and follow-up queries. The next independent call can select a new source.</p>
     *
     * <p>Result-cache entries are separated by the identity of the data source returned for each invocation.
     * Routing metadata uses weak references so that it does not keep retired data sources alive; live data sources
     * retain stable cache namespaces when the route changes and later returns to them.</p>
     *
     * <p>If an override returns {@code null}, no transaction can be opened: multi-row work that runs in one transaction
     * (a batch save, insert, update, delete or upsert of more than one entity or ID, deleting join entities of more than one
     * entity or property, and a custom batch {@code @Query} with more than one row) throws {@link IllegalStateException}
     * before any statement runs, and so does a method annotated with
     * {@link com.landawn.abacus.jdbc.annotation.Transactional @Transactional} whose propagation is not
     * {@link com.landawn.abacus.jdbc.Propagation#SUPPORTS SUPPORTS}, before its body runs. Other calls that do not open a
     * transaction are not affected by this check; a singleton {@code batchInsert} can still open one when ID generation
     * leaves the entity's ID unset (see {@link CrudDao#batchInsert(Collection)} and {@link NonUpdateCrudDao#batchInsert(Collection)}).</p>
     *
     * @return the data source configured for this DAO
     */
    @NonDBOperation
    javax.sql.DataSource dataSource();

    /**
     * Retrieves the {@code SqlMapper} instance of this DAO.
     * The SqlMapper provides SQL query templates that can be referenced by name.
     * It is this DAO's own copy of the SqlMapper supplied when the DAO was created (a new, empty one if none was
     * supplied), with the SQL loaded from any {@link com.landawn.abacus.jdbc.annotation.SqlSource @SqlSource} on the
     * DAO interface or its super-interfaces, and the SQL of the
     * {@link com.landawn.abacus.jdbc.annotation.SqlScript @SqlScript} fields of those interfaces and of their directly
     * nested classes, added; later changes to the supplied SqlMapper are not seen by this DAO.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlMapper sqlMapper = dao.sqlMapper();
     * ParsedSql query = sqlMapper.get("findUserByEmail");
     * }</pre>
     *
     * @return the SqlMapper instance, never {@code null}
     */
    @NonDBOperation
    SqlMapper sqlMapper();

    /**
     * Retrieves the class object representing the entity type managed by this DAO.
     * This is used internally for reflection-based operations.
     *
     * @return the class of the target entity type {@code T}
     * @deprecated for internal framework use only; not intended to be called by application code.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    Class<T> targetEntityClass();

    /**
     * Retrieves the name of the database table associated with the entity type.
     * This is typically derived from the entity class name or specified via annotations.
     *
     * @return the name of the target table
     * @deprecated for internal framework use only; not intended to be called by application code.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    String targetTableName();

    /**
     * Retrieves the executor used for asynchronous operations.
     * This executor is used when async methods are called without specifying a custom executor.
     *
     * @return the default executor for asynchronous operations
     * @deprecated for internal framework use only; not intended to be called by application code.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    Executor executor();

    /**
     * Creates a PreparedQuery for the specified SQL query string.
     * The query can be any valid SQL statement (SELECT, INSERT, UPDATE, DELETE, etc.),
     * unless this DAO is read-only or non-update.
     *
     * <p>A read-only DAO accepts only a SELECT that does not write: {@code SELECT ... INTO new_table} and a
     * data-modifying common table expression are rejected. A non-update DAO also accepts an INSERT that only adds
     * rows. One that can overwrite a row ({@code ON DUPLICATE KEY UPDATE}, {@code ON CONFLICT ... DO UPDATE},
     * {@code INSERT OR REPLACE}, {@code REPLACE}, {@code MERGE}) is rejected like an UPDATE, while
     * {@code ON CONFLICT DO NOTHING} is accepted. The same rule applies to every {@code prepare} method of this
     * interface that takes SQL text or a {@link ParsedSql}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = dao.prepareQuery("SELECT * FROM users WHERE age > ?")) {
     *     List<User> users = query.setInt(1, 18).list(User.class);
     * }
     * }</pre>
     *
     * @param sql the SQL query string
     * @return a PreparedQuery instance for the specified query
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);

        return JdbcUtil.prepareQuery(dataSource(), sql);
    }

    /**
     * Creates a SELECT query based on the specified condition.
     * Selects the entity's mapped non-join properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = dao.prepareQuery(Filters.eq("status", "ACTIVE"))) {
     *     List<User> activeUsers = query.list(User.class);
     * }
     * }</pre>
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or the DAO cannot resolve a literal or comment boundary
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     * @see Filters
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareQuery(null, cond);
    }

    /**
     * Creates a SELECT query for specific columns based on the specified condition.
     * The projection follows the requested order. A recognized alternate spelling such as
     * {@code USERID} for {@code userId} selects the mapped column and retains {@code USERID}
     * as its result label. SQL expressions keep their own aliases.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = dao.prepareQuery(
     *         Arrays.asList("id", "name", "email"),
     *         Filters.eq("status", "ACTIVE"))) {
     *     List<User> activeUsers = query.list(User.class);
     * }
     * }</pre>
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    PreparedQuery prepareQuery(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Creates a PreparedQuery optimized for queries that return large result sets.
     * Requests forward fetching when supported. The preferred fetch size is
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET}, capped at the statement's row limit
     * when that limit is known and positive. This hint raises smaller nonnegative fetch sizes and preserves
     * larger sizes and negative driver settings such as MySQL's {@code Integer.MIN_VALUE}.
     * Changed settings are restored on close. Actual buffering and cursor use depend on the JDBC driver.
     *
     * @param sql the SQL query string
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     * @see JdbcUtil#prepareQueryForLargeResult(javax.sql.DataSource, String)
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final String sql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);

        return JdbcUtil.prepareQueryForLargeResult(dataSource(), sql);
    }

    /**
     * Creates a SELECT query optimized for large result sets based on the specified condition.
     * Selects the entity's mapped non-join properties with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or the DAO cannot resolve a literal or comment boundary
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     * @see JdbcUtil#prepareQueryForLargeResult(javax.sql.DataSource, String)
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareQueryForLargeResult(null, cond);
    }

    /**
     * Creates a SELECT query for specific columns optimized for large result sets.
     * Selects the requested properties with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareQuery(selectPropNames, cond).configureForLargeResult();
    }

    /**
     * Creates a NamedQuery for the specified named SQL query string.
     * Named queries use parameter names (e.g., :name) instead of positional parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (NamedQuery query = dao.prepareNamedQuery(
     *         "SELECT * FROM users WHERE age > :minAge AND status = :status")) {
     *     List<User> users = query.setInt("minAge", 18)
     *                             .setString("status", "ACTIVE")
     *                             .list(User.class);
     * }
     * }</pre>
     *
     * @param namedSql the named SQL query string with :paramName placeholders
     * @return a NamedQuery instance
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql);
    }

    /**
     * Creates a NamedQuery from a pre-parsed SQL object.
     * This is more efficient when reusing the same query multiple times.
     *
     * @param namedSql the pre-parsed named query
     * @return a NamedQuery instance
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql);
    }

    /**
     * Creates a named SELECT query based on the specified condition.
     * Selects the entity's mapped non-join properties using named parameters.
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or the generated SQL mixes parameter styles, contains a malformed parameter placeholder, or contains positional
     *         (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareNamedQuery(null, cond);
    }

    /**
     * Creates a named SELECT query for specific columns based on the specified condition.
     * Generates a named-parameter query with the selected columns and the supplied condition appended.
     * Column mapping, order and result labels follow {@link #prepareQuery(Collection, Condition)}.
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression. Also thrown if the generated SQL
     *         mixes parameter styles, contains a malformed placeholder or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    NamedQuery prepareNamedQuery(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Creates a NamedQuery optimized for large result sets.
     * Uses named parameters with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param namedSql the named SQL query string
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final String namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQueryForLargeResult(dataSource(), namedSql);
    }

    /**
     * Creates a NamedQuery from pre-parsed SQL optimized for large result sets.
     * Uses pre-parsed named parameters with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param namedSql the pre-parsed named query
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final ParsedSql namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQueryForLargeResult(dataSource(), namedSql);
    }

    /**
     * Creates a named SELECT query optimized for large result sets based on condition.
     * Selects the entity's mapped non-join properties with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or the generated SQL mixes parameter styles, contains a malformed parameter placeholder, or contains positional
     *         (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareNamedQueryForLargeResult(null, cond);
    }

    /**
     * Creates a named SELECT query for specific columns optimized for large result sets.
     * Selects the requested properties with the fetch hints and restoration behavior of
     * {@link #prepareQueryForLargeResult(String)}.
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression. Also thrown if the generated SQL
     *         mixes parameter styles, contains a malformed placeholder or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return prepareNamedQuery(selectPropNames, cond).configureForLargeResult();
    }

    /**
     * Executes an asynchronous database operation using the default executor.
     * The action uses the transaction of the executing thread. A direct executor runs it on the
     * caller's thread, while a worker thread receives no transaction from the caller.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ContinuableFuture<List<User>> future = dao.callAsync(d ->
     *     d.list(Filters.eq("status", "ACTIVE"))
     * );
     *
     * ContinuableFuture<Void> printFuture = future.thenRunAsync(users ->
     *     users.forEach(System.out::println)
     * );
     * printFuture.get();
     * }</pre>
     *
     * <p>Exceptions thrown by {@code sqlAction}, including {@link SQLException}, are retained by
     * the returned future and reported when its result is retrieved. Executor rejection occurs
     * during submission and is propagated directly.</p>
     *
     * @param <R> the result type
     * @param sqlAction function that performs database operations
     * @return ContinuableFuture with the operation result
     * @throws IllegalArgumentException if {@code sqlAction} is {@code null}
     * @throws RejectedExecutionException if the executor rejects the submitted action
     */
    @SuppressWarnings("deprecation")
    @Beta
    @NonDBOperation
    default <R> ContinuableFuture<R> callAsync(final Throwables.Function<? super TD, ? extends R, SQLException> sqlAction)
            throws IllegalArgumentException, RejectedExecutionException {
        N.checkArgNotNull(sqlAction, cs.sqlAction);

        return callAsync(sqlAction, executor());
    }

    /**
     * Executes an asynchronous database operation using the specified executor.
     * An executor may run this action inline, in the caller's transaction. A worker thread
     * does not inherit that transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.concurrent.ExecutorService customExecutor =
     *     java.util.concurrent.Executors.newFixedThreadPool(10);
     * try {
     *     ContinuableFuture<Boolean> future = dao.callAsync(
     *         d -> d.exists(Filters.eq("status", "PENDING")),
     *         customExecutor
     *     );
     *     boolean pendingExists = future.get();
     * } finally {
     *     customExecutor.shutdown();
     * }
     * }</pre>
     *
     * <p>Exceptions thrown by {@code sqlAction}, including {@link SQLException}, are retained by
     * the returned future and reported when its result is retrieved. Executor rejection occurs
     * during submission and is propagated directly.</p>
     *
     * @param <R> the result type
     * @param sqlAction function that performs database operations
     * @param executor the executor to run the operation
     * @return ContinuableFuture with the operation result
     * @throws IllegalArgumentException if {@code sqlAction} or {@code executor} is {@code null}
     * @throws RejectedExecutionException if the executor rejects the submitted action
     */
    @Beta
    @NonDBOperation
    default <R> ContinuableFuture<R> callAsync(final Throwables.Function<? super TD, ? extends R, SQLException> sqlAction, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException {
        N.checkArgNotNull(sqlAction, cs.sqlAction);
        N.checkArgNotNull(executor, cs.executor);

        return ContinuableFuture.call(() -> sqlAction.apply(self()), executor);
    }

    /**
     * Executes an asynchronous database operation without a result value using the default executor.
     * The returned future should still be observed so database failures are not silently discarded.
     * The action uses the transaction of the executing thread. A direct executor runs it on the
     * caller's thread, while a worker thread receives no transaction from the caller.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ContinuableFuture<Void> future = dao.runAsync(d -> {
     *     List<User> stale = d.list(Filters.lt("lastAccess", sixMonthsAgo));
     *     System.out.println("stale accounts: " + stale.size());
     * });
     * future.get();
     * }</pre>
     *
     * <p>Exceptions thrown by {@code sqlAction}, including {@link SQLException}, are retained by
     * the returned future and reported when its result is retrieved. Executor rejection occurs
     * during submission and is propagated directly.</p>
     *
     * @param sqlAction consumer that performs database operations
     * @return ContinuableFuture that completes when operation finishes
     * @throws IllegalArgumentException if {@code sqlAction} is {@code null}
     * @throws RejectedExecutionException if the executor rejects the submitted action
     */
    @SuppressWarnings("deprecation")
    @Beta
    @NonDBOperation
    default ContinuableFuture<Void> runAsync(final Throwables.Consumer<? super TD, SQLException> sqlAction)
            throws IllegalArgumentException, RejectedExecutionException {
        N.checkArgNotNull(sqlAction, cs.sqlAction);

        return runAsync(sqlAction, executor());
    }

    /**
     * Submits a database action without a result to the specified executor.
     * An executor may run this action inline, in the caller's transaction. A worker thread
     * does not inherit that transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.concurrent.ScheduledExecutorService scheduler =
     *     java.util.concurrent.Executors.newScheduledThreadPool(5);
     * try {
     *     ContinuableFuture<Void> reportFuture = dao.runAsync(
     *         d -> {
     *             int highValue = d.count(Filters.gt("amount", 1000));
     *             System.out.println("high-value rows: " + highValue);
     *         },
     *         scheduler
     *     ).thenRunAsync(() ->
     *         System.out.println("Report generated")
     *     );
     *     reportFuture.get();
     * } finally {
     *     scheduler.shutdown();
     * }
     * }</pre>
     *
     * <p>Exceptions thrown by {@code sqlAction}, including {@link SQLException}, are retained by
     * the returned future and reported when its result is retrieved. Executor rejection occurs
     * during submission and is propagated directly.</p>
     *
     * @param sqlAction consumer that performs database operations
     * @param executor the executor to run the operation
     * @return ContinuableFuture that completes when operation finishes
     * @throws IllegalArgumentException if {@code sqlAction} or {@code executor} is {@code null}
     * @throws RejectedExecutionException if the executor rejects the submitted action
     */
    @Beta
    @NonDBOperation
    default ContinuableFuture<Void> runAsync(final Throwables.Consumer<? super TD, SQLException> sqlAction, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException {
        N.checkArgNotNull(sqlAction, cs.sqlAction);
        N.checkArgNotNull(executor, cs.executor);

        return ContinuableFuture.run(() -> sqlAction.accept(self()), executor);
    }

    // TD denotes the concrete DAO interface implemented by this instance.
    @SuppressWarnings("unchecked")
    private TD self() {
        return (TD) this;
    }

}
