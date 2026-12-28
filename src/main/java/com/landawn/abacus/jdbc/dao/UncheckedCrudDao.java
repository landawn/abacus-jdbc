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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.IsolationLevel;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * An ID-based DAO whose built-in synchronous operations translate checked {@link SQLException} failures to
 * {@link UncheckedSQLException}. See {@link CrudDao} for ID semantics, null handling, and how generated
 * IDs are restored after a rollback.
 *
 * <p><b>Connection acquisition failures.</b> As described for {@link UncheckedDao}, a Spring
 * connection-acquisition failure caused by an {@link SQLException} is translated into {@link UncheckedSQLException}
 * unless the operation opens a transaction first. The {@code insert} and {@code batchInsert} operations, and the
 * {@code upsert} and {@code batchUpsert} operations when they insert, don't translate it either.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends UncheckedCrudDao<User, Long, UserDao> {
 * }
 *
 * static User register(DataSource dataSource, User user, String email) {
 *     UserDao dao = JdbcUtil.createDao(UserDao.class, dataSource);
 *     Long id = dao.insert(user);
 *     dao.update("email", email, id);
 *     return dao.get(id).orElseThrow();
 * }
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <ID> the ID type of the entity (e.g. {@code Long}, {@code String}, {@code EntityId})
 * @param <TD> the concrete DAO type itself (self-referencing generic for fluent method chaining)
 * @see JdbcUtil#prepareQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#prepareNamedQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#beginTransaction(javax.sql.DataSource, IsolationLevel)
 * @see UncheckedDao
 * @see CrudDao
 * @see com.landawn.abacus.query.Filters
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
public non-sealed interface UncheckedCrudDao<T, ID, TD extends UncheckedCrudDao<T, ID, TD>> extends UncheckedCrudReadOps<T, ID, TD>,
        UncheckedCrudInsertOps<T, ID, TD>, UncheckedCrudUpdateOps<T, ID, TD>, UncheckedCrudDeleteOps<T, ID, TD>, UncheckedDao<T, TD>, CrudDao<T, ID, TD> {
    /**
     * {@inheritDoc}
     *
     * @param entity {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws DuplicateResultException {@inheritDoc}
     * @throws IllegalStateException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default T upsert(final T entity)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudDao.super.upsert(entity);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Inserts the entity if no row matches all specified properties. An update keeps the stored ID and
     * match values and copies non-null values from the remaining properties.
     * See {@link CrudDao#upsert(Object, Collection)} for matching and transaction behavior.
     *
     * @param entity the entity to insert or merge
     * @param matchPropNames mapped property or column names identifying one row
     * @return the inserted entity or the updated, previously stored entity
     * @throws IllegalArgumentException if the entity or match names are missing, a name is unmapped,
     *         or the loaded entity lacks a non-ID property of the supplied entity
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws DuplicateResultException if more than one row matches or is affected by the update
     * @throws IllegalStateException if the DAO cannot participate in the current Spring transaction
     * @throws UnsupportedOperationException if insertion requires an unimplemented ID generator or the matched bean is immutable
     */
    @Override
    default T upsert(final T entity, final Collection<String> matchPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudDao.super.upsert(entity, matchPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Inserts the entity if no row matches the condition. Otherwise merges its non-null non-ID properties into
     * the loaded row and updates by ID, falling back to the condition when the ID is incomplete.
     * See {@link CrudDao#upsert(Object, Condition)} for transaction behavior and for entities with JDBC handles,
     * such as a {@link java.sql.Blob}.
     *
     * @param entity the entity to insert or merge
     * @param cond the condition identifying one row
     * @return the inserted entity or the updated, previously stored entity
     * @throws IllegalArgumentException if either argument is null or the loaded entity lacks a non-ID property
     *         of the supplied entity
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws DuplicateResultException if more than one row matches or is affected by the update
     * @throws IllegalStateException if the DAO cannot participate in the current Spring transaction
     * @throws UnsupportedOperationException if insertion requires an unimplemented ID generator or the matched bean is immutable
     * @see Filters
     */
    @Override
    default T upsert(final T entity, final Condition cond)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudDao.super.upsert(entity, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @param entities {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws IllegalStateException {@inheritDoc}
     * @throws DuplicateResultException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default List<T> batchUpsert(final Collection<? extends T> entities)
            throws IllegalArgumentException, UncheckedSQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        return batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * {@inheritDoc}
     *
     * @param entities {@inheritDoc}
     * @param batchSize {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws IllegalStateException {@inheritDoc}
     * @throws DuplicateResultException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default List<T> batchUpsert(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudDao.super.batchUpsert(entities, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @param entities {@inheritDoc}
     * @param matchPropNames {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws IllegalStateException {@inheritDoc}
     * @throws DuplicateResultException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default List<T> batchUpsert(final Collection<? extends T> entities, final Collection<String> matchPropNames)
            throws IllegalArgumentException, UncheckedSQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        return batchUpsert(entities, matchPropNames, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * {@inheritDoc}
     *
     * @param entities {@inheritDoc}
     * @param matchPropNames {@inheritDoc}
     * @param batchSize {@inheritDoc}
     * @return {@inheritDoc}
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws UncheckedSQLException if a SQL error occurs during lookup, writing or transaction management. Spring
     *         acquisition failures during insertion or when opening a transaction propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @throws IllegalStateException {@inheritDoc}
     * @throws DuplicateResultException {@inheritDoc}
     * @throws UnsupportedOperationException {@inheritDoc}
     */
    @Override
    default List<T> batchUpsert(final Collection<? extends T> entities, final Collection<String> matchPropNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudDao.super.batchUpsert(entities, matchPropNames, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

}
