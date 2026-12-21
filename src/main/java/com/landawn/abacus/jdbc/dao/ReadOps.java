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
import java.util.List;
import java.util.function.Consumer;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.LazyEvaluation;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;

/**
 * Read-only capability of {@link Dao}: queries, single-value lookups, and streaming/paging. The shared
 * DAO accessors ({@code dataSource()}, {@code targetEntityClass()}, etc.) and the SELECT-form
 * {@code prepareQuery}/{@code prepareNamedQuery} builders are inherited from {@link DaoBase}.
 * Selections use the same property and column mappings as {@link DaoBase#prepareQuery(Collection, Condition)}.
 * Recognized alternate spellings select the mapped column under the requested label, including in partial entity reads.
 * Keep comments out of selected expressions and join sources. If their interpretation requires JDBC
 * metadata, a row stream defers that lookup until traversal. Pagination can resolve the dialect while
 * checking the required ordering before returning a page stream.
 *
 * <p>Besides the per-method argument checks, every read that takes a {@code Condition} or selected
 * property names throws {@link IllegalArgumentException} for SQL text it cannot pass on safely, for
 * example a literal predicate with an unclosed block comment or a selected expression that contains a
 * comment. A lazy stream can report this when it is first read.</p>
 *
 * <p>Contains no data-modifying operations, so it is the root capability mixed into read-only DAOs
 * ({@link ReadOnlyDao}).</p>
 *
 * <p><b>&#9888; Warning:</b> The caller owns streams returned by this API and must close them. Fetch
 * size is a driver hint, not a portable guarantee of cursor streaming or bounded memory use.</p>
 *
 * <p><b>&#9888; Warning:</b> Callback overloads that expose {@link DisposableObjArray} may reuse the
 * same array for subsequent rows; copy it before retaining it. Results described as the "first"
 * rows are deterministic only when the query supplies an ordering.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see Dao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface ReadOps<T, TD extends DaoBase<T, TD>> extends DaoBase<T, TD> permits UncheckedReadOps, CrudReadOps, ReadOnlyDao, Dao, NonUpdateDao {

    /**
     * Checks if at least one record exists that matches the specified condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean hasActiveUsers = dao.exists(Filters.eq("status", "ACTIVE"));
     * if (hasActiveUsers) {
     *     // Process active users
     * }
     * }</pre>
     *
     * @param cond the condition to check
     * @return {@code true} if at least one matching record exists
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#exists()
     */
    boolean exists(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns {@code true} when no row matches the condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * if (dao.notExists(Filters.eq("email", email))) {
     *     // Email is available, proceed with registration
     * }
     * }</pre>
     *
     * @param cond the condition to check
     * @return {@code true} if no matching records exist
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see #exists(Condition)
     */
    @Beta
    default boolean notExists(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return !exists(cond);
    }

    /**
     * Counts records matching the condition, ignoring a standalone {@code Limit} or {@code OrderBy}
     * and those clauses in an ungrouped {@code Criteria}.
     *
     * <p>For a {@code Criteria} with {@code GROUP BY}, the query retains the grouping, ordering and
     * limits. The result is the count of the first group returned, or zero if there is none.
     * The clauses must be valid with a projection of {@code COUNT(*)}. For example, a database
     * may reject {@code DISTINCT} with an {@code ORDER BY} on a column outside that projection.</p>
     *
     * <p>For a literal predicate, including one in {@code Where} or {@code Criteria.where},
     * the DAO removes a trailing outer {@code ORDER BY}, {@code LIMIT}, {@code OFFSET} or {@code FETCH}
     * and anything after it, unless the literal has its own outer {@code GROUP BY} or set operation.
     * Keywords in subqueries, quoted values, comments and array
     * elements do not mark clause boundaries. A generated DAO uses the database's syntax to
     * distinguish bracketed identifiers from standalone arrays on DuckDB and Snowflake.
     * For example, MySQL and MariaDB accept {@code #} comments and treat {@code id--1} as
     * subtraction of a negative number. On HSQLDB, a {@code --} comment ends at the next carriage
     * return if present, otherwise at the next line feed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int activeCount = dao.count(Filters.eq("status", "ACTIVE"));
     * System.out.println("Active users: " + activeCount);
     * }</pre>
     *
     * @param cond the condition for counting
     * @return the matching row count (the first group's count for a grouped query), or {@code 0} for no results
     * @throws IllegalArgumentException if {@code cond} is {@code null} or contains an unsupported literal or comment
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws ArithmeticException if the matching row count exceeds the range of an {@code int}
     */
    int count(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException, ArithmeticException;

    /**
     * Finds the first record that matches the specified condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = dao.findFirst(Filters.eq("email", "john@example.com"));
     * user.ifPresent(u -> System.out.println("Found: " + u.getName()));
     * }</pre>
     *
     * @param cond the search condition
     * @return an {@code Optional} containing the first matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    Optional<T> findFirst(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Finds the first record matching the condition and maps it using the provided mapper.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> userName = dao.findFirst(
     *     Filters.eq("id", 123),
     *     rs -> rs.getString("name")
     * );
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the function to map the result row
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findFirst(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Finds the first record matching the condition and maps it using a bi-function mapper.
     * The mapper receives both the ResultSet and column labels.
     *
     * <pre>{@code
     * Optional<String> field = dao.findFirst(Filters.orderBy("id"),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result row
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findFirst(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Finds the first record matching the condition, selecting only the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = dao.findFirst(
     *     Arrays.asList("id", "name", "email"),
     *     Filters.eq("status", "ACTIVE")
     * );
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return an {@code Optional} containing the first matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    Optional<T> findFirst(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Finds the first record with the specified properties and maps the result.
     *
     * <pre>{@code
     * Optional<Long> id = dao.findFirst(List.of("id"), Filters.orderBy("id"),
     *         rs -> rs.getLong("id"));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findFirst(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Finds the first record with the specified properties using a bi-function mapper.
     *
     * <pre>{@code
     * Optional<String> field = dao.findFirst(List.of("email"), Filters.orderBy("id"),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findFirst(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Finds at most one record matching the condition, throwing an exception if multiple are found.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = dao.findOnlyOne(Filters.eq("email", "john@example.com"));
     * // Throws DuplicateResultException if multiple users have this email
     * }</pre>
     *
     * @param cond the search condition
     * @return an {@code Optional} containing the single matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     */
    Optional<T> findOnlyOne(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Finds at most one record and maps it, throwing an exception if multiple are found.
     *
     * <pre>{@code
     * Optional<Long> id = dao.findOnlyOne(Filters.eq("email", "ada@example.org"),
     *         rs -> rs.getLong("id"));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findOnlyOne(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record using a bi-function mapper, throwing an exception if multiple are found.
     * The mapper receives both the ResultSet and column labels.
     *
     * <pre>{@code
     * Optional<String> field = dao.findOnlyOne(Filters.eq("email", "ada@example.org"),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findOnlyOne(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record with the specified properties, throwing an exception if multiple are found.
     *
     * <pre>{@code
     * Optional<User> user = dao.findOnlyOne(List.of("id", "name"), Filters.eq("email", "ada@example.org"));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return an {@code Optional} containing the single matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     */
    Optional<T> findOnlyOne(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Finds at most one record with the specified properties and maps it.
     *
     * <pre>{@code
     * Optional<Long> id = dao.findOnlyOne(List.of("id"), Filters.eq("email", "ada@example.org"),
     *         rs -> rs.getLong("id"));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findOnlyOne(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record with the specified properties using a bi-function mapper.
     * Maximum flexibility with property selection, uniqueness, and custom mapping.
     *
     * <pre>{@code
     * Optional<String> field = dao.findOnlyOne(List.of("email"), Filters.eq("email", "ada@example.org"),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     */
    <R> Optional<R> findOnlyOne(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries the value of a single boolean column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalBoolean isActive = dao.queryForBoolean("is_active", Filters.eq("id", 123));
     * if (isActive.orElse(false)) {
     *     // User is active
     * }
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalBoolean} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalBoolean} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code false}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code false}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForBoolean()
     */
    OptionalBoolean queryForBoolean(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single char column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalChar grade = dao.queryForChar("grade", Filters.eq("student_id", 123));
     * if (grade.isPresent()) {
     *     System.out.println("Grade: " + grade.getAsChar());
     * }
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalChar} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalChar} if no record matches the condition. A SQL {@code NULL}
     *         or empty-string value is returned as <i>present</i> holding the primitive default {@code (char) 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} with {@code Character.class} to distinguish SQL {@code NULL}
     *         or an empty string from a real {@code (char) 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForChar()
     */
    OptionalChar queryForChar(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single byte column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalByte status = dao.queryForByte("status", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalByte} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalByte} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForByte()
     */
    OptionalByte queryForByte(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single short column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalShort year = dao.queryForShort("year", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalShort} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalShort} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForShort()
     */
    OptionalShort queryForShort(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single int column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalInt age = dao.queryForInt("age", Filters.eq("id", 123));
     * System.out.println("Age: " + age.orElse(0));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalInt} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalInt} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForInt()
     */
    OptionalInt queryForInt(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single long column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalLong count = dao.queryForLong("count", Filters.eq("category", "A"));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalLong} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalLong} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0L}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0L}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForLong()
     */
    OptionalLong queryForLong(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single float column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalFloat temperature = dao.queryForFloat("temperature", Filters.eq("city", "London"));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalFloat} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalFloat} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0f}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0f}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForFloat()
     */
    OptionalFloat queryForFloat(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single double column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalDouble average = dao.queryForDouble("average", Filters.eq("group_id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalDouble} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalDouble} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0d}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0d}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForDouble()
     */
    OptionalDouble queryForDouble(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single String column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> name = dao.queryForString("name", Filters.eq("id", 123));
     * System.out.println("Name: " + name.orElseIfNull("Unknown"));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForString()
     */
    Nullable<String> queryForString(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single {@code java.sql.Date} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Date> birthDate = dao.queryForDate("birth_date", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForDate()
     */
    Nullable<java.sql.Date> queryForDate(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single {@code java.sql.Time} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Time> startTime = dao.queryForTime("start_time", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForTime()
     */
    Nullable<java.sql.Time> queryForTime(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single {@code java.sql.Timestamp} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Timestamp> createdAt = dao.queryForTimestamp("created_at", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForTimestamp()
     */
    Nullable<java.sql.Timestamp> queryForTimestamp(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries the value of a single byte-array column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<byte[]> data = dao.queryForBytes("data", Filters.eq("id", 1));
     * }</pre>
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForBytes()
     */
    Nullable<byte[]> queryForBytes(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries a single value of the specified type from one column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<BigDecimal> balance = dao.queryForSingleValue(
     *     "balance",
     *     Filters.eq("account_id", 123),
     *     BigDecimal.class
     * );
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return a <i>present</i> {@code Nullable} holding the converted value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForSingleValue(Class)
     */
    <V> Nullable<V> queryForSingleValue(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries a single non-null value of the specified type from one column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     * Unlike {@link #queryForSingleValue(String, Condition, Class)}, a matched value that converts to
     * {@code null} (including SQL {@code NULL} for a type that preserves null) throws {@link NullPointerException}.
     * An empty {@code Optional} means no record matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> email = dao.queryForSingleNonNull(
     *     "email",
     *     Filters.eq("id", 123),
     *     String.class
     * );
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return an {@code Optional} containing the converted non-null value when a record matches, or an empty
     *         {@code Optional} if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *                              is {@code null}
     * @see AbstractQuery#queryForSingleNonNull(Class)
     */
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Queries a single non-null value from one column for the first record matching the condition, mapping it with a custom row mapper.
     * Only the first matching record is read; any remaining matching records are ignored.
     * {@code rowMapper} is also called when the column value is SQL {@code NULL}, so it must handle that case.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<LocalDateTime> createdDate = dao.queryForSingleNonNull(
     *     "created_at",
     *     Filters.and(Filters.eq("id", 123), Filters.isNotNull("created_at")),
     *     rs -> rs.getTimestamp(1).toLocalDateTime()
     * );
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param rowMapper the function to map the selected value
     * @return an {@code Optional} containing the mapped value, or an empty {@code Optional} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForSingleNonNull(String, Condition, Class)
     */
    @Beta
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Queries a unique single value of the specified type from one column, throwing if more than one record matches.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> uniqueEmail = dao.queryForUniqueValue(
     *     "email",
     *     Filters.eq("username", "john_doe"),
     *     String.class
     * );
     * // Throws DuplicateResultException if multiple users have this username
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return a <i>present</i> {@code Nullable} holding the converted value (possibly {@code null} for a
     *         SQL {@code NULL}) when exactly one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @see AbstractQuery#queryForUniqueValue(Class)
     */
    <V> Nullable<V> queryForUniqueValue(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Queries a unique non-null single value of the specified type from one column, throwing if more than one record matches.
     * Combines the uniqueness constraint with a non-null requirement. A matched value that converts to
     * {@code null} (including SQL {@code NULL} for a type that preserves null) throws {@link NullPointerException}.
     * An empty {@code Optional} means no record matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<BigDecimal> balance = dao.queryForUniqueNonNull(
     *     "balance",
     *     Filters.eq("account_number", "ACC123"),
     *     BigDecimal.class
     * );
     * balance.ifPresent(b -> System.out.println("Balance: $" + b));
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return an {@code Optional} containing the converted non-null value when a record matches, or an empty
     *         {@code Optional} if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *                              is {@code null}
     * @see AbstractQuery#queryForUniqueNonNull(Class)
     */
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries a unique non-null value from one column using a custom row mapper, throwing if more than one record matches.
     * {@code rowMapper} is also called when the column value is SQL {@code NULL}, so it must handle that case.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<ZonedDateTime> lastLogin = dao.queryForUniqueNonNull(
     *     "last_login",
     *     Filters.and(Filters.eq("username", "john_doe"), Filters.isNotNull("last_login")),
     *     rs -> ZonedDateTime.ofInstant(
     *         rs.getTimestamp(1).toInstant(),
     *         ZoneId.systemDefault()
     *     )
     * );
     * }</pre>
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param rowMapper the function to map the selected value
     * @return an {@code Optional} containing the unique mapped value, or an empty {@code Optional} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForUniqueNonNull(String, Condition, Class)
     */
    @Beta
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Executes a query and returns the results as a Dataset.
     * A Dataset provides a flexible, column-oriented view of the results.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset ds = dao.query(Filters.gt("age", 18));
     * ds.getColumn("name").forEach(System.out::println);
     * }</pre>
     *
     * @param cond the search condition
     * @return a {@code Dataset} containing the query results; never {@code null} (an empty {@code Dataset} is
     *         returned when no record matches)
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    Dataset query(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Executes a query for specific columns and returns results as a Dataset.
     * Only the specified properties will be included in the result.
     *
     * <pre>{@code
     * Dataset contacts = dao.query(List.of("name", "email"), Filters.eq("active", true));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return a {@code Dataset} containing the query results; never {@code null} (an empty {@code Dataset} is
     *         returned when no record matches)
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    Dataset query(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Executes a query and processes results with a custom result extractor.
     * The ResultSet is passed to the extractor for custom processing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<Long, String> idToName = dao.query(
     *     Filters.isNotNull("id"),
     *     rs -> {
     *         Map<Long, String> map = new HashMap<>();
     *         while (rs.next()) {
     *             map.put(rs.getLong("id"), rs.getString("name"));
     *         }
     *         return map;
     *     }
     * );
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param resultExtractor function to process the ResultSet; it is responsible for iterating the
     *                        {@code ResultSet} and must not save or hold a reference to it after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     */
    <R> R query(final Condition cond, final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Executes a query for specific columns with a custom result extractor.
     *
     * <pre>{@code
     * List<Long> ids = dao.query(List.of("id"), Filters.eq("active", true), rs -> {
     *     List<Long> result = new ArrayList<>();
     *     while (rs.next()) {
     *         result.add(rs.getLong(1));
     *     }
     *     return result;
     * });
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param resultExtractor function to process the ResultSet; it is responsible for iterating the
     *                        {@code ResultSet} and must not save or hold a reference to it after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     */
    <R> R query(final Collection<String> selectPropNames, final Condition cond, final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Executes a query with a bi-function result extractor.
     * The extractor receives both ResultSet and column labels.
     *
     * <pre>{@code
     * String firstField = dao.query(Filters.orderBy("id"),
     *         (rs, labels) -> rs.next() ? labels.get(0) + "=" + rs.getString(1) : "No users");
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param resultExtractor bi-function to process the ResultSet; it receives the {@code ResultSet} and the
     *                        list of column labels, and must not save or hold a reference to the {@code ResultSet}
     *                        after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     */
    <R> R query(final Condition cond, final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Executes a query for specific columns with a bi-function result extractor.
     *
     * <pre>{@code
     * List<String> columns = dao.query(List.of("id", "email"), Filters.eq("active", true),
     *         (rs, labels) -> List.copyOf(labels));
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param resultExtractor bi-function to process the ResultSet; it receives the {@code ResultSet} and the
     *                        list of column labels, and must not save or hold a reference to the {@code ResultSet}
     *                        after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     */
    <R> R query(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Returns a list of all entities matching the specified condition.
     * The results are eagerly loaded into memory.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> activeUsers = dao.list(Filters.eq("status", "ACTIVE"));
     * for (User user : activeUsers) {
     *     System.out.println(user.getName());
     * }
     * }</pre>
     *
     * @param cond the search condition
     * @return a list of matching entities, or an empty list if none match
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    List<T> list(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of results mapped by the provided row mapper.
     * Each row is transformed by the mapper function.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> names = dao.list(
     *     Filters.eq("active", true),
     *     rs -> rs.getString("name")
     * );
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of results mapped by a bi-function row mapper.
     * The mapper receives both ResultSet and column labels for each row.
     *
     * <pre>{@code
     * List<String> fields = dao.list(Filters.eq("active", true),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a filtered list of results mapped by the row mapper.
     * Only rows passing the filter are included in the result.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> adultUsers = dao.list(
     *     Filters.isNotNull("age"),
     *     rs -> rs.getInt("age") >= 18,  // filter
     *     rs -> mapToUser(rs)            // mapper
     * );
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a filtered list using bi-function filter and mapper.
     * Both filter and mapper receive ResultSet and column labels.
     *
     * <pre>{@code
     * List<String> fields = dao.list(Filters.eq("active", true),
     *         (rs, labels) -> labels.size() >= 2 && rs.getString(1) != null,
     *         (rs, labels) -> labels.get(1) + "=" + rs.getString(2));
     * }</pre>
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of entities with only the specified properties populated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = dao.list(
     *     Arrays.asList("id", "name", "email"),
     *     Filters.eq("department", "IT")
     * );
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return a list of partially loaded entities, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    List<T> list(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of selected properties mapped by the row mapper.
     *
     * <pre>{@code
     * List<String> emails = dao.list(List.of("name", "email"), Filters.eq("active", true),
     *         rs -> rs.getString("email"));
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of selected properties mapped by a bi-function mapper.
     * The mapper receives column labels for the selected properties.
     *
     * <pre>{@code
     * List<String> fields = dao.list(List.of("name", "email"), Filters.eq("active", true),
     *         (rs, labels) -> labels.get(0) + "=" + rs.getString(1));
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a filtered list of selected properties mapped by the row mapper.
     *
     * <pre>{@code
     * List<String> emails = dao.list(List.of("name", "email"), Filters.eq("active", true),
     *         rs -> rs.getString("name") != null,
     *         rs -> rs.getString("email"));
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a filtered list with bi-function filter and mapper for selected properties.
     *
     * <pre>{@code
     * List<String> fields = dao.list(List.of("name", "email"), Filters.eq("active", true),
     *         (rs, labels) -> labels.size() >= 2 && rs.getString(1) != null,
     *         (rs, labels) -> labels.get(1) + "=" + rs.getString(2));
     * }</pre>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowFilter rowFilter,
            final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Returns a list of values from a single property/column.
     * A mapped property or column uses the property's JDBC type, including the default for a primitive
     * property when the value is SQL {@code NULL}. Other selections, such as expressions, use
     * {@link com.landawn.abacus.jdbc.JdbcUtil#getColumnValue(java.sql.ResultSet, int)}. The inferred
     * type {@code R} must match the returned values. It does not request a conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> emails = dao.list("email", Filters.eq("newsletter", true));
     * }</pre>
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @return a list of property values, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    default <R> List<R> list(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);

        // Keep dispatch through the mapper overload so DAO overrides and handlers see the call.
        return list(singleSelectPropName, cond, DaoUtil.columnMapper(this, singleSelectPropName));
    }

    /**
     * Returns a list of single property values mapped by the row mapper.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> upperNames = dao.list(
     *     "name",
     *     Filters.isNotNull("name"),
     *     rs -> rs.getString(1).toUpperCase()
     * );
     * }</pre>
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowMapper function to map the property value
     * @return a list of mapped values, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return list(List.of(singleSelectPropName), cond, rowMapper);
    }

    /**
     * Returns a filtered list of single property values.
     * Only values passing the filter are included.
     *
     * <pre>{@code
     * List<String> emails = dao.list("email", Filters.eq("active", true),
     *         rs -> rs.getString(1) != null,
     *         rs -> rs.getString(1).trim());
     * }</pre>
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowFilter predicate to filter values
     * @param rowMapper function to map filtered values
     * @return a list of filtered and mapped values, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond}, {@code rowFilter}, or {@code rowMapper} is
     *                                  {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowFilter, cs.rowFilter);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return list(List.of(singleSelectPropName), cond, rowFilter, rowMapper);
    }

    /**
     * Returns a lazy stream of entities matching the condition. The generated DAO retains any data
     * source selected by an enclosing scope. Otherwise it selects a source during consumption.
     * Even when a literal predicate needs JDBC metadata to resolve its comment syntax, creating
     * and closing the stream without reading it opens no connection.
     * In that case a projection ({@code selectPropNames} of the overloads that take one) that the query
     * builder rejects still fails when the stream is created, unless one of its expressions itself
     * needs the database's comment syntax; such a projection fails on the first read.
     *
     * <p>During consumption, direct connection failures and SQL exceptions surface as
     * {@link UncheckedSQLException}. A checked DAO propagates Spring's {@code CannotGetJdbcConnectionException}.
     * An unchecked DAO translates a Spring acquisition failure caused by an {@link SQLException}
     * to {@link UncheckedSQLException}. Invalid column mappings can cause {@link IllegalArgumentException}.
     * Close the stream with try-with-resources to release its JDBC resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Stream<User> users = dao.stream(Filters.eq("status", "ACTIVE"))) {
     *     users.filter(u -> u.getAge() > 21)
     *          .map(User::getEmail)
     *          .forEach(System.out::println);
     * }
     * }</pre>
     *
     * @param cond the search condition
     * @return lazy stream of matching entities
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @see Filters
     */
    @LazyEvaluation
    Stream<T> stream(final Condition cond) throws IllegalArgumentException;

    /**
     * Returns a lazy Stream with custom row mapping.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Condition)}.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return lazy stream of mapped results
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a lazy Stream with bi-function row mapping.
     * The mapper receives both ResultSet and column labels.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Condition)}.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return lazy stream of mapped results
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a filtered lazy Stream with row mapping.
     * Only rows passing the filter are included in the stream.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Condition)}.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return lazy stream of filtered and mapped results
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a filtered lazy Stream with bi-function filter and mapper.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Condition)}.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return lazy stream of filtered and mapped results
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a lazy stream of entities with the selected properties. Column selection, including
     * the projection order, is fixed when the stream is created. The same routing, resource and
     * exception handling rules as {@link #stream(Condition)} apply.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return lazy stream of partially loaded entities
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     */
    @LazyEvaluation
    Stream<T> stream(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException;

    /**
     * Returns a lazy Stream of selected properties with row mapping.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return lazy stream of mapped results
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException;

    /**
     * Returns a lazy Stream with bi-function mapping for selected properties.
     * The mapper receives column labels for the selected properties.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return lazy stream of mapped results
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException;

    /**
     * Returns a filtered lazy Stream of selected properties with mapping.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return lazy stream of filtered and mapped results
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a lazy stream of selected columns. Both the filter and mapper receive the column labels.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return lazy stream of filtered and mapped results
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     */
    @LazyEvaluation
    <R> Stream<R> stream(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowFilter rowFilter,
            final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException;

    /**
     * Returns a lazy Stream of values from a single property.
     * Values use the same property mapping and fallback as {@link #list(String, Condition)}.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Stream<String> emails = dao.stream("email", Filters.eq("active", true))) {
     *     emails.distinct()
     *           .sorted()
     *           .forEach(System.out::println);
     * }
     * }</pre>
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @return lazy stream of property values
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     */
    @LazyEvaluation
    default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);

        // Keep dispatch through the mapper overload so DAO overrides and handlers see the call.
        return stream(singleSelectPropName, cond, DaoUtil.columnMapper(this, singleSelectPropName));
    }

    /**
     * Returns a lazy Stream of single property values with custom mapping.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowMapper function to map property values
     * @return lazy stream of mapped values
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     */
    @LazyEvaluation
    default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return stream(List.of(singleSelectPropName), cond, rowMapper);
    }

    /**
     * Returns a filtered lazy Stream of single property values.
     * Only values passing the filter are included in the stream.
     * This stream has the same lazy, close, and SQLException wrapping contract as {@link #stream(Collection, Condition)}.
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowFilter predicate to filter values
     * @param rowMapper function to map filtered values
     * @return lazy stream of filtered and mapped values
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond}, {@code rowFilter}, or {@code rowMapper} is
     *                                  {@code null}
     */
    @LazyEvaluation
    default <R> Stream<R> stream(final String singleSelectPropName, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowFilter, cs.rowFilter);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return stream(List.of(singleSelectPropName), cond, rowFilter, rowMapper);
    }

    /**
     * Returns a paginated Stream of query results as Dataset pages.
     * Each element in the stream represents one page of results. The condition must include an outer {@code ORDER BY} for consistent pagination.
     * In a literal predicate, only clauses in the outer query affect ordering and page size. Keywords in
     * quoted values, comments or subqueries do not count. The same rules apply to a literal wrapped in
     * {@code Where} or used as the {@code WHERE} of a {@code Criteria}. A standalone literal
     * {@code ORDER BY} is also accepted. With the MySQL or MariaDB dialect, the check recognizes
     * backslash escapes and {@code #} line comments. Two adjacent minus signs followed by a digit
     * are arithmetic in these dialects.
     * The parameter setter must advance the query. No offset is added automatically. Each query is closed
     * before its page is delivered, and the first empty {@code Dataset} ends the stream without being emitted.
     * Closing the page stream from the setter skips that execution. Closing it during extraction
     * discards the page, and an iterator obtained earlier cannot fetch another page.
     *
     * <p>A generated DAO reuses one data source for all pages in this stream. It keeps any source
     * already selected by an enclosing scope or by dialect detection. Checking a literal's ordering
     * can require a metadata connection when the database product is unspecified. Otherwise a dynamic
     * source is selected when preparing the first page. Each page opens its own query.
     * Keep an enclosing transaction active throughout consumption if all pages must participate in it.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // In this example the first selected column is a positive, unique numeric ID.
     * try (Stream<Dataset> pages = dao.paginate(
     *         Filters.expr("id > ? ORDER BY id"), 100,
     *         (query, previous) -> query.setLong(1, previous == null ? 0L : previous.<Number>get(previous.size() - 1, 0).longValue()))) {
     *     pages.forEach(page -> processPage(page));
     * }
     * }</pre>
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} opens a metadata connection before returning the stream, a direct
     * connection or metadata failure throws {@link UncheckedSQLException} eagerly from this method. A Spring connection
     * acquisition failure (whether eager or during consumption) propagates as {@code CannotGetJdbcConnectionException}
     * from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao}) translates one caused by an
     * {@link SQLException} to {@link UncheckedSQLException}.</p>
     *
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @return stream of Dataset pages
     * @throws IllegalArgumentException if {@code cond} or {@code paramSetter} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} opens a metadata connection and fails directly
     *                               (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    Stream<Dataset> paginate(final Condition cond, final int pageSize, final Jdbc.BiParametersSetter<? super PreparedQuery, ? super Dataset> paramSetter)
            throws IllegalArgumentException;

    /**
     * Returns a paginated Stream with custom result extraction.
     * Uses the same ordering, literal-predicate and data source selection rules as
     * {@link #paginate(Condition, int, Jdbc.BiParametersSetter)}.
     * The parameter setter must advance the query. Each query is closed before its page is delivered,
     * so extracted results must be usable after the result set closes. The first {@code null}, empty array
     * (including a primitive array), or empty {@code Dataset}, {@code Collection}, {@code Map}, {@code Iterable}
     * or {@code Iterator} ends the stream without being emitted. For other result types, return {@code null}
     * when no rows remain. The setter receives the same page instance as the caller. Keep cursor state
     * separately if the caller may consume or change that page, for example by exhausting an iterator.
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} opens a metadata connection before returning the stream, a direct
     * connection or metadata failure throws {@link UncheckedSQLException} eagerly from this method. A Spring connection
     * acquisition failure (whether eager or during consumption) propagates as {@code CannotGetJdbcConnectionException}
     * from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao}) translates one caused by an
     * {@link SQLException} to {@link UncheckedSQLException}. An extractor that returns a
     * {@link java.sql.ResultSet} causes {@link UnsupportedOperationException} during consumption.</p>
     *
     * @param <R> the result type
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @param resultExtractor function to process each page's ResultSet
     * @return stream of processed page results
     * @throws IllegalArgumentException if {@code cond}, {@code paramSetter}, or {@code resultExtractor} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} opens a metadata connection and fails directly
     *                               (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    <R> Stream<R> paginate(final Condition cond, final int pageSize, final Jdbc.BiParametersSetter<? super PreparedQuery, ? super R> paramSetter,
            final Jdbc.ResultExtractor<? extends R> resultExtractor) throws IllegalArgumentException;

    /**
     * Returns a paginated Stream with bi-function result extraction.
     * Uses the same ordering, literal-predicate and data source selection rules as
     * {@link #paginate(Condition, int, Jdbc.BiParametersSetter)}.
     * The extractor receives both ResultSet and column labels for each page.
     * The parameter setter must advance the query. Each query is closed before its page is delivered,
     * so extracted results must be usable after the result set closes. The first {@code null}, empty array
     * (including a primitive array), or empty {@code Dataset}, {@code Collection}, {@code Map}, {@code Iterable}
     * or {@code Iterator} ends the stream without being emitted. For other result types, return {@code null}
     * when no rows remain. The setter receives the same page instance as the caller. Keep cursor state
     * separately if the caller may consume or change that page, for example by exhausting an iterator.
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} opens a metadata connection before returning the stream, a direct
     * connection or metadata failure throws {@link UncheckedSQLException} eagerly from this method. A Spring connection
     * acquisition failure (whether eager or during consumption) propagates as {@code CannotGetJdbcConnectionException}
     * from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao}) translates one caused by an
     * {@link SQLException} to {@link UncheckedSQLException}. An extractor that returns a
     * {@link java.sql.ResultSet} causes {@link UnsupportedOperationException} during consumption.</p>
     *
     * @param <R> the result type
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @param resultExtractor bi-function to process each page
     * @return stream of processed page results
     * @throws IllegalArgumentException if {@code cond}, {@code paramSetter}, or {@code resultExtractor} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} opens a metadata connection and fails directly
     *                               (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    <R> Stream<R> paginate(final Condition cond, final int pageSize, final Jdbc.BiParametersSetter<? super PreparedQuery, ? super R> paramSetter,
            final Jdbc.BiResultExtractor<? extends R> resultExtractor) throws IllegalArgumentException;

    /**
     * Returns a paginated Stream with selected properties as Dataset pages.
     * Uses the same ordering, literal-predicate and data source selection rules as
     * {@link #paginate(Condition, int, Jdbc.BiParametersSetter)}.
     * Only specified properties are included in each page.
     * The parameter setter must advance the query. No offset is added automatically. Each query is closed
     * before its page is delivered, and the first empty {@code Dataset} ends the stream without being emitted.
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} or {@code selectPropNames} opens a metadata connection before
     * returning the stream, a direct connection or metadata failure throws {@link UncheckedSQLException} eagerly from
     * this method. A Spring connection acquisition failure (whether eager or during consumption) propagates as
     * {@code CannotGetJdbcConnectionException} from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao})
     * translates one caused by an {@link SQLException} to {@link UncheckedSQLException}.</p>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @return stream of Dataset pages with selected properties
     * @throws IllegalArgumentException if {@code cond} or {@code paramSetter} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} or {@code selectPropNames} opens a metadata
     *                               connection and fails directly (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    Stream<Dataset> paginate(final Collection<String> selectPropNames, final Condition cond, final int pageSize,
            final Jdbc.BiParametersSetter<? super PreparedQuery, ? super Dataset> paramSetter) throws IllegalArgumentException;

    /**
     * Returns a paginated Stream of selected properties with custom extraction.
     * Uses the same ordering, literal-predicate and data source selection rules as
     * {@link #paginate(Condition, int, Jdbc.BiParametersSetter)}.
     * The parameter setter must advance the query. Each query is closed before its page is delivered,
     * so extracted results must be usable after the result set closes. The first {@code null}, empty array
     * (including a primitive array), or empty {@code Dataset}, {@code Collection}, {@code Map}, {@code Iterable}
     * or {@code Iterator} ends the stream without being emitted. For other result types, return {@code null}
     * when no rows remain. The setter receives the same page instance as the caller. Keep cursor state
     * separately if the caller may consume or change that page, for example by exhausting an iterator.
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} or {@code selectPropNames} opens a metadata connection before
     * returning the stream, a direct connection or metadata failure throws {@link UncheckedSQLException} eagerly from
     * this method. A Spring connection acquisition failure (whether eager or during consumption) propagates as
     * {@code CannotGetJdbcConnectionException} from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao})
     * translates one caused by an {@link SQLException} to {@link UncheckedSQLException}. An extractor that returns a
     * {@link java.sql.ResultSet} causes {@link UnsupportedOperationException} during consumption.</p>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @param resultExtractor function to process each page
     * @return stream of processed page results
     * @throws IllegalArgumentException if {@code cond}, {@code paramSetter}, or {@code resultExtractor} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} or {@code selectPropNames} opens a metadata
     *                               connection and fails directly (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    <R> Stream<R> paginate(final Collection<String> selectPropNames, final Condition cond, final int pageSize,
            final Jdbc.BiParametersSetter<? super PreparedQuery, ? super R> paramSetter, final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException;

    /**
     * Returns a paginated Stream with bi-function extraction for selected properties.
     * Uses the same ordering, literal-predicate and data source selection rules as
     * {@link #paginate(Condition, int, Jdbc.BiParametersSetter)}.
     * The parameter setter must advance the query. Each query is closed before its page is delivered,
     * so extracted results must be usable after the result set closes. The first {@code null}, empty array
     * (including a primitive array), or empty {@code Dataset}, {@code Collection}, {@code Map}, {@code Iterable}
     * or {@code Iterator} ends the stream without being emitted. For other result types, return {@code null}
     * when no rows remain. The setter receives the same page instance as the caller. Keep cursor state
     * separately if the caller may consume or change that page, for example by exhausting an iterator.
     *
     * <p>Page queries and callbacks run during stream consumption. Direct (non-Spring) connection acquisition failures
     * and any {@link SQLException} from preparing or executing a page, setting parameters, or extracting results are
     * thrown/wrapped as {@link UncheckedSQLException} when the stream is consumed. However, when the database product is
     * unspecified and dialect detection on {@code cond} or {@code selectPropNames} opens a metadata connection before
     * returning the stream, a direct connection or metadata failure throws {@link UncheckedSQLException} eagerly from
     * this method. A Spring connection acquisition failure (whether eager or during consumption) propagates as
     * {@code CannotGetJdbcConnectionException} from a checked DAO; an unchecked DAO (such as an {@link UncheckedDao})
     * translates one caused by an {@link SQLException} to {@link UncheckedSQLException}. An extractor that returns a
     * {@link java.sql.ResultSet} causes {@link UnsupportedOperationException} during consumption.</p>
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the condition, which must include an outer {@code ORDER BY} for consistent pagination
     * @param pageSize the number of records per page, applied unless {@code cond} already has an outer {@code LIMIT}, {@code OFFSET} or {@code FETCH} clause.
     *                 Also used as a fetch size hint, capped by any statement row limit. A negative (streaming) fetch size
     *                 already set on the page statement is kept.
     * @param paramSetter function to set parameters for the next page based on the previous page's result
     *                   (the second argument is {@code null} when fetching the first page)
     * @param resultExtractor bi-function to process each page
     * @return stream of processed page results
     * @throws IllegalArgumentException if {@code cond}, {@code paramSetter}, or {@code resultExtractor} is {@code null}, {@code pageSize} is not positive,
     *                                  or {@code cond} does not include an {@code orderBy} clause,
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if eager dialect detection on {@code cond} or {@code selectPropNames} opens a metadata
     *                               connection and fails directly (or, on an unchecked DAO, with a SQL-caused Spring acquisition failure)
     */
    @Beta
    @LazyEvaluation
    <R> Stream<R> paginate(final Collection<String> selectPropNames, final Condition cond, final int pageSize,
            final Jdbc.BiParametersSetter<? super PreparedQuery, ? super R> paramSetter, final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException;

    /**
     * Iterates over query results, applying the row consumer to each row.
     * Rows are passed directly to the callback. JDBC drivers can still buffer rows internally.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.forEach(
     *     Filters.eq("status", "PENDING"),
     *     rs -> processRecord(rs.getLong("id"), rs.getString("data"))
     * );
     * }</pre>
     *
     * @param cond the search condition
     * @param rowConsumer consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Condition cond, final Jdbc.RowConsumer rowConsumer) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over results with a bi-consumer receiving ResultSet and column labels.
     *
     * <pre>{@code
     * dao.forEach(Filters.eq("active", true),
     *         (rs, labels) -> System.out.println(labels.get(0) + "=" + rs.getString(1)));
     * }</pre>
     *
     * @param cond the search condition
     * @param rowConsumer bi-consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Condition cond, final Jdbc.BiRowConsumer rowConsumer) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over filtered results, processing only rows that pass the filter.
     *
     * <pre>{@code
     * dao.forEach(Filters.eq("active", true),
     *         rs -> rs.getString("name") != null,
     *         rs -> System.out.println(rs.getString("email")));
     * }</pre>
     *
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowConsumer consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over filtered results with bi-function filter and consumer.
     * Both receive ResultSet and column labels.
     *
     * <pre>{@code
     * dao.forEach(Filters.eq("active", true),
     *         (rs, labels) -> labels.size() >= 2 && rs.getString(1) != null,
     *         (rs, labels) -> System.out.println(labels.get(1) + "=" + rs.getString(2)));
     * }</pre>
     *
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowConsumer bi-consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over selected properties, applying the consumer to each row.
     * Only specified properties are retrieved and processed.
     *
     * <pre>{@code
     * dao.forEach(List.of("name", "email"), Filters.eq("active", true),
     *         rs -> System.out.println(rs.getString("email")));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over selected properties with a bi-consumer.
     * The consumer receives column labels for the selected properties.
     *
     * <pre>{@code
     * dao.forEach(List.of("name", "email"), Filters.eq("active", true),
     *         (rs, labels) -> System.out.println(labels.get(0) + "=" + rs.getString(1)));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer bi-consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over filtered results of selected properties.
     *
     * <pre>{@code
     * dao.forEach(List.of("name", "email"), Filters.eq("active", true),
     *         rs -> rs.getString("name") != null,
     *         rs -> System.out.println(rs.getString("email")));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowConsumer consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over filtered results of selected properties with a bi-function filter and consumer.
     * Both the filter and the consumer receive the ResultSet and column labels.
     *
     * <pre>{@code
     * dao.forEach(List.of("name", "email"), Filters.eq("active", true),
     *         (rs, labels) -> labels.size() >= 2 && rs.getString(1) != null,
     *         (rs, labels) -> System.out.println(labels.get(1) + "=" + rs.getString(2)));
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowConsumer bi-consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     */
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Iterates over results using a disposable object array consumer.
     * The array is reused for each row to minimize object allocation. A column whose label names a property of the
     * entity class (or its column) is read with that property's type, any other column with
     * {@link com.landawn.abacus.jdbc.JdbcUtil#getColumnValue(java.sql.ResultSet, int)}.
     *
     * <p><b>WARNING:</b> Do not store or cache the array parameter as it is reused for every row.</p>
     *
     * <p>A {@link RuntimeException} thrown by {@code rowConsumer} propagates to the caller and ends the
     * iteration; the statement and result set are still closed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.foreach(
     *     Arrays.asList("id", "name", "age"),
     *     Filters.gt("age", 18),
     *     row -> {
     *         Long id = (Long) row.get(0);
     *         String name = (String) row.get(1);
     *         Integer age = (Integer) row.get(2);
     *         // Process immediately, don't store row
     *     }
     * );
     * }</pre>
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *                        (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer consumer that receives reusable row array
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *                                  or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    @Beta
    default void foreach(final Collection<String> selectPropNames, final Condition cond, final Consumer<DisposableObjArray> rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowConsumer, cs.rowConsumer);

        forEach(selectPropNames, cond, DaoUtil.disposableRowConsumer(this, rowConsumer));
    }

    /**
     * Iterates over all results using a disposable object array consumer.
     * Uses the default mapped columns and the same conversion rules as
     * {@link #foreach(Collection, Condition, Consumer)}.
     *
     * <p><b>WARNING:</b> Do not store or cache the array parameter as it is reused for every row.</p>
     *
     * <p>A {@link RuntimeException} thrown by {@code rowConsumer} propagates to the caller and ends the
     * iteration; the statement and result set are still closed.</p>
     *
     * <pre>{@code
     * dao.foreach(Filters.eq("active", true), row -> {
     *     Object firstColumn = row.get(0);
     *     System.out.println(firstColumn);
     * });
     * }</pre>
     *
     * @param cond the search condition
     * @param rowConsumer consumer that receives reusable row array
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     */
    @Beta
    default void foreach(final Condition cond, final Consumer<DisposableObjArray> rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowConsumer, cs.rowConsumer);

        forEach(cond, DaoUtil.disposableRowConsumer(this, rowConsumer));
    }

}
