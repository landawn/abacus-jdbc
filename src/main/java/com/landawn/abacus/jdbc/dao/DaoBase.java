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
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * Infrastructure root of the DAO capability hierarchy: the shared accessors
 * ({@code dataSource()}, {@code sqlMapper()}, {@code targetEntityClass()}, {@code targetTableName()},
 * {@code executor()}) and the {@code prepareQuery}/{@code prepareNamedQuery}
 * statement builders that every read and write capability relies on.
 *
 * <p>Contains no actual database read or write operation; those live in {@link ReadOps}, {@link InsertOps},
 * {@link UpdateOps} and {@link DeleteOps}, which all extend this interface.</p>
 *
 * <p>Statement creation and configuration expose checked {@link SQLException}s. Acquiring a connection
 * from the data source can fail with {@link UncheckedSQLException} before
 * a statement is created; connection acquisition through Spring instead propagates {@code CannotGetJdbcConnectionException}.
 * The unchecked hierarchy translates the checked failures as well.</p>
 *
 * <p>Asynchronous DAO actions are exposed through {@link #callAsync(Throwables.Function)} and
 * {@link #runAsync(Throwables.Consumer)}. Their returned futures should be observed so execution
 * failures are not silently discarded.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see ReadOps
 * @see Dao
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
     * <p>The selected source must remain consistent throughout each DAO method invocation: transaction and cache
     * checks, statement creation, and join resolution must all observe the same source.</p>
     *
     * <p>Result-cache entries are separated by the identity of the data source returned for each invocation.
     * Routing metadata uses weak references so that it does not keep retired data sources alive; live data sources
     * retain stable cache namespaces when the route changes and later returns to them.</p>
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
     * unless this DAO is read-only (SELECT only) or non-update (SELECT/INSERT only).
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
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        return JdbcUtil.prepareQuery(dataSource(), sql);
    }

    /**
     * Creates a SELECT query based on the specified condition.
     * All columns from the entity table will be selected.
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
     * @throws IllegalArgumentException if {@code cond} is {@code null}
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
     * Only the specified properties will be included in the SELECT clause.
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
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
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
     * Sets forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param sql the SQL query string
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     * @see JdbcUtil#prepareQueryForLargeResult(javax.sql.DataSource, String)
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final String sql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        return JdbcUtil.prepareQueryForLargeResult(dataSource(), sql);
    }

    /**
     * Creates a SELECT query optimized for large result sets based on the specified condition.
     * All columns will be selected with forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}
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
     * Combines column selection with forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a PreparedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return DaoUtil.configureForLargeResult(prepareQuery(selectPropNames, cond));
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
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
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
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql);
    }

    /**
     * Creates a named SELECT query based on the specified condition.
     * All columns will be selected using named parameter syntax.
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or if the generated SQL mixes parameter styles,
     *                                  contains a malformed parameter placeholder, or contains positional (unnamed) parameters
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
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery instance for the SELECT statement
     * @throws IllegalArgumentException if {@code cond} is {@code null}, if {@code selectPropNames} contains a {@code null}, empty
     *                                  or blank element, or if the generated SQL mixes parameter styles, contains a malformed
     *                                  parameter placeholder, or contains positional (unnamed) parameters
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
     * Sets forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param namedSql the named SQL query string
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final String namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        return JdbcUtil.prepareNamedQueryForLargeResult(dataSource(), namedSql);
    }

    /**
     * Creates a NamedQuery from pre-parsed SQL optimized for large result sets.
     * Sets forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param namedSql the pre-parsed named query
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with non-SELECT SQL,
     *                                       or on a non-update DAO with SQL other than SELECT/INSERT
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final ParsedSql namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException {
        return JdbcUtil.prepareNamedQueryForLargeResult(dataSource(), namedSql);
    }

    /**
     * Creates a named SELECT query optimized for large result sets based on condition.
     * All columns will be selected with forward-fetch and fetch-size hints.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or if the generated SQL mixes parameter styles,
     *                                  contains a malformed parameter placeholder, or contains positional (unnamed) parameters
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
     * Combines column selection with forward-fetch and fetch-size hints and named parameters.
     *
     * <p>The fetch direction is set to forward, and the fetch size is raised to
     * {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET} only if the statement's current fetch size is smaller and not
     * negative: a larger preset fetch size, or a negative one (MySQL Connector/J's {@code Integer.MIN_VALUE}, which streams
     * rows one at a time), is kept. The fetch direction and fetch size set here are restored when the query closes.
     * Actual buffering and cursor use depend on the JDBC driver.</p>
     *
     * @param selectPropNames the property names to select, or {@code null} or empty to select all non-joining entity properties
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition appended to the generated SELECT statement
     *             (may include {@code WHERE}, {@code ORDER BY}, {@code LIMIT}, etc.)
     * @return a NamedQuery configured for large results
     * @throws IllegalArgumentException if {@code cond} is {@code null}, if {@code selectPropNames} contains a {@code null}, empty
     *                                  or blank element, or if the generated SQL mixes parameter styles, contains a malformed
     *                                  parameter placeholder, or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return DaoUtil.configureForLargeResult(prepareNamedQuery(selectPropNames, cond));
    }

    /**
     * Executes an asynchronous database operation using the default executor.
     * The operation runs in a separate thread and returns a ContinuableFuture.
     * Note: Transactions started in the current thread are NOT propagated to the async operation.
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
     * Provides control over which thread pool executes the operation.
     * Note: Transactions started in the current thread are NOT propagated to the async operation.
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

        final TD dao = (TD) this;

        return ContinuableFuture.call(() -> sqlAction.apply(dao), executor);
    }

    /**
     * Executes an asynchronous database operation without a result value using the default executor.
     * The returned future should still be observed so database failures are not silently discarded.
     * Note: Transactions started in the current thread are NOT propagated to the async operation.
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
     * Executes an asynchronous database operation without return value using specified executor.
     * Combines async execution with custom thread pool management.
     * Note: Transactions started in the current thread are NOT propagated to the async operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.concurrent.ScheduledExecutorService scheduler =
     *     java.util.concurrent.Executors.newScheduledThreadPool(5);
     * try {
     *     ContinuableFuture<Void> reportFuture = dao.runAsync(
     *         d -> {
     *             long highValue = d.list(Filters.gt("amount", 1000)).size();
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

        final TD dao = (TD) this;

        return ContinuableFuture.run(() -> sqlAction.accept(dao), executor);
    }

}
