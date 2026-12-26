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
import java.util.List;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;

/**
 * Unchecked-exception insert capability of {@link UncheckedCrudDao}: the {@link CrudInsertOps}
 * operations re-declared to throw {@link UncheckedSQLException}.
 *
 * <p>Batch writes and generated IDs follow {@link CrudInsertOps}. A multi-row insert uses one transaction.
 * When it participates in Spring, register a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}
 * on the owning manager before the transaction starts. With synchronization enabled, an enclosing
 * rollback restores the IDs written by the DAO unless the application changed them later. Spring 6.2 and
 * later also report rollbacks to savepoints. Prefer {@code PROPAGATION_NESTED} with multiple managers.</p>
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudInsertOps
 * @see UncheckedCrudDao
 */
@SuppressWarnings("RedundantThrows")
@Beta
sealed interface UncheckedCrudInsertOps<T, ID, TD extends UncheckedDaoBase<T, TD>> extends CrudInsertOps<T, ID, TD>, UncheckedInsertOps<T, TD>
        permits UncheckedCrudDao, UncheckedNonUpdateCrudDao {
    /**
     * Generates a new ID for entity insertion.
     *
     * <p>Override this method for client-side strategies such as UUIDs or sequences. The default
     * implementation throws because ID generation is normally handled by the database.</p>
     *
     * @return the generated ID
     * @throws UnsupportedOperationException if client-side ID generation is not supported
     * @throws UncheckedSQLException if an overriding implementation fails while accessing the database to generate an ID
     * @deprecated ID generation should typically be handled by the database. Override this method
     *             only when a client-side ID generation strategy is required.
     */
    @Deprecated
    @NonDBOperation
    @Override
    default ID generateId() throws UnsupportedOperationException, UncheckedSQLException {
        throw new UnsupportedOperationException("ID generation is not supported by default");
    }

    /**
     * Inserts the specified entity into the database and returns its ID.
     * Omits unset ID columns when there are other insertable properties, allowing the database to generate the ID.
     * A null or numeric zero ID is unset. A composite ID is unset only when all its components are unset.
     * If client-side generation is enabled, the DAO checks the ID again after calling {@link #generateId()}.
     *
     * <p>If the database generates the ID (for example via an auto-increment column), the generated
     * ID is retrieved, written back to the entity's ID property (where applicable) and returned. If the
     * database does not generate a key, the entity's existing ID value is returned instead.</p>
     *
     * @param entity the entity to insert (must not be {@code null})
     * @return the ID of the inserted entity (either database-generated or entity-provided)
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled
     *         and the entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if the ownership of a Spring connection holder bound to the data source cannot be determined (the
     *         insert registers the put-back of the entity's ID with a transaction enclosing it)
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, reading auto-commit
     *         on the connection bound to the data source, preparing, binding, or executing the insert, or reading its
     *         generated keys. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#insert(java.lang.Object)">Example for CrudDao.insert</a>
     */
    @Override
    ID insert(final T entity) throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

    /**
     * Inserts the specified entity with only the specified properties.
     *
     * @param entity the entity to insert (must not be {@code null})
     * @param propNamesToInsert property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @return the ID of the inserted entity (either database-generated or entity-provided)
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code propNamesToInsert} is null, empty,
     *         contains a null, blank or unknown name or a property that is not a mapped column
     *         ({@code @Transient}, {@code @JoinedBy}), or names the same property twice. Only properties
     *         of the DAO's declared entity class are accepted.
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled,
     *         {@code propNamesToInsert} includes an ID property and the entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if the ownership of a Spring connection holder bound to the data source cannot be determined (the
     *         insert registers the put-back of the entity's ID with a transaction enclosing it)
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, reading auto-commit
     *         on the connection bound to the data source, preparing, binding, or executing the insert, or reading its
     *         generated keys. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#insert(java.lang.Object,java.util.Collection)">Example for CrudDao.insert</a>
     */
    @Override
    ID insert(final T entity, final Collection<String> propNamesToInsert)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

    /**
     * Inserts an entity using a custom named SQL insert statement.
     * The SQL should use named parameters (for example, {@code :propName}) that match the entity's property names.
     *
     * @param namedInsertSql the named parameter SQL insert statement
     * @param entity the entity whose properties will be bound to the named parameters
     * @return the ID of the inserted entity (either database-generated or entity-provided)
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank, or if {@code entity} is {@code null},
     *         or if {@code namedInsertSql} contains positional (unnamed) parameters,
     *         or if {@code entity} has no property for a named parameter in {@code namedInsertSql}
     *         other than the reserved {@code now}, {@code sysTime} and {@code sysDate}
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and the entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as an
     *         {@link UncheckedNonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows
     * @throws IllegalStateException if the ownership of a Spring connection holder bound to the data source cannot be determined (the
     *         insert registers the put-back of the entity's ID with a transaction enclosing it)
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, reading auto-commit
     *         on the connection bound to the data source, preparing, binding, or executing the insert, or reading its
     *         generated keys. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#insert(java.lang.String,java.lang.Object)">Example for CrudDao.insert</a>
     */
    @Override
    ID insert(final String namedInsertSql, final T entity)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

    /**
     * Performs batch insert of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * As with {@link #insert(Object)}, an unset ID is omitted when there are other insertable properties.
     *
     * <p>After any client-side ID generation, the DAO groups consecutive entities by whether their IDs are set.
     * It checks keys across all JDBC batches of each group. When a group has a non-default key and the
     * counts match, every key keeps its position, including null or zero keys in other batches.
     * A group keeps its current IDs if the driver returns no keys or only null or default keys. If the driver
     * returns a non-default key but the key count differs from the group size, the DAO logs a warning and
     * skips key assignment for that group only.</p>
     *
     * @param entities the collection of entities to insert
     * @return the entities' IDs in input order after writing back generated keys, or an empty list if
     *         {@code entities} is {@code null} or empty. For a composite ID, the full ID is returned even
     *         when the driver supplies only the generated component.
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled
     *         and an entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if a transaction scope is required (more than one element, or a singleton whose
     *         generator leaves the ID unset) and the DAO's {@code dataSource()} returns {@code null} (rejected before
     *         any statement runs), or if the DAO cannot determine transaction ownership or join the required
     *         Spring transaction (which requires a {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when
     *         participating in Spring). See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.util.Collection)">Example for CrudDao.batchInsert</a>
     */
    @Override
    default List<ID> batchInsert(final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException {
        return batchInsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch insert of multiple entities with a specified batch size.
     * Large collections will be processed in batches of the specified size.
     * As with {@link #insert(Object)}, an unset ID is omitted when there are other insertable properties.
     *
     * <p>After any client-side ID generation, the DAO groups consecutive entities by whether their IDs are set.
     * It checks keys across all JDBC batches of each group. When a group has a non-default key and the
     * counts match, every key keeps its position, including null or zero keys in other batches.
     * A group keeps its current IDs if the driver returns no keys or only null or default keys. If the driver
     * returns a non-default key but the key count differs from the group size, the DAO logs a warning and
     * skips key assignment for that group only.</p>
     *
     * @param entities the collection of entities to insert
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the entities' IDs in input order after writing back generated keys, or an empty list if
     *         {@code entities} is {@code null} or empty. For a composite ID, the full ID is returned even
     *         when the driver supplies only the generated component.
     * @throws IllegalArgumentException if {@code batchSize} is not positive (checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled
     *         and an entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if a transaction scope is required (more than one element, or a singleton whose
     *         generator leaves the ID unset) and the DAO's {@code dataSource()} returns {@code null} (rejected before
     *         any statement runs), or if the DAO cannot determine transaction ownership or join the required
     *         Spring transaction (which requires a {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when
     *         participating in Spring). See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.util.Collection,int)">Example for CrudDao.batchInsert</a>
     */
    @Override
    List<ID> batchInsert(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

    /**
     * Performs batch insert with only the specified properties for all entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * @param entities the collection of entities to insert
     * @param propNamesToInsert property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @return the IDs of the inserted entities, in input order (database-generated keys, which are
     *         also written back to the entities, or the IDs the entities already hold); an empty list if {@code entities} is
     *         {@code null} or empty. If the driver returns generated keys (not all {@code null}/default) whose count differs
     *         from the number of entities, a warning is logged, no key is written back and the entities' current IDs are returned,
     *         in input order. For a composite ID, the entities' full IDs are returned after the generated keys are written back
     *         (a driver may return only the database-generated column)
     * @throws IllegalArgumentException if {@code propNamesToInsert} is null or empty, names a property twice,
     *         or contains a null, blank or unknown property of the DAO's declared entity class
     *         or one that is not a mapped column ({@code @Transient}, {@code @JoinedBy})
     *         (checked even when {@code entities} is null or empty), or if an element of {@code entities} is {@code null}
     *         (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled,
     *         {@code propNamesToInsert} includes an ID property and an entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.util.Collection,java.util.Collection)">Example for CrudDao.batchInsert</a>
     */
    @Override
    default List<ID> batchInsert(final Collection<? extends T> entities, final Collection<String> propNamesToInsert)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException {
        return batchInsert(entities, propNamesToInsert, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch insert with only specified properties and custom batch size.
     * This provides fine-grained control over both what fields are inserted and how the batch is processed.
     *
     * @param entities the collection of entities to insert
     * @param propNamesToInsert property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the IDs of the inserted entities, in input order (database-generated keys, which are
     *         also written back to the entities, or the IDs the entities already hold); an empty list if {@code entities} is
     *         {@code null} or empty. If the driver returns generated keys (not all {@code null}/default) whose count differs
     *         from the number of entities, a warning is logged, no key is written back and the entities' current IDs are returned,
     *         in input order. For a composite ID, the entities' full IDs are returned after the generated keys are written back
     *         (a driver may return only the database-generated column)
     * @throws IllegalArgumentException if {@code propNamesToInsert} is null or empty, names a property twice,
     *         or contains a null, blank or unknown property of the DAO's declared entity class
     *         or one that is not a mapped column ({@code @Transient}, {@code @JoinedBy}),
     *         or if {@code batchSize} is not positive (all checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled,
     *         {@code propNamesToInsert} includes an ID property and an entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.util.Collection,java.util.Collection,int)">Example for CrudDao.batchInsert</a>
     */
    @Override
    List<ID> batchInsert(final Collection<? extends T> entities, final Collection<String> propNamesToInsert, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

    /**
     * Performs batch insert using a custom named SQL statement with the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Inserts nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax) and, on a non-update DAO, the statement kind are still validated then.
     *
     * @param namedInsertSql the named parameter SQL insert statement
     * @param entities the collection of entities whose properties will be bound to the named parameters
     * @return the IDs of the inserted entities, in input order (database-generated keys, which are
     *         also written back to the entities, or the IDs the entities already hold); an empty list if {@code entities} is
     *         {@code null} or empty. If the driver returns generated keys (not all {@code null}/default) whose count differs
     *         from the number of entities, a warning is logged, no key is written back and the entities' current IDs are returned,
     *         in input order. For a composite ID, the entities' full IDs are returned after the generated keys are written back
     *         (a driver may return only the database-generated column)
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *         or contains positional (unnamed) parameters (checked even when {@code entities} is {@code null} or empty),
     *         or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *         {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and an entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as an
     *         {@link UncheckedNonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows
     *         (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.lang.String,java.util.Collection)">Example for CrudDao.batchInsert</a>
     */
    @Beta
    @Override
    default List<ID> batchInsert(final String namedInsertSql, final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException {
        return batchInsert(namedInsertSql, entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch insert using a custom named SQL statement with specified batch size.
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Inserts nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax), {@code batchSize} and, on a non-update DAO, the statement kind are still validated then.
     *
     * @param namedInsertSql the named parameter SQL insert statement
     * @param entities the collection of entities whose properties will be bound to the named parameters
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @return the IDs of the inserted entities, in input order (database-generated keys, which are
     *         also written back to the entities, or the IDs the entities already hold); an empty list if {@code entities} is
     *         {@code null} or empty. If the driver returns generated keys (not all {@code null}/default) whose count differs
     *         from the number of entities, a warning is logged, no key is written back and the entities' current IDs are returned,
     *         in input order. For a composite ID, the entities' full IDs are returned after the generated keys are written back
     *         (a driver may return only the database-generated column)
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *         or contains positional (unnamed) parameters, or if {@code batchSize} is not positive
     *         (all checked even when {@code entities} is {@code null} or empty),
     *         or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *         {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and an entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as an
     *         {@link UncheckedNonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows
     *         (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if a SQL error occurs while obtaining a connection directly, managing a transaction,
     *         executing the insert, or reading the keys. Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}.
     * @see <a href="CrudDao.html#batchInsert(java.lang.String,java.util.Collection,int)">Example for CrudDao.batchInsert</a>
     */
    @Beta
    @Override
    List<ID> batchInsert(final String namedInsertSql, final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException;

}
