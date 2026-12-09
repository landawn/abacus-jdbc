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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Insert capability of {@link Dao}: {@code save}/{@code batchSave}. Extends {@link DaoBase}.
 *
 * <p><b>{@code save} vs {@code insert}:</b> the {@code save}/{@code batchSave} methods declared here
 * return {@code void} and do not retrieve database-generated IDs or write them back to the entities.
 * When the DAO manages an ID, {@link CrudInsertOps} additionally offers {@code insert}/{@code batchInsert},
 * which return the inserted IDs and populate generated IDs on the entities. A {@code CrudDao} exposes
 * both, and its {@code upsert} uses {@code insert} while a plain {@code Dao.upsert} uses {@code save}.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see Dao
 * @see CrudInsertOps
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface InsertOps<T, TD extends DaoBase<T, TD>> extends DaoBase<T, TD> permits Dao, NonUpdateDao, CrudInsertOps, UncheckedInsertOps {
    /**
     * Saves (inserts) the specified entity to the database.
     * All insertable properties of the entity (i.e., excluding {@code @ReadOnly}, {@code @Transient}, etc.)
     * are included in the INSERT statement. The ID property is included only when it has been set
     * (i.e., is not the default value), allowing the database to generate it otherwise.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "Doe", "john@example.com");
     * dao.save(user);
     * }</pre>
     *
     * @param entity the entity to insert
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void save(final T entity) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Saves (inserts) the specified entity with only the specified properties.
     * Only the listed properties will be included in the INSERT statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setEmail("john@example.com");
     * dao.save(user, Arrays.asList("email"));
     * }</pre>
     *
     * @param entity the entity to insert
     * @param propNamesToSave the property names to include in the INSERT (must not be {@code null} or empty).
     *                          Each name is resolved to a property of the DAO's entity class as leniently as a column
     *                          label (ignoring case and underscores, or by the property's column name), and the statement is built
     *                          and bound with that property: {@code "FIRST_NAME"} and {@code "firstname"} both name the property
     *                          {@code firstName} and write its column.
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code propNamesToSave} is {@code null} or empty, has a
     *         {@code null} or blank element, or contains a name that is not a property of the DAO's entity class (a property declared
     *         only by a subclass is rejected)
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void save(final T entity, final Collection<String> propNamesToSave) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Saves (inserts) the entity using a custom named INSERT SQL statement.
     * The SQL should use named parameters that match the entity properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO users (name, email) VALUES (:name, :email)";
     * dao.save(sql, user);
     * }</pre>
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entity the entity providing the parameter values
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank, or if {@code entity} is {@code null},
     *                                  or if {@code namedInsertSql} contains positional (unnamed) parameters,
     *                                  or if {@code entity} has no property for a named parameter in {@code namedInsertSql}
     *                                  other than the reserved {@code now}, {@code sysTime} and {@code sysDate}
     * @throws UnsupportedOperationException if this is a non-update DAO (such as a {@link NonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or {@code INSERT} statement
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void save(final String namedInsertSql, final T entity) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException;

    /**
     * Batch saves (inserts) multiple entities using the default batch size.
     * More efficient than saving entities one by one.
     * As with {@link #save(Object)}, the ID column is included for an entity only when its ID is set.
     * Does nothing if {@code entities} is {@code null} or empty.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = Arrays.asList(user1, user2, user3);
     * dao.batchSave(users);
     * }</pre>
     *
     * @param entities the collection of entities to insert
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @see #batchSave(Collection, int)
     */
    default void batchSave(final Collection<? extends T> entities) throws IllegalStateException, UncheckedSQLException, SQLException, IllegalArgumentException {
        batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves (inserts) multiple entities with a specified batch size.
     * The entities are inserted in batches of the specified size for optimal performance.
     * As with {@link #save(Object)}, the ID column is included for an entity only when its ID is set.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = generateLargeUserList();
     * dao.batchSave(users, 1000);   // Insert in batches of 1000
     * }</pre>
     *
     * @param entities the collection of entities to insert
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     *                     With more than one element, all of them run in one transaction, even if they fit in one batch.
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void batchSave(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Batch saves entities with only the specified properties using default batch size.
     * Only the listed properties will be included in the INSERT statements.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * @param entities the collection of entities to insert
     * @param propNamesToSave the property names to include in the INSERT (must not be {@code null} or empty).
     *                          Each name is resolved to a property of the DAO's entity class as leniently as a column
     *                          label (ignoring case and underscores, or by the property's column name), and the statement is built
     *                          and bound with that property: {@code "FIRST_NAME"} and {@code "firstname"} both name the property
     *                          {@code firstName} and write its column.
     * @throws IllegalArgumentException if {@code propNamesToSave} is {@code null} or empty or has a
     *         {@code null} or blank element or a name that is not a property of the DAO's entity class (a property declared only by
     *         a subclass is rejected; also when {@code entities} is {@code null}
     *         or empty),
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    default void batchSave(final Collection<? extends T> entities, final Collection<String> propNamesToSave)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException {
        batchSave(entities, propNamesToSave, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves entities with only the specified properties and custom batch size.
     * Combines property selection with batch processing for optimal performance.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * @param entities the collection of entities to insert
     * @param propNamesToSave the property names to include (must not be {@code null} or empty).
     *                          Each name is resolved to a property of the DAO's entity class as leniently as a column
     *                          label (ignoring case and underscores, or by the property's column name), and the statement is built
     *                          and bound with that property: {@code "FIRST_NAME"} and {@code "firstname"} both name the property
     *                          {@code firstName} and write its column.
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     *                     With more than one element, all of them run in one transaction, even if they fit in one batch.
     * @throws IllegalArgumentException if {@code propNamesToSave} is {@code null} or empty or has a
     *         {@code null} or blank element or a name that is not a property of the DAO's entity class (a property declared only by
     *         a subclass is rejected; also when {@code entities} is {@code null}
     *         or empty), if {@code batchSize} is not positive,
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written),
     *         or a batch entity lacks a property required by the named SQL parameters
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void batchSave(final Collection<? extends T> entities, final Collection<String> propNamesToSave, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Batch saves entities using a custom named INSERT SQL with default batch size.
     * The SQL should use named parameters matching entity properties.
     * Writes nothing if {@code entities} is {@code null} or empty; only {@code namedInsertSql} and, on a non-update DAO,
     * the statement kind are still validated then (the parameters of {@code namedInsertSql} are not parsed).
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank,
     *                                  or, for a non-empty {@code entities}, if {@code namedInsertSql} contains positional (unnamed) parameters,
     *                                  or if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as a {@link NonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or {@code INSERT} statement (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    @Beta
    default void batchSave(final String namedInsertSql, final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException {
        batchSave(namedInsertSql, entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves entities using a custom named INSERT SQL with specified batch size.
     * Provides maximum control over batch insert operations.
     * Writes nothing if {@code entities} is {@code null} or empty; only {@code namedInsertSql}, {@code batchSize} and, on a non-update DAO,
     * the statement kind are still validated then (the parameters of {@code namedInsertSql} are not parsed).
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     *                     With more than one element, all of them run in one transaction, even if they fit in one batch.
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank, or if {@code batchSize} is not positive,
     *                                  or, for a non-empty {@code entities}, if {@code namedInsertSql} contains positional (unnamed) parameters,
     *                                  or if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as a {@link NonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or {@code INSERT} statement (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    @Beta
    void batchSave(final String namedInsertSql, final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

}
