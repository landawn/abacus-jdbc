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

import java.util.Collection;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Unchecked-exception delete capability of {@link UncheckedCrudDao}: the {@link CrudDeleteOps} operations
 * re-declared to throw {@link UncheckedSQLException}.
 * 
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudDeleteOps
 * @see UncheckedCrudDao
 */
@SuppressWarnings("RedundantThrows")
@Beta
sealed interface UncheckedCrudDeleteOps<T, ID, TD extends UncheckedDaoBase<T, TD>> extends CrudDeleteOps<T, ID, TD>, UncheckedDeleteOps<T, TD>
        permits UncheckedCrudDao {
    /**
     * Deletes an entity from the database, using the values of its ID properties.
     * Populate every ID component before calling this method: a {@code null} component is bound as
     * {@code key = NULL}, which matches no row, so nothing is deleted.
     *
     * @param entity the entity to delete (must have its ID populated)
     * @return the number of rows deleted (typically 1 if successful, 0 if not found)
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#delete(java.lang.Object)">Example for CrudDao.delete</a>
     */
    @Override
    int delete(final T entity) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Deletes an entity by its ID.
     *
     * @param id the ID of the entity to delete
     * @return the number of rows deleted (typically 1 if successful, 0 if not found)
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#deleteById(java.lang.Object)">Example for CrudDao.deleteById</a>
     */
    @Override
    int deleteById(final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Performs batch delete of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Populate every ID component of each entity.
     *
     * @param entities the collection of entities to delete
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any statement runs or a
     *         transaction scope begins)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchDelete(java.util.Collection)">Example for CrudDao.batchDelete</a>
     */
    @Override
    default int batchDelete(final Collection<? extends T> entities)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        return batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch delete of multiple entities with a specified batch size.
     *
     * @param entities the collection of entities to delete
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code batchSize} is not positive (checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any statement runs or a
     *         transaction scope begins)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchDelete(java.util.Collection,int)">Example for CrudDao.batchDelete</a>
     */
    @Override
    int batchDelete(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

    /**
     * Deletes multiple entities by their IDs using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * @param ids the collection of IDs to delete
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code ids} is {@code null} or empty
     * @throws IllegalArgumentException if an element of {@code ids} is {@code null} and the entity uses a composite ID (checked for every element
     *         before any statement runs or a transaction scope begins; a {@code null} single-property ID is bound as
     *         {@code id = NULL} and deletes no row)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchDeleteByIds(java.util.Collection)">Example for CrudDao.batchDeleteByIds</a>
     */
    @Override
    default int batchDeleteByIds(final Collection<? extends ID> ids)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        return batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Deletes multiple entities by their IDs with a specified batch size.
     * Each ID is deleted by its own by-ID DELETE statement; the statements are sent in JDBC batches of {@code batchSize}.
     *
     * @param ids the collection of IDs to delete
     * @param batchSize maximum number of IDs per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code ids} is {@code null} or empty
     * @throws IllegalArgumentException if {@code batchSize} is not positive (checked even when {@code ids} is {@code null} or empty),
     *         or if an element of {@code ids} is {@code null} and the entity uses a composite ID (checked for every element
     *         before any statement runs or a transaction scope begins; a {@code null} single-property ID is bound as
     *         {@code id = NULL} and deletes no row)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchDeleteByIds(java.util.Collection,int)">Example for CrudDao.batchDeleteByIds</a>
     */
    @Override
    int batchDeleteByIds(final Collection<? extends ID> ids, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

}
