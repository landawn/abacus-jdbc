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
 * Unchecked-exception insert capability: the {@link InsertOps} operations re-declared to throw
 * {@link UncheckedSQLException}.
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see InsertOps
 * @see UncheckedDao
 */
@SuppressWarnings("RedundantThrows")
@Beta
sealed interface UncheckedInsertOps<T, TD extends UncheckedDaoBase<T, TD>> extends InsertOps<T, TD>, UncheckedDaoBase<T, TD>
        permits UncheckedDao, UncheckedNonUpdateDao, UncheckedCrudInsertOps {
    /**
     * Saves (inserts) the specified entity to the database.
     * Includes insertable properties and omits unset ID columns if there are other columns to insert.
     * A null or numeric zero ID is unset. A composite ID is unset only when all components are unset.
     * The DAO does not retrieve generated keys or modify the entity's ID.
     *
     * @param entity the entity to insert
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#save(java.lang.Object)">Example for Dao.save</a>
     */
    @Override
    void save(final T entity) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Saves (inserts) the specified entity with only the specified properties.
     * Only the listed properties will be included in the INSERT statement.
     *
     * @param entity the entity to insert
     * @param propNamesToSave property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code propNamesToSave} is null, empty,
     *         contains a null, blank or unknown name or a property that is not a mapped column
     *         ({@code @Transient}, {@code @JoinedBy}), or names the same property twice. Only properties
     *         of the DAO's declared entity class are accepted.
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#save(java.lang.Object,java.util.Collection)">Example for Dao.save</a>
     */
    @Override
    void save(final T entity, final Collection<String> propNamesToSave) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Saves (inserts) the entity using a custom named INSERT SQL statement.
     * The SQL should use named parameters (for example, {@code :propName}) that match the entity properties.
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entity the entity providing the parameter values
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank, or if {@code entity} is {@code null},
     *         or if {@code namedInsertSql} contains positional (unnamed) parameters,
     *         or if {@code entity} has no property for a named parameter in {@code namedInsertSql}
     *         other than the reserved {@code now}, {@code sysTime} and {@code sysDate}
     * @throws UnsupportedOperationException if this is a non-update DAO (such as an {@link UncheckedNonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#save(java.lang.String,java.lang.Object)">Example for Dao.save</a>
     */
    @Override
    void save(final String namedInsertSql, final T entity) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException;

    /**
     * Batch saves (inserts) multiple entities using the default batch size.
     * The DAO does not retrieve database-generated keys.
     * As with {@link #save(Object)}, an unset ID is omitted unless it is the only insertable column.
     * Does nothing if {@code entities} is {@code null} or empty.
     *
     * @param entities the collection of entities to insert
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see #batchSave(Collection, int)
     * @see <a href="Dao.html#batchSave(java.util.Collection)">Example for Dao.batchSave</a>
     */
    @Override
    default void batchSave(final Collection<? extends T> entities) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException {
        batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves (inserts) multiple entities with a specified batch size.
     * Rows with explicit and unset IDs can require different INSERT statements within a batch.
     * As with {@link #save(Object)}, an unset ID is omitted unless it is the only insertable column.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * @param entities the collection of entities to insert
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @throws IllegalArgumentException if {@code batchSize} is not positive (checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see <a href="Dao.html#batchSave(java.util.Collection,int)">Example for Dao.batchSave</a>
     */
    @Override
    void batchSave(final Collection<? extends T> entities, final int batchSize) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException;

    /**
     * Batch saves entities with only the specified properties using default batch size.
     * Only the listed properties will be included in the INSERT statements.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * @param entities the collection of entities to insert
     * @param propNamesToSave property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @throws IllegalArgumentException if {@code propNamesToSave} is null or empty, names a property twice,
     *         or contains a null, blank or unknown property of the DAO's declared entity class
     *         or one that is not a mapped column ({@code @Transient}, {@code @JoinedBy})
     *         (checked even when {@code entities} is null or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see <a href="Dao.html#batchSave(java.util.Collection,java.util.Collection)">Example for Dao.batchSave</a>
     */
    @Override
    default void batchSave(final Collection<? extends T> entities, final Collection<String> propNamesToSave)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException {
        batchSave(entities, propNamesToSave, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves entities with only the specified properties and custom batch size.
     * Each statement binds the same selected columns in the supplied order.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * @param entities the collection of entities to insert
     * @param propNamesToSave property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @throws IllegalArgumentException if {@code propNamesToSave} is null or empty, names a property twice,
     *         or contains a null, blank or unknown property of the DAO's declared entity class
     *         or one that is not a mapped column ({@code @Transient}, {@code @JoinedBy}),
     *         or if {@code batchSize} is not positive (all checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see <a href="Dao.html#batchSave(java.util.Collection,java.util.Collection,int)">Example for Dao.batchSave</a>
     */
    @Override
    void batchSave(final Collection<? extends T> entities, final Collection<String> propNamesToSave, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException;

    /**
     * Batch saves entities using a custom named INSERT SQL with default batch size.
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Writes nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax) and, on a non-update DAO, the statement kind are still validated then.
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *         or contains positional (unnamed) parameters (checked even when {@code entities} is {@code null} or empty),
     *         or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *         {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as an {@link UncheckedNonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see <a href="Dao.html#batchSave(java.lang.String,java.util.Collection)">Example for Dao.batchSave</a>
     */
    @Beta
    @Override
    default void batchSave(final String namedInsertSql, final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException {
        batchSave(namedInsertSql, entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves entities using a custom named INSERT SQL with specified batch size.
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Writes nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax), {@code batchSize} and, on a non-update DAO, the statement kind are still validated then.
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *         or contains positional (unnamed) parameters, or if {@code batchSize} is not positive
     *         (all checked even when {@code entities} is {@code null} or empty),
     *         or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *         {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as an {@link UncheckedNonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs during connection acquisition, statement execution or transaction
     *         completion. Spring acquisition failures when opening a multi-element transaction propagate as
     *         {@code CannotGetJdbcConnectionException} (see {@link UncheckedDao}).
     * @see <a href="Dao.html#batchSave(java.lang.String,java.util.Collection,int)">Example for Dao.batchSave</a>
     */
    @Beta
    @Override
    void batchSave(final String namedInsertSql, final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

}
