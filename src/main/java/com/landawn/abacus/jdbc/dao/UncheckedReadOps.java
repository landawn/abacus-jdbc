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
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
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
 * Unchecked-exception read capability: the {@link ReadOps} operations re-declared to throw
 * {@link UncheckedSQLException} instead of {@link SQLException}.
 * Selections use the same property mappings and result labels as {@link ReadOps}.
 * A generated DAO uses one data source for all pages of a {@code paginate} stream.
 * Dialect detection or an enclosing scope can select that source before the first page is read.
 * Closing the page stream from the setter skips that execution. Closing it during extraction discards the page.
 *
 * <p>Besides the per-method argument checks, every read that takes a {@code Condition} or selected
 * property names throws {@link IllegalArgumentException} for SQL text it cannot pass on safely, for
 * example a literal predicate with an unclosed block comment or a selected expression that contains a
 * comment. A lazy stream can report this when it is first read.</p>
 *
 * <p><b>&#9888; Warning:</b> The caller owns streams returned by this API and must close them. Fetch
 * size is a driver hint, not a portable guarantee of cursor streaming or bounded memory use.
 * During acquisition, a Spring failure with an SQL cause is translated to {@link UncheckedSQLException}.
 * Other Spring acquisition failures propagate unchanged.</p>
 *
 * <p><b>&#9888; Warning:</b> Callback overloads that expose {@link DisposableObjArray} may reuse the
 * same array for subsequent rows; copy it before retaining it. Results described as the "first"
 * rows are deterministic only when the query supplies an ordering.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see ReadOps
 * @see UncheckedDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
