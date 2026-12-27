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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.CallableQuery;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Throwables;

/**
 * A {@link Dao} that translates checked SQL failures from built-in synchronous operations to {@link UncheckedSQLException}.
 * A custom {@link com.landawn.abacus.jdbc.annotation.Query @Query} method can omit the exception declaration
 * for the same translation or declare {@code throws SQLException} to propagate checked failures.
 *
 * <p><b>Connection acquisition failures.</b> With Spring connection acquisition enabled, Spring reports every failure to
 * obtain a connection as an unchecked runtime exception. The built-in operations of this DAO obtain their
 * connection through its unchecked {@code prepareQuery}/{@code prepareNamedQuery} methods, which translate such an exception
 * caused by an {@link SQLException} into {@link UncheckedSQLException}, so an untranslated acquisition failure remains
 * only if the data source returns {@code null} or throws an {@code IllegalStateException}. A built-in operation that opens a
 * transaction first, such as a batch operation with more than one element, obtains the transaction's connection without
 * this translation; the {@code @throws} documentation of each operation names such cases. SQL-annotated methods declared by
 * the DAO interface (for example with {@code @Query}) prepare their statements from the data source directly,
 * so Spring acquisition failures also propagate unchanged there.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends UncheckedDao<User, UserDao> {
 * }
 *
 * static List<User> saveAndFindByFirstName(DataSource dataSource, User user) {
 *     UserDao dao = JdbcUtil.createDao(UserDao.class, dataSource);
 *     dao.save(user);
 *     return dao.list(Filters.eq("firstName", user.getFirstName()));
 * }
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-type of the DAO for method chaining
 * @see com.landawn.abacus.jdbc.dao.Dao
 * @see com.landawn.abacus.query.Filters
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
public non-sealed interface UncheckedDao<T, TD extends UncheckedDao<T, TD>>
        extends UncheckedReadOps<T, TD>, UncheckedInsertOps<T, TD>, UncheckedUpdateOps<T, TD>, UncheckedDeleteOps<T, TD>, Dao<T, TD> {

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final boolean generateKeys) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareQuery(sql, generateKeys));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final int[] generatedKeyColumnIndexes) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareQuery(sql, generatedKeyColumnIndexes));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final String[] generatedKeyColumnNames) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareQuery(sql, generatedKeyColumnNames));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation, configuration or the JDBC callback fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareQuery(sql, stmtCreator));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final boolean generateKeys) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generateKeys));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final int[] generatedKeyColumnIndexes) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generatedKeyColumnIndexes));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final String[] generatedKeyColumnNames) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generatedKeyColumnNames));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final boolean generateKeys) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generateKeys));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final int[] generatedKeyColumnIndexes)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generatedKeyColumnIndexes));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final String[] generatedKeyColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, generatedKeyColumnNames));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation, configuration or the JDBC callback fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, stmtCreator));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation, configuration or the JDBC callback fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql, final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareNamedQuery(namedSql, stmtCreator));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation or configuration fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default CallableQuery prepareCallableQuery(final String sql) throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareCallableQuery(sql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if connection acquisition, preparation, configuration or the JDBC callback fails with a SQL error
     */
    @Override
    @Beta
    @NonDBOperation
    default CallableQuery prepareCallableQuery(final String sql, final Throwables.BiFunction<Connection, String, CallableStatement, SQLException> stmtCreator)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> Dao.super.prepareCallableQuery(sql, stmtCreator));
    }

    /**
     * {@inheritDoc}
     *
     * @param entity {@inheritDoc}
     * @param matchPropNames {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures when opening a transaction (or during insertion on an {@link UncheckedCrudDao})
     *         propagate as {@code CannotGetJdbcConnectionException}.
     * @throws DuplicateResultException {@inheritDoc}
     * @throws IllegalStateException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     * @see #upsert(Object, Condition)
     */
    @Override
    default T upsert(final T entity, final Collection<String> matchPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return Dao.super.upsert(entity, matchPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @param entity {@inheritDoc}
     * @param cond {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures when opening a transaction (or during insertion on an {@link UncheckedCrudDao})
     *         propagate as {@code CannotGetJdbcConnectionException}.
     * @throws DuplicateResultException {@inheritDoc}
     * @throws IllegalStateException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default T upsert(final T entity, final Condition cond)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return Dao.super.upsert(entity, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

}
