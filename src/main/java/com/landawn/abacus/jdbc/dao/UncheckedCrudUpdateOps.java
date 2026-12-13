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
import java.util.Map;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.util.N;

/**
 * Unchecked-exception update capability of {@link UncheckedCrudDao}: the {@link CrudUpdateOps}
 * operations re-declared to throw {@link UncheckedSQLException}.
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudUpdateOps
 * @see UncheckedCrudDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
sealed interface UncheckedCrudUpdateOps<T, ID, TD extends UncheckedDaoBase<T, TD>> extends CrudUpdateOps<T, ID, TD>, UncheckedUpdateOps<T, TD>
        permits UncheckedCrudDao {
    /**
     * Updates an existing row using the entity's ID properties as the search key.
     * The statement writes all updatable non-ID properties, including nulls.
     *
     * @param entity the entity with updated values (must have its ID populated)
     * @return the number of rows updated (typically 1 if successful, 0 if not found); also 0, without executing any
     *         statement, if the entity class has no updatable non-ID property
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#update(java.lang.Object)">Example for CrudDao.update</a>
     */
    @Override
    int update(final T entity) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Updates only the specified properties of an existing entity.
     * Properties not included in {@code propNamesToUpdate} will not be modified.
     *
     * @param entity the entity containing the values to update
     * @param propNamesToUpdate the distinct property names to update (must not be {@code null} or empty); an element that is a raw
     *         SET expression, such as {@code "score = score + 5"}, is used as the assignment itself, without
     *         a generated placeholder (property names in it are mapped to column names).
     *         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *         also counts as a write to that column. The SQL dialect determines how expressions are rendered.
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code propNamesToUpdate} is {@code null} or empty, or if
     *         a target is repeated, null, blank or neither an entity property nor a raw SET expression
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#update(java.lang.Object,java.util.Collection)">Example for CrudDao.update</a>
     */
    @Override
    int update(final T entity, final Collection<String> propNamesToUpdate) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Updates a single property of the entity identified by ID.
     *
     * @param propName the property or column to update. Recognized property aliases use the mapped column.
     * @param propValue the new value for the property
     * @param id the ID of the entity to update
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#update(java.lang.String,java.lang.Object,java.lang.Object)">Example for CrudDao.update</a>
     */
    @Override
    default int update(final String propName, final Object propValue, final ID id) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotBlank(propName, cs.propName);
        N.checkArgNotNull(id, cs.id);

        return update(DaoUtil.singleUpdate(propName, propValue), id);
    }

    /**
     * Updates multiple properties of an entity identified by ID without loading the entire entity.
     * Keys that resolve to an entity property, including spelling variants such as {@code FIRST_NAME} for
     * {@code firstName}, write the property's mapped column. Other keys are passed to the SQL builder as column names.
     * A {@code Condition} value supplies a SQL expression. A null or type-compatible value uses the property's JDBC
     * conversion, including custom {@code @Type} mappings. Other values bind by runtime type. An {@code InputStream}
     * or {@code Reader} for a property using the default object handler binds as a binary or character stream.
     *
     * <p>For a composite ID, every ID property is matched, as by {@code getOrNull(id)} and {@code deleteById(id)}: an
     * {@code EntityId} that lacks one of the ID properties, or holds {@code null} for one, matches no row.</p>
     *
     * @param updateProps property or column names and the values to assign
     * @param id the ID of the entity to update
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code updateProps} is {@code null} or empty, contains a null or blank key,
     *         assigns the same property more than once, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="CrudDao.html#update(java.util.Map,java.lang.Object)">Example for CrudDao.update</a>
     */
    @Override
    int update(final Map<String, Object> updateProps, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Performs batch update of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * The statement writes all updatable non-ID properties of each entity.
     *
     * @param entities the collection of entities to update
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null}
     *         or empty or the entity class has no updatable non-ID property
     * @throws IllegalStateException if a multi-element operation cannot participate in a Spring transaction,
     *         for example because its manager lacks a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is
     *         written), or a batch entity lacks a property required by the named SQL parameters
     * @see <a href="CrudDao.html#batchUpdate(java.util.Collection)">Example for CrudDao.batchUpdate</a>
     */
    @Override
    default int batchUpdate(final Collection<? extends T> entities)
            throws IllegalStateException, UncheckedSQLException, ArithmeticException, IllegalArgumentException {
        return batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch update of multiple entities with a specified batch size.
     *
     * @param entities the collection of entities to update
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null}
     *         or empty or the entity class has no updatable non-ID property
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if a multi-element operation cannot participate in a Spring transaction,
     *         for example because its manager lacks a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchUpdate(java.util.Collection,int)">Example for CrudDao.batchUpdate</a>
     */
    @Override
    int batchUpdate(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

    /**
     * Performs batch update of multiple entities updating only the specified properties.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * @param entities the collection of entities to update
     * @param propNamesToUpdate the distinct property names to update for all entities (must not be {@code null} or empty);
     *         an element may also be a raw SET expression such as {@code "score = score + 5"}.
     *         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *         also counts as a write to that column. The SQL dialect determines how expressions are rendered.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code propNamesToUpdate} is {@code null} or empty, if a target is repeated, null, blank
     *         or neither an entity property nor a raw SET expression,
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if a multi-element operation cannot participate in a Spring transaction,
     *         for example because its manager lacks a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchUpdate(java.util.Collection,java.util.Collection)">Example for CrudDao.batchUpdate</a>
     */
    @Override
    default int batchUpdate(final Collection<? extends T> entities, final Collection<String> propNamesToUpdate)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        return batchUpdate(entities, propNamesToUpdate, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch update of multiple entities updating only specified properties with custom batch size.
     *
     * @param entities the collection of entities to update
     * @param propNamesToUpdate the distinct property names to update for all entities (must not be {@code null} or empty);
     *         an element may also be a raw SET expression such as {@code "score = score + 5"}.
     *         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *         also counts as a write to that column. The SQL dialect determines how expressions are rendered.
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code propNamesToUpdate} is {@code null} or empty, if a target is repeated, null, blank
     *         or neither an entity property nor a raw SET expression, if {@code batchSize} is not positive,
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if a multi-element operation cannot participate in a Spring transaction,
     *         for example because its manager lacks a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     * @see <a href="CrudDao.html#batchUpdate(java.util.Collection,java.util.Collection,int)">Example for CrudDao.batchUpdate</a>
     */
    @Override
    int batchUpdate(final Collection<? extends T> entities, final Collection<String> propNamesToUpdate, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

}
