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

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.BatchProjection;
import com.landawn.abacus.jdbc.CallableQuery;
import com.landawn.abacus.jdbc.IsolationLevel;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * A data access object for reading, inserting, updating and deleting rows mapped to {@code T}.
 * Use {@link CrudDao} to look up rows by primary key or retrieve generated keys from inserts.
 * {@link ReadOnlyDao} exposes built-in reads. {@link NonUpdateDao} also supports inserts.
 *
 * <p>Synchronous statement execution propagates {@link SQLException}. Connection acquisition and transaction
 * management may throw {@link UncheckedSQLException}. Spring reports connection acquisition failures through
 * {@code CannotGetJdbcConnectionException}. See {@link UncheckedDao} for the unchecked API.</p>
 *
 * <p>Project only the columns you need. Close queries and streams when their results are no longer needed,
 * including when iteration ends early. An executor can run tasks on another thread, where the caller's
 * thread-bound transaction is unavailable.</p>
 *
 * <p>Built-in reads and updates use the selected columns and update-map entries captured before
 * a cache lookup or SQL dialect lookup can call an overridden {@code dataSource()}. The copies
 * are shallow. Keep mapped objects and the values in an update map stable during the call.</p>
 *
 * <p><b>Usage examples</b></p>
 * <pre>{@code
 * public interface UserDao extends Dao<User, UserDao> {
 *     @Query("INSERT INTO users (id, first_name, last_name, email) VALUES (:id, :firstName, :lastName, :email)")
 *     void insertWithId(User user) throws SQLException;
 *
 *     @Query("UPDATE users SET first_name = :firstName, last_name = :lastName WHERE id = :id")
 *     int updateFirstAndLastName(@Bind("firstName") String newFirstName,
 *                                @Bind("lastName") String newLastName,
 *                                @Bind("id") long id) throws SQLException;
 *
 *     @Query("SELECT first_name, last_name FROM users WHERE id = :id")
 *     User getFirstAndLastNameBy(@Bind("id") long id) throws SQLException;
 *
 *     @Query("SELECT id, first_name, last_name, email FROM users")
 *     com.landawn.abacus.util.stream.Stream<User> allUsers(); // Must not declare 'throws SQLException'
 * }
 *
 * static User lookup(DataSource dataSource, long id) throws SQLException {
 *     UserDao users = JdbcUtil.createDao(UserDao.class, dataSource);
 *     return users.getFirstAndLastNameBy(id);
 * }
 * }</pre>
 *
 * <p><b>Updating the name in a transaction</b></p>
 * <pre>{@code
 * static void renameUser(DataSource dataSource, long id) throws SQLException {
 *     UserDao users = JdbcUtil.createDao(UserDao.class, dataSource);
 *     try (var tran = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED)) {
 *         if (users.updateFirstAndLastName("Ana", "Smith", id) != 1) {
 *             throw new SQLException("Expected to update one user");
 *         }
 *         tran.commit();
 *     }
 * }
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-type of the DAO for fluent interface support
 *
 * @see JdbcUtil#createDao(Class, DataSource)
 * @see JdbcUtil#createDao(Class, DataSource, JdbcUtil.DaoCreationOptions)
 * @see JdbcUtil#prepareQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#prepareNamedQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#beginTransaction(javax.sql.DataSource, IsolationLevel)
 * @see CrudDao
 * @see Filters
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
public non-sealed interface Dao<T, TD extends Dao<T, TD>> extends ReadOps<T, TD>, InsertOps<T, TD>, UpdateOps<T, TD>, DeleteOps<T, TD> {

    /**
     * Creates a PreparedQuery with the option to generate keys for INSERT statements.
     * When generateKeys is {@code true}, auto-generated keys can be retrieved after execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = dao.prepareQuery("INSERT INTO users (name) VALUES (?)", true)) {
     *     com.landawn.abacus.util.u.Optional<Long> generatedId = query.setString(1, "John").insert(rs -> rs.getLong(1));
     * }
     * }</pre>
     *
     * @param sql the SQL query string
     * @param generateKeys {@code true} to return generated keys, {@code false} otherwise
     * @return the prepared query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final boolean generateKeys) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);

        return JdbcUtil.prepareQuery(dataSource(), sql, generateKeys);
    }

    /**
     * Creates a PreparedQuery that will return specific columns as generated keys.
     *
     * @param sql the SQL query string
     * @param generatedKeyColumnIndexes one-based column indexes to return as generated keys
     * @return the prepared query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty, or if {@code generatedKeyColumnIndexes} is {@code null} or empty
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final int[] generatedKeyColumnIndexes)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);
        N.checkArgNotEmpty(generatedKeyColumnIndexes, cs.generatedKeyColumnIndexes);

        return JdbcUtil.prepareQuery(dataSource(), sql, generatedKeyColumnIndexes);
    }

    /**
     * Creates a PreparedQuery that will return specific named columns as generated keys.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = dao.prepareQuery(
     *         "INSERT INTO users (name) VALUES (?)",
     *         new String[] {"id", "created_at"})) {
     *     query.setString(1, "John").insert();
     * }
     * }</pre>
     *
     * @param sql the SQL query string
     * @param generatedKeyColumnNames array of column names to return as generated keys
     * @return the prepared query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty, or if {@code generatedKeyColumnNames} is {@code null} or empty
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final String[] generatedKeyColumnNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);
        N.checkArgNotEmpty(generatedKeyColumnNames, cs.generatedKeyColumnNames);

        return JdbcUtil.prepareQuery(dataSource(), sql, generatedKeyColumnNames);
    }

    /**
     * Creates a PreparedQuery using a custom statement creator function.
     *
     * @param sql the SQL query string
     * @param stmtCreator function to create the PreparedStatement with custom options
     * @return the prepared query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty, or if {@code stmtCreator} is {@code null} or returns {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails, or a supplied JDBC callback throws {@link SQLException}
     */
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);
        N.checkArgNotNull(stmtCreator, cs.stmtCreator);

        return JdbcUtil.prepareQuery(dataSource(), sql, stmtCreator);
    }

    /**
     * Creates a NamedQuery with the option to generate keys for INSERT statements.
     * Combines named parameters with auto-generated key retrieval.
     *
     * @param namedSql the named SQL query string
     * @param generateKeys {@code true} to return generated keys, {@code false} otherwise
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final boolean generateKeys)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generateKeys);
    }

    /**
     * Creates a NamedQuery that will return specific columns as generated keys.
     * Useful for INSERT statements with named parameters that need to retrieve auto-generated values.
     *
     * @param namedSql the named SQL query string
     * @param generatedKeyColumnIndexes one-based column indexes to return
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank, or if {@code generatedKeyColumnIndexes} is {@code null} or empty,
     *                                  or if {@code namedSql} mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final int[] generatedKeyColumnIndexes)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);
        N.checkArgNotEmpty(generatedKeyColumnIndexes, cs.generatedKeyColumnIndexes);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generatedKeyColumnIndexes);
    }

    /**
     * Creates a NamedQuery that will return specific named columns as generated keys.
     *
     * @param namedSql the named SQL query string
     * @param generatedKeyColumnNames array of column names to return
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank, or if {@code generatedKeyColumnNames} is {@code null} or empty,
     *                                  or if {@code namedSql} mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final String[] generatedKeyColumnNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);
        N.checkArgNotEmpty(generatedKeyColumnNames, cs.generatedKeyColumnNames);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generatedKeyColumnNames);
    }

    /**
     * Creates a NamedQuery from a pre-parsed SQL object with key generation option.
     *
     * @param namedSql the pre-parsed named query
     * @param generateKeys {@code true} to return generated keys, {@code false} otherwise
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final boolean generateKeys)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generateKeys);
    }

    /**
     * Creates a NamedQuery from a pre-parsed SQL with specific return columns by index.
     *
     * @param namedSql the pre-parsed named query
     * @param generatedKeyColumnIndexes one-based column indexes to return
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, or if {@code generatedKeyColumnIndexes} is {@code null} or empty,
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final int[] generatedKeyColumnIndexes)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);
        N.checkArgNotEmpty(generatedKeyColumnIndexes, cs.generatedKeyColumnIndexes);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generatedKeyColumnIndexes);
    }

    /**
     * Creates a NamedQuery from a pre-parsed SQL with specific return columns by name.
     *
     * @param namedSql the pre-parsed named query
     * @param generatedKeyColumnNames array of column names to return
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, or if {@code generatedKeyColumnNames} is {@code null} or empty,
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final String[] generatedKeyColumnNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);
        N.checkArgNotEmpty(generatedKeyColumnNames, cs.generatedKeyColumnNames);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, generatedKeyColumnNames);
    }

    /**
     * Creates a NamedQuery using a custom statement creator function.
     *
     * @param namedSql the named SQL query string
     * @param stmtCreator function to create the PreparedStatement
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank, or if {@code stmtCreator} is {@code null} or returns {@code null},
     *                                  or if {@code namedSql} mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails, or a supplied JDBC callback throws {@link SQLException}
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(namedSql, cs.namedSql);
        N.checkArgNotNull(stmtCreator, cs.stmtCreator);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, stmtCreator);
    }

    /**
     * Creates a NamedQuery from a pre-parsed SQL with custom statement creation.
     *
     * @param namedSql the pre-parsed named query
     * @param stmtCreator function to create the PreparedStatement
     * @return the named query, owned by the caller
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, or if {@code stmtCreator} is {@code null} or returns {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails, or a supplied JDBC callback throws {@link SQLException}
     */
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(namedSql, cs.namedSql);
        N.checkArgNotNull(stmtCreator, cs.stmtCreator);

        return JdbcUtil.prepareNamedQuery(dataSource(), namedSql, stmtCreator);
    }

    /**
     * Creates a CallableQuery for executing stored procedures or functions.
     * The query should use the JDBC escape syntax: {@code {call procedure_name(?, ?)}}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (CallableQuery query = dao.prepareCallableQuery("{call get_user_count(?)}")) {
     *     com.landawn.abacus.jdbc.Jdbc.OutParamResult outParams = query
     *             .registerOutParameter(1, java.sql.Types.INTEGER)
     *             .executeAndGetOutParameters();
     *     int count = outParams.getOutParamValue(1);
     * }
     * }</pre>
     *
     * @param sql the stored procedure call string
     * @return the callable query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails
     */
    @Beta
    @NonDBOperation
    default CallableQuery prepareCallableQuery(final String sql) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);

        return JdbcUtil.prepareCallableQuery(dataSource(), sql);
    }

    /**
     * Creates a CallableQuery using a custom statement creator.
     *
     * @param sql the stored procedure call string
     * @param stmtCreator function to create the CallableStatement
     * @return the callable query, owned by the caller
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty, or if {@code stmtCreator} is {@code null} or returns {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or configuring the SQL statement fails, or a supplied JDBC callback throws {@link SQLException}
     */
    @Beta
    @NonDBOperation
    default CallableQuery prepareCallableQuery(final String sql, final Throwables.BiFunction<Connection, String, CallableStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotEmpty(sql, cs.sql);
        N.checkArgNotNull(stmtCreator, cs.stmtCreator);

        return JdbcUtil.prepareCallableQuery(dataSource(), sql, stmtCreator);
    }

    /**
     * Inserts the entity if no row matches the given properties. Otherwise, updates the matching row.
     * The DAO captures the match names before reading property values. Repeated names and
     * column aliases for the same property produce a single match predicate.
     *
     * <p>A {@code null} match value is matched with {@code IS NULL}, so an existing row holding {@code NULL} in that
     * column is found and updated; the by-id lookups never match a {@code null} id component (see
     * <i>{@code null} key values</i> in the {@linkplain CrudDao CrudDao class documentation}). When an existing row is
     * updated, the stored values of the matched properties are preserved (matching {@link CrudDao#batchUpsert(Collection, Collection)}).</p>
     *
     * <p>Inside a transaction, the lookup and the write run in one transaction scope, as {@link #upsert(Object, Condition)}
     * describes.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("john@example.com", "John Doe");
     * User saved = dao.upsert(user, Arrays.asList("email"));
     * // Inserts if email doesn't exist, updates if it does
     * }</pre>
     *
     * @param entity the entity to insert or update
     * @param matchPropNames mapped property or column names that uniquely identify the record
     * @return the saved entity (the input entity if it was newly inserted; otherwise the merged existing entity that was updated)
     * @throws IllegalArgumentException if {@code entity} is {@code null} or {@code matchPropNames} is {@code null} or empty,
     *                                  or if a match name fails to resolve to a mapped column of the DAO's entity class
     *                                  (including excluded fields, joins, nested paths and properties declared only in a subclass),
     *                                  or an existing row is updated, the target entity class has ID properties and {@code entity}
     *                                  has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws DuplicateResultException if more than one record matches the specified {@code matchPropNames} or is affected by the update
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in (see
     *         {@link #upsert(Object, Condition)})
     * @throws UnsupportedOperationException if the matching entity is immutable, or if this DAO implements
     *         {@link CrudDao} and insertion of an entity with an unset ID requires {@code generateId()} but
     *         the DAO does not override it. See {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()}.
     * @see #upsert(Object, Condition)
     */
    default T upsert(final T entity, final Collection<String> matchPropNames) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException,
            SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        final List<String> names = DaoUtil.snapshotMatchPropNames(matchPropNames);

        // WHY: a null match value renders IS NULL on purpose, the rule batchUpsert documents as well. An upsert matches by
        // values and must be repeatable; the by-id rule (DaoUtil.entityIdToCondition: a null component matches no row) would
        // insert a duplicate on every upsert of an entity holding null for a nullable key column, as most databases allow
        // several NULLs in a unique column. For NOT NULL key columns both rules match no row. The other values are bound with
        // their property types and resolved to canonical property names (see DaoUtil.typedAllEqual).
        final Set<String> canonicalMatchPropNames = N.newHashSet(names.size());
        @SuppressWarnings("deprecation")
        final Condition cond = DaoUtil.typedAllEqual(entity, names, targetEntityClass(), canonicalMatchPropNames);

        // WHY: carry canonical match property names through upsert(entity, cond) so mergeAndUpdate preserves
        // stored match column values (matching CrudDao.batchUpsert) without bypassing overrides of upsert(T, Condition).
        return DaoUtil.withUpsertMatchPropNames(this, cond, canonicalMatchPropNames, () -> upsert(entity, cond));
    }

    /**
     * Inserts the entity if no row matches the condition. Otherwise, updates the matching row.
     *
     * <p>When a record is found, the non-{@code null} non-ID properties of {@code entity} are copied into
     * the loaded record before it is updated; a {@code null} property keeps the existing value, so an
     * upsert cannot clear a column to {@code NULL}. A mapped, updatable primitive property is never {@code null}, so its
     * value, including a default such as {@code 0}, replaces the stored one.</p>
     *
     * <p>If the target entity class has ID properties, a non-ID property of {@code entity} that the loaded entity lacks is
     * rejected. The update never assigns the ID columns: it addresses the row by its loaded ID values, or, if one of them is
     * {@code null}, by {@code cond}, since a nullable ID need not be unique. If the class has no ID properties, properties
     * absent from the loaded entity are ignored, and the update addresses the row by {@code cond}.</p>
     *
     * <p>When the class has no property the update can assign (every non-ID property is read-only, non-updatable or
     * transient), no UPDATE statement runs: the row is left unchanged, and the loaded record is returned holding the values
     * copied from {@code entity}.</p>
     *
     * <p>Except for the ID columns, the update also writes back the loaded values that {@code entity} leaves
     * unchanged. If one of them is a JDBC handle, such as a {@link java.sql.Blob}, call this method in a transaction,
     * since a driver can invalidate the handle once the lookup returns its connection. The caller releases the handles
     * held by the returned entity. This method releases those of the loaded record that it does not hold, also when it
     * fails. If the write has succeeded, a handle that cannot be released is only logged.</p>
     *
     * <p>Within a transaction on this data source, a nested or participating scope covers both the lookup
     * and the write. A failure in either step marks the transaction rollback-only. Outside a transaction
     * the statements run independently, including on externally managed connections, as they do on a DAO whose
     * {@code dataSource()} returns {@code null} (a custom or delegating implementation). Two concurrent calls
     * can both see no match. Enforce uniqueness in the database using the same comparison rules as the
     * lookup. A unique constraint that permits multiple {@code NULL} values can still allow duplicates
     * for a predicate that matches {@code IS NULL}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setEmail("john@example.com");
     * user.setStatus("ACTIVE");
     *
     * Condition cond = Filters.and(
     *     Filters.eq("email", user.getEmail()),
     *     Filters.eq("deleted", false)
     * );
     *
     * User saved = dao.upsert(user, cond);
     * }</pre>
     *
     * @param entity the entity to insert or update
     * @param cond condition to check for existence
     * @return the saved entity (the input entity if it was newly inserted; otherwise the merged existing entity that was updated)
     * @throws IllegalArgumentException if {@code entity} or {@code cond} is {@code null}, or an existing row is updated
     *                                  and the target entity class has ID properties and {@code entity} has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws DuplicateResultException if more than one record matches the specified condition or is affected by the update
     * @throws IllegalStateException if the DAO cannot participate in a Spring transaction, for example due to
     *         a missing {@link com.landawn.abacus.jdbc.SpringTransactionTracker}. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UnsupportedOperationException if the matching entity is immutable, or if this DAO implements
     *         {@link CrudDao} and insertion of an entity with an unset ID requires {@code generateId()} but
     *         the DAO does not override it. See {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()}.
     */
    default T upsert(final T entity, final Condition cond) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException,
            DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(cond, cs.cond);

        @SuppressWarnings("deprecation")
        final Class<T> target = targetEntityClass();
        // A custom or delegating DAO can report no entity class. Its loaded handles must be released, too, as in batchUpsert.
        final Class<?> type = target != null ? target : entity.getClass();
        final BeanInfo entityInfo = Beans.isBeanClass(type) ? ParserUtil.getBeanInfo(type) : null;

        if (entityInfo == null || !BatchProjection.mayReadHandles(entityInfo)) {
            return DaoUtil.executeUpsert(this, false, () -> insertOrUpdate(entity, cond, null, null));
        }

        // WHY: the merge replaces a JDBC handle (e.g. a Blob) of the loaded row with the entity's, and a failed write or commit
        // discards the row. Nobody else can reach these handles, so release them, as CrudReadOps.refresh does.
        return BatchProjection.Handles.use(handles -> {
            final T saved = DaoUtil.executeUpsert(this, false, () -> insertOrUpdate(entity, cond, entityInfo, handles));
            handles.deliverWritten(List.of(saved));
            return saved;
        });
    }

    private T insertOrUpdate(final T entity, final Condition cond, final BeanInfo entityInfo, final BatchProjection.Handles handles) throws SQLException {
        final T row = handles == null ? findOnlyOne(cond).orElseNull() : N.firstOrNullIfEmpty(handles.load(this, entityInfo, () -> findOnlyOne(cond).toList()));
        final CrudDao<T, ?, ?> crud = this instanceof final CrudDao<T, ?, ?> typed ? typed : null;

        if (row == null) {
            if (crud == null) {
                save(entity);
            } else {
                crud.insert(entity);
            }

            return entity;
        }

        mergeAndUpdate(entity, row, cond, crud, DaoUtil.upsertMatchPropNames(this, cond));

        return row;
    }

    @SuppressWarnings("deprecation")
    private void mergeAndUpdate(final T entity, final T row, final Condition cond, final CrudDao<T, ?, ?> crud, final Collection<String> matchPropNames)
            throws SQLException {
        // Match persisted columns against the DAO's declared type. A subclass can add unrelated properties.
        final Class<T> target = targetEntityClass();
        final Class<?> type = target != null ? target : row.getClass();
        final List<String> ids = QueryUtil.idPropNames(type);
        final boolean noId = ids.isEmpty();

        // Preserve the stored ID and match values. Only an entity without ID properties may hold a property the row lacks.
        Beans.mergeInto(entity, row, noId, DaoUtil.mergeIgnoredPropNames(row.getClass(), ids, matchPropNames));

        final BeanInfo rowBeanInfo = ParserUtil.getBeanInfo(row.getClass());
        // A nullable ID need not be unique, so a row with a null ID component is addressed by the condition that selected it.
        final boolean updateByCond = noId || N.anyMatch(ids, id -> rowBeanInfo.getPropValue(row, id) == null);
        final int updated;

        if (crud != null && (noId || !updateByCond)) {
            // Use the by-ID binder, including the property's declared JDBC conversion.
            updated = crud.update(row);
        } else if (noId) {
            updated = N.isEmpty(JdbcUtil.getUpdatePropNames(type)) ? 0 : update(row, cond);
        } else {
            // Never assign ID columns, since a generated identity can reject even a write of its current value.
            final Collection<String> columns = JdbcUtil.getUpdatePropNames(type, N.newHashSet(ids));
            updated = N.isEmpty(columns) ? 0 : update(row, columns, updateByCond ? cond : DaoUtil.typedAllEqual(row, ids, type));
        }

        // WHY: a concurrent insert or a missing unique constraint can make more rows match the update than findOnlyOne saw.
        if (updated > 1) {
            throw new DuplicateResultException("More than one record updated for " + (updateByCond ? "condition: " + cond : "ID properties " + ids));
        }
    }

}