sealed interface UncheckedReadOps<T, TD extends UncheckedDaoBase<T, TD>> extends ReadOps<T, TD>, UncheckedDaoBase<T, TD>
        permits UncheckedCrudReadOps, UncheckedReadOnlyDao, UncheckedDao, UncheckedNonUpdateDao {
    /**
     * Checks if at least one record exists that matches the specified condition.
     *
     * @param cond the condition to check
     * @return {@code true} if at least one matching record exists
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#exists()
     * @see <a href="Dao.html#exists(com.landawn.abacus.query.condition.Condition)">Example for Dao.exists</a>
     */
    @Override
    boolean exists(final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns {@code true} when no row matches the condition.
     *
     * @param cond the condition to check
     * @return {@code true} if no matching records exist
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see #exists(Condition)
     * @see <a href="Dao.html#notExists(com.landawn.abacus.query.condition.Condition)">Example for Dao.notExists</a>
     */
    @Beta
    @Override
    default boolean notExists(final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        return !exists(cond);
    }

    /**
     * Counts records matching the condition. A standalone {@code Limit} or {@code OrderBy}
     * and those clauses in an ungrouped {@code Criteria} are ignored. The DAO also removes
     * trailing order and paging clauses from literal predicates as described in
     * <a href="Dao.html#count(com.landawn.abacus.query.condition.Condition)">{@code Dao.count(Condition)}</a>.
     *
     * <p>For a grouped {@code Criteria}, the database applies the ordering and limits to the groups.
     * These clauses must be valid with the {@code COUNT(*)} projection.</p>
     *
     * @param cond the condition for counting
     * @return the matching row count (the first group's count for a grouped query), or {@code 0} for no results
     * @throws IllegalArgumentException if {@code cond} is {@code null} or contains an unsupported literal or comment
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws ArithmeticException if the matching row count exceeds the range of an {@code int}
     * @see <a href="Dao.html#count(com.landawn.abacus.query.condition.Condition)">Example for Dao.count</a>
     */
    @Override
    int count(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, ArithmeticException;

    /**
     * Finds the first record that matches the specified condition.
     *
     * @param cond the search condition
     * @return an {@code Optional} containing the first matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#findFirst(com.landawn.abacus.query.condition.Condition)">Example for Dao.findFirst</a>
     */
    @Override
    Optional<T> findFirst(final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Finds the first record matching the condition and maps it using the provided mapper.
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the function to map the result row
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findFirst(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.findFirst</a>
     */
    @Override
    <R> Optional<R> findFirst(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Finds the first record matching the condition and maps it using a bi-function mapper.
     * The mapper receives both the ResultSet and column labels.
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result row
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findFirst(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.findFirst</a>
     */
    @Override
    <R> Optional<R> findFirst(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Finds the first record matching the condition, selecting only the specified properties.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return an {@code Optional} containing the first matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type,
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#findFirst(java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for Dao.findFirst</a>
     */
    @Override
    Optional<T> findFirst(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Finds the first record with the specified properties and maps the result.
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findFirst(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.findFirst</a>
     */
    @Override
    <R> Optional<R> findFirst(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Finds the first record with the specified properties using a bi-function mapper.
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the first matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findFirst(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.findFirst</a>
     */
    @Override
    <R> Optional<R> findFirst(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Finds at most one record matching the condition, throwing an exception if multiple are found.
     *
     * @param cond the search condition
     * @return an {@code Optional} containing the single matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the condition
     * @see <a href="Dao.html#findOnlyOne(com.landawn.abacus.query.condition.Condition)">Example for Dao.findOnlyOne</a>
     */
    @Override
    Optional<T> findOnlyOne(final Condition cond) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Finds at most one record and maps it, throwing an exception if multiple are found.
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findOnlyOne(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.findOnlyOne</a>
     */
    @Override
    <R> Optional<R> findOnlyOne(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record using a bi-function mapper, throwing an exception if multiple are found.
     * The mapper receives both the ResultSet and column labels.
     *
     * @param <R> the result type after applying the mapping function
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findOnlyOne(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.findOnlyOne</a>
     */
    @Override
    <R> Optional<R> findOnlyOne(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record with the specified properties, throwing an exception if multiple are found.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return an {@code Optional} containing the single matching entity, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type,
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the condition
     * @see <a href="Dao.html#findOnlyOne(java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for Dao.findOnlyOne</a>
     */
    @Override
    Optional<T> findOnlyOne(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Finds at most one record with the specified properties and maps it.
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findOnlyOne(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.findOnlyOne</a>
     */
    @Override
    <R> Optional<R> findOnlyOne(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Finds at most one record with the specified properties using a bi-function mapper.
     * Maximum flexibility with property selection, uniqueness, and custom mapping.
     *
     * @param <R> the result type after applying the mapping function
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper the bi-function to map the result
     * @return an {@code Optional} containing the mapped result, or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the single matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see <a href="Dao.html#findOnlyOne(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.findOnlyOne</a>
     */
    @Override
    <R> Optional<R> findOnlyOne(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries the value of a single boolean column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalBoolean} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalBoolean} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code false}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code false}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForBoolean()
     * @see <a href="Dao.html#queryForBoolean(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForBoolean</a>
     */
    @Override
    OptionalBoolean queryForBoolean(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single char column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalChar} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalChar} if no record matches the condition. A SQL {@code NULL}
     *         or empty-string value is returned as <i>present</i> holding the primitive default {@code (char) 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} with {@code Character.class} to distinguish SQL {@code NULL}
     *         or an empty string from a real {@code (char) 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForChar()
     * @see <a href="Dao.html#queryForChar(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForChar</a>
     */
    @Override
    OptionalChar queryForChar(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single byte column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalByte} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalByte} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForByte()
     * @see <a href="Dao.html#queryForByte(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForByte</a>
     */
    @Override
    OptionalByte queryForByte(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single short column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalShort} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalShort} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForShort()
     * @see <a href="Dao.html#queryForShort(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForShort</a>
     */
    @Override
    OptionalShort queryForShort(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single int column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalInt} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalInt} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForInt()
     * @see <a href="Dao.html#queryForInt(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForInt</a>
     */
    @Override
    OptionalInt queryForInt(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single long column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalLong} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalLong} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0L}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0L}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForLong()
     * @see <a href="Dao.html#queryForLong(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForLong</a>
     */
    @Override
    OptionalLong queryForLong(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single float column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalFloat} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalFloat} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0f}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0f}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForFloat()
     * @see <a href="Dao.html#queryForFloat(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForFloat</a>
     */
    @Override
    OptionalFloat queryForFloat(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single double column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return an {@code OptionalDouble} holding the selected value when at least one record matches,
     *         or an empty {@code OptionalDouble} if no record matches the condition. A SQL {@code NULL}
     *         value is returned as <i>present</i> holding the primitive default {@code 0d}; use
     *         {@link #queryForSingleValue(String, Condition, Class)} to distinguish SQL {@code NULL} from a real {@code 0d}.
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForDouble()
     * @see <a href="Dao.html#queryForDouble(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForDouble</a>
     */
    @Override
    OptionalDouble queryForDouble(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single String column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForString()
     * @see <a href="Dao.html#queryForString(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForString</a>
     */
    @Override
    Nullable<String> queryForString(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single {@code java.sql.Date} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForDate()
     * @see <a href="Dao.html#queryForDate(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForDate</a>
     */
    @Override
    Nullable<java.sql.Date> queryForDate(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single {@code java.sql.Time} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForTime()
     * @see <a href="Dao.html#queryForTime(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForTime</a>
     */
    @Override
    Nullable<java.sql.Time> queryForTime(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single {@code java.sql.Timestamp} column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForTimestamp()
     * @see <a href="Dao.html#queryForTimestamp(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForTimestamp</a>
     */
    @Override
    Nullable<java.sql.Timestamp> queryForTimestamp(final String singleSelectPropName, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries the value of a single byte-array column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     *
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @return a <i>present</i> {@code Nullable} holding the selected value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForBytes()
     * @see <a href="Dao.html#queryForBytes(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.queryForBytes</a>
     */
    @Override
    Nullable<byte[]> queryForBytes(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries a single value of the specified type from one column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return a <i>present</i> {@code Nullable} holding the converted value (possibly {@code null} for a
     *         SQL {@code NULL}) when at least one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForSingleValue(Class)
     * @see <a href="Dao.html#queryForSingleValue(java.lang.String,com.landawn.abacus.query.condition.Condition,java.lang.Class)">Example for Dao.queryForSingleValue</a>
     */
    @Override
    <V> Nullable<V> queryForSingleValue(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries a single non-null value of the specified type from one column for the first record matching the condition.
     * Only the first matching record is read; any remaining matching records are ignored.
     * Unlike {@link #queryForSingleValue(String, Condition, Class)}, a matched value that converts to
     * {@code null} (including SQL {@code NULL} for a type that preserves null) throws {@link NullPointerException}.
     * An empty {@code Optional} means no record matched.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return an {@code Optional} containing the converted non-null value when a record matches, or an empty
     *         {@code Optional} if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *         is {@code null}
     * @see AbstractQuery#queryForSingleNonNull(Class)
     * @see <a href="Dao.html#queryForSingleNonNull(java.lang.String,com.landawn.abacus.query.condition.Condition,java.lang.Class)">Example for Dao.queryForSingleNonNull</a>
     */
    @Override
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Queries a single non-null value from one column for the first record matching the condition, mapping it with a custom row mapper.
     * Only the first matching record is read; any remaining matching records are ignored.
     * {@code rowMapper} is also called when the column value is SQL {@code NULL}, so it must handle that case.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param rowMapper the function to map the selected value
     * @return an {@code Optional} containing the mapped value, or an empty {@code Optional} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForSingleNonNull(String, Condition, Class)
     * @see <a href="Dao.html#queryForSingleNonNull(java.lang.String,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.queryForSingleNonNull</a>
     */
    @Beta
    @Override
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Queries a unique single value of the specified type from one column, throwing if more than one record matches.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return a <i>present</i> {@code Nullable} holding the converted value (possibly {@code null} for a
     *         SQL {@code NULL}) when exactly one record matches, or an empty {@code Nullable} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the condition
     * @see AbstractQuery#queryForUniqueValue(Class)
     * @see <a href="Dao.html#queryForUniqueValue(java.lang.String,com.landawn.abacus.query.condition.Condition,java.lang.Class)">Example for Dao.queryForUniqueValue</a>
     */
    @Override
    <V> Nullable<V> queryForUniqueValue(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Queries a unique non-null single value of the specified type from one column, throwing if more than one record matches.
     * Combines the uniqueness constraint with a non-null requirement. A matched value that converts to
     * {@code null} (including SQL {@code NULL} for a type that preserves null) throws {@link NullPointerException}.
     * An empty {@code Optional} means no record matched.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param targetValueType the class of the target value type to convert the column value to
     * @return an {@code Optional} containing the converted non-null value when a record matches, or an empty
     *         {@code Optional} if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *         is {@code null}
     * @see AbstractQuery#queryForUniqueNonNull(Class)
     * @see <a href="Dao.html#queryForUniqueNonNull(java.lang.String,com.landawn.abacus.query.condition.Condition,java.lang.Class)">Example for Dao.queryForUniqueNonNull</a>
     */
    @Override
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final Condition cond, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries a unique non-null value from one column using a custom row mapper, throwing if more than one record matches.
     * {@code rowMapper} is also called when the column value is SQL {@code NULL}, so it must handle that case.
     *
     * @param <V> the value type
     * @param singleSelectPropName the name of the single property/column to select
     * @param cond the search condition
     * @param rowMapper the function to map the selected value
     * @return an {@code Optional} containing the unique mapped value, or an empty {@code Optional} if no record
     *         matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForUniqueNonNull(String, Condition, Class)
     * @see <a href="Dao.html#queryForUniqueNonNull(java.lang.String,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.queryForUniqueNonNull</a>
     */
    @Beta
    @Override
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Executes a query and returns the results as a Dataset.
     * A Dataset provides a flexible, column-oriented view of the results.
     *
     * @param cond the search condition
     * @return a {@code Dataset} containing the query results; never {@code null} (an empty {@code Dataset} is
     *         returned when no record matches)
     * @throws IllegalArgumentException if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#query(com.landawn.abacus.query.condition.Condition)">Example for Dao.query</a>
     */
    @Override
    Dataset query(final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Executes a query for specific columns and returns results as a Dataset.
     * Only the specified properties will be included in the result.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return a {@code Dataset} containing the query results; never {@code null} (an empty {@code Dataset} is
     *         returned when no record matches)
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#query(java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for Dao.query</a>
     */
    @Override
    Dataset query(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Executes a query and processes results with a custom result extractor.
     * The ResultSet is passed to the extractor for custom processing.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param resultExtractor function to process the ResultSet; it is responsible for iterating the
     *         {@code ResultSet} and must not save or hold a reference to it after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     * @see <a href="Dao.html#query(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.ResultExtractor)">Example for Dao.query</a>
     */
    @Override
    <R> R query(final Condition cond, final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Executes a query for specific columns with a custom result extractor.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param resultExtractor function to process the ResultSet; it is responsible for iterating the
     *         {@code ResultSet} and must not save or hold a reference to it after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     * @see <a href="Dao.html#query(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.ResultExtractor)">Example for Dao.query</a>
     */
    @Override
    <R> R query(final Collection<String> selectPropNames, final Condition cond, final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Executes a query with a bi-function result extractor.
     * The extractor receives both ResultSet and column labels.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param resultExtractor bi-function to process the ResultSet; it receives the {@code ResultSet} and the
     *         list of column labels, and must not save or hold a reference to the {@code ResultSet}
     *         after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     * @see <a href="Dao.html#query(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiResultExtractor)">Example for Dao.query</a>
     */
    @Override
    <R> R query(final Condition cond, final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Executes a query for specific columns with a bi-function result extractor.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param resultExtractor bi-function to process the ResultSet; it receives the {@code ResultSet} and the
     *         list of column labels, and must not save or hold a reference to the {@code ResultSet}
     *         after returning
     * @return the result produced by {@code resultExtractor} (may be {@code null} if the extractor returns {@code null})
     * @throws IllegalArgumentException if {@code cond} or {@code resultExtractor} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws UnsupportedOperationException if {@code resultExtractor} returns a {@link java.sql.ResultSet}
     * @see <a href="Dao.html#query(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiResultExtractor)">Example for Dao.query</a>
     */
    @Override
    <R> R query(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Returns a list of all entities matching the specified condition.
     * The results are eagerly loaded into memory.
     *
     * @param cond the search condition
     * @return a list of matching entities, or an empty list if none match
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#list(com.landawn.abacus.query.condition.Condition)">Example for Dao.list</a>
     */
    @Override
    List<T> list(final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of results mapped by the provided row mapper.
     * Each row is transformed by the mapper function.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of results mapped by a bi-function row mapper.
     * The mapper receives both ResultSet and column labels for each row.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a filtered list of results mapped by the row mapper.
     * Only rows passing the filter are included in the result.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowFilter,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a filtered list using bi-function filter and mapper.
     * Both filter and mapper receive ResultSet and column labels.
     *
     * @param <R> the result type
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowFilter,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of entities with only the specified properties populated.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @return a list of partially loaded entities, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or selected result columns cannot be mapped to the entity type,
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#list(java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for Dao.list</a>
     */
    @Override
    List<T> list(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of selected properties mapped by the row mapper.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of selected properties mapped by a bi-function mapper.
     * The mapper receives column labels for the selected properties.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowMapper bi-function to map each row
     * @return a list of mapped results, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code cond} or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a filtered list of selected properties mapped by the row mapper.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowMapper function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowFilter,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a filtered list with bi-function filter and mapper for selected properties.
     *
     * @param <R> the result type
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowMapper bi-function to map filtered rows
     * @return a list of filtered and mapped results, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowMapper} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowFilter,com.landawn.abacus.jdbc.Jdbc.BiRowMapper)">Example for Dao.list</a>
     */
    @Override
    <R> List<R> list(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowFilter rowFilter,
            final Jdbc.BiRowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Returns a list of values from a single property/column.
     * A mapped property or column uses the property's JDBC type, including the default for a primitive
     * property when the value is SQL {@code NULL}. Other selections, such as expressions, use
     * {@link com.landawn.abacus.jdbc.JdbcUtil#getColumnValue(java.sql.ResultSet, int)}. The inferred
     * type {@code R} must match the returned values. It does not request a conversion.
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @return a list of property values, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#list(java.lang.String,com.landawn.abacus.query.condition.Condition)">Example for Dao.list</a>
     */
    @Override
    default <R> List<R> list(final String singleSelectPropName, final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);

        // Keep dispatch through the mapper overload so DAO overrides and handlers see the call.
        return list(singleSelectPropName, cond, DaoUtil.columnMapper(this, singleSelectPropName));
    }

    /**
     * Returns a list of single property values mapped by the row mapper.
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowMapper function to map the property value
     * @return a list of mapped values, or an empty list if no record matches the condition
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.lang.String,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return list(List.of(singleSelectPropName), cond, rowMapper);
    }

    /**
     * Returns a filtered list of single property values.
     * Only values passing the filter are included.
     *
     * @param <R> the result type
     * @param singleSelectPropName the single property to select
     * @param cond the search condition
     * @param rowFilter predicate to filter values
     * @param rowMapper function to map filtered values
     * @return a list of filtered and mapped values, or an empty list if no record matches or passes the filter
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null} or blank, or if {@code cond}, {@code rowFilter}, or {@code rowMapper} is
     *         {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#list(java.lang.String,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowFilter,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for Dao.list</a>
     */
    @Override
    default <R> List<R> list(final String singleSelectPropName, final Condition cond, final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends R> rowMapper) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotBlank(singleSelectPropName, cs.singleSelectPropName);
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowFilter, cs.rowFilter);
        N.checkArgNotNull(rowMapper, cs.rowMapper);

        return list(List.of(singleSelectPropName), cond, rowFilter, rowMapper);
    }

    /**
     * Iterates over query results, applying the row consumer to each row.
     * Rows are passed directly to the callback. JDBC drivers can still buffer rows internally.
     *
     * @param cond the search condition
     * @param rowConsumer consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Condition cond, final Jdbc.RowConsumer rowConsumer) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over results with a bi-consumer receiving ResultSet and column labels.
     *
     * @param cond the search condition
     * @param rowConsumer bi-consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Condition cond, final Jdbc.BiRowConsumer rowConsumer) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over filtered results, processing only rows that pass the filter.
     *
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowConsumer consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowFilter,com.landawn.abacus.jdbc.Jdbc.RowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over filtered results with bi-function filter and consumer.
     * Both receive ResultSet and column labels.
     *
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowConsumer bi-consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowFilter,com.landawn.abacus.jdbc.Jdbc.BiRowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over selected properties, applying the consumer to each row.
     * Only specified properties are retrieved and processed.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over selected properties with a bi-consumer.
     * The consumer receives column labels for the selected properties.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer bi-consumer to process each row
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over filtered results of selected properties.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter predicate to filter rows
     * @param rowConsumer consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.RowFilter,com.landawn.abacus.jdbc.Jdbc.RowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.RowFilter rowFilter, final Jdbc.RowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Iterates over filtered results of selected properties with a bi-function filter and consumer.
     * Both the filter and the consumer receive the ResultSet and column labels.
     *
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowFilter bi-predicate to filter rows
     * @param rowConsumer bi-consumer for filtered rows
     * @throws IllegalArgumentException if {@code cond}, {@code rowFilter}, or {@code rowConsumer} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @see <a href="Dao.html#forEach(java.util.Collection,com.landawn.abacus.query.condition.Condition,com.landawn.abacus.jdbc.Jdbc.BiRowFilter,com.landawn.abacus.jdbc.Jdbc.BiRowConsumer)">Example for Dao.forEach</a>
     */
    @Override
    void forEach(final Collection<String> selectPropNames, final Condition cond, final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException;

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
     * @param selectPropNames the properties to select, or {@code null} or empty to select the default mapped columns
     *         (must not contain {@code null} or blank elements)
     * @param cond the search condition
     * @param rowConsumer consumer that receives reusable row array
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null},
     *         or if {@code selectPropNames} contains a {@code null}, empty or blank element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#foreach(java.util.Collection,com.landawn.abacus.query.condition.Condition,java.util.function.Consumer)">Example for Dao.foreach</a>
     */
    @Beta
    @Override
    default void foreach(final Collection<String> selectPropNames, final Condition cond, final Consumer<DisposableObjArray> rowConsumer)
            throws IllegalArgumentException, UncheckedSQLException {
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
     * @param cond the search condition
     * @param rowConsumer consumer that receives reusable row array
     * @throws IllegalArgumentException if {@code cond} or {@code rowConsumer} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see <a href="Dao.html#foreach(com.landawn.abacus.query.condition.Condition,java.util.function.Consumer)">Example for Dao.foreach</a>
     */
    @Beta
    @Override
    default void foreach(final Condition cond, final Consumer<DisposableObjArray> rowConsumer) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(cond, cs.cond);
        N.checkArgNotNull(rowConsumer, cs.rowConsumer);

        forEach(cond, DaoUtil.disposableRowConsumer(this, rowConsumer));
    }

}
