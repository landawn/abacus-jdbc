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
@SuppressWarnings("RedundantThrows")
sealed interface InsertOps<T, TD extends DaoBase<T, TD>> extends DaoBase<T, TD> permits Dao, NonUpdateDao, CrudInsertOps, UncheckedInsertOps {
    /**
     * Saves (inserts) the specified entity to the database.
     * Includes insertable properties and omits unset ID columns if there are other columns to insert.
     * A null or numeric zero ID is unset. A composite ID is unset only when all components are unset.
     * The DAO does not retrieve generated keys or modify the entity's ID.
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
     * @param propNamesToSave property or mapped column names to insert. Use one spelling of each property.
     *         For example, {@code FIRST_NAME} and {@code firstname} both resolve to {@code firstName}
     *         and write its mapped column.
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code propNamesToSave} is null, empty,
     *         contains a null, blank or unknown name or a property that is not a mapped column
     *         ({@code @Transient}, {@code @JoinedBy}), or names the same property twice. Only properties
     *         of the DAO's declared entity class are accepted.
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void save(final T entity, final Collection<String> propNamesToSave) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Saves (inserts) the entity using a custom named INSERT SQL statement.
     * The SQL should use named parameters (for example, {@code :propName}) that match the entity properties.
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
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void save(final String namedInsertSql, final T entity) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException, SQLException;

    /**
     * Batch saves (inserts) multiple entities using the default batch size.
     * The DAO does not retrieve database-generated keys.
     * As with {@link #save(Object)}, an unset ID is omitted unless it is the only insertable column.
     * Does nothing if {@code entities} is {@code null} or empty.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = Arrays.asList(user1, user2, user3);
     * dao.batchSave(users);
     * }</pre>
     *
     * @param entities the collection of entities to insert
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     * @see #batchSave(Collection, int)
     */
    default void batchSave(final Collection<? extends T> entities) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException {
        batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Batch saves (inserts) multiple entities with a specified batch size.
     * Rows with explicit and unset IDs can require different INSERT statements within a batch.
     * As with {@link #save(Object)}, an unset ID is omitted unless it is the only insertable column.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = generateLargeUserList();
     * dao.batchSave(users, 1000);   // Insert in batches of 1000
     * }</pre>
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
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.batchSave(users, List.of("name", "email"));
     * }</pre>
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
     * Each statement binds the same selected columns in the supplied order.
     * Writes nothing if {@code entities} is {@code null} or empty (the other arguments are still validated).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.batchSave(users, List.of("name", "email"), 250);
     * }</pre>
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
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    void batchSave(final Collection<? extends T> entities, final Collection<String> propNamesToSave, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Batch saves entities using a custom named INSERT SQL with default batch size.
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Writes nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax) and, on a non-update DAO, the statement kind are still validated then.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.batchSave("INSERT INTO users (name, email) VALUES (:name, :email)", users);
     * }</pre>
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *                                  or contains positional (unnamed) parameters (checked even when {@code entities} is {@code null} or empty),
     *                                  or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as a {@link NonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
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
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Writes nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax), {@code batchSize} and, on a non-update DAO, the statement kind are still validated then.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * dao.batchSave("INSERT INTO users (name, email) VALUES (:name, :email)", users, 250);
     * }</pre>
     *
     * @param namedInsertSql the named INSERT SQL statement
     * @param entities the entities providing parameter values
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *         when the input contains more than one element.
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty, blank,
     *                                  or contains positional (unnamed) parameters, or if {@code batchSize} is not positive
     *                                  (all checked even when {@code entities} is {@code null} or empty),
     *                                  or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if this is a non-update DAO (such as a {@link NonUpdateDao}) and {@code namedInsertSql}
     *         is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities} is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if acquiring a required database connection outside Spring fails, or starting or completing an internally required
     *         transaction fails; on the Spring path, acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing an INSERT statement fails
     */
    @Beta
    void batchSave(final String namedInsertSql, final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

}
