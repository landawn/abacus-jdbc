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
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;

/**
 * Insert capability of {@link CrudDao}: generated-ID extraction and generation, plus
 * {@code insert}/{@code batchInsert} returning generated IDs.
 * Extends {@link InsertOps}.
 *
 * <p><b>{@code insert} vs {@code save}:</b> {@code insert}/{@code batchInsert} return the inserted IDs
 * and populate database-generated IDs on the entities. The inherited {@link InsertOps#save save}/{@code batchSave}
 * methods return {@code void}; they do not retrieve database-generated IDs or write them back to the entities.
 * Use {@code insert} when subsequent operations need the generated ID.</p>
 *
 * <p><b>Composite IDs:</b> some drivers (e.g. MySQL, SQL Server) return only the auto-generated column of a composite
 * key, under a label such as {@code GENERATED_KEY} that names no property. That value is assigned only to the ID
 * property declared as database-generated ({@code @ReadOnlyId}, {@code @Id} with {@code @ReadOnly}, or JPA
 * {@code @GeneratedValue}); without exactly one such declaration it is not assigned (a warning is logged). Override
 * {@link #idExtractor()} (or register a custom extractor with {@code JdbcUtil.setIdExtractorForDao} for
 * {@link CrudDao} and {@link UncheckedCrudDao}) for other layouts.</p>
 *
 * <p>A {@code batchInsert} with more than one entity uses a single transaction across all batches.
 * The DAO writes database-generated IDs back after its transaction scope commits. A single entity
 * normally needs no additional scope. The overloads without custom SQL or a property list also open
 * a scope for one entity if {@code generateId()} leaves the ID unset.</p>
 *
 * <p>When Spring owns the connection, the batch scope participates in the Spring transaction.
 * Register a {@link com.landawn.abacus.jdbc.SpringTransactionTracker} with its manager before the
 * transaction begins. Without it, opening the scope fails with {@code IllegalStateException}.
 * Spring handles the commit. A failed scope marks the Spring transaction rollback-only.</p>
 *
 * <p><b>Rollback of an enclosing transaction.</b> When the transaction rolls back, the DAO attempts to restore
 * the original ID on each entity that still has the value written by the insert. An application change made
 * after the insert takes precedence. Without an enclosing transaction, a failure during ID generation, binding
 * or execution restores application-generated IDs. If a batch starts its own transaction, a key-reading failure
 * also rolls it back and restores those IDs. For a single auto-committed statement, a key-reading failure leaves
 * application-generated IDs intact because the insert may already have committed.</p>
 *
 * <p>Spring reports rollback through transaction synchronization, enabled by default. Register a
 * {@link com.landawn.abacus.jdbc.SpringTransactionTracker} with each transaction manager before starting work.
 * Then the ID follows the transaction owning the connection even while a different manager runs an inner
 * transaction. Without tracking, a direct insert can observe only the innermost transaction's callbacks, so
 * its ID can diverge from the stored row. With synchronization disabled, a successful insert keeps its ID
 * even if Spring later rolls back. A participating scope that marks its transaction rollback-only can still
 * restore its own changes.</p>
 *
 * <p>On Spring 6.2 or later, rolling back to a savepoint restores the IDs assigned since that savepoint. Marking
 * a participating transaction rollback-only restores IDs since the newest open savepoint immediately. Earlier
 * inserts can still commit if Spring clears the JDBC rollback-only flag during a nested rollback. The tracker
 * retires the savepoint when Spring reports successful nested completion. Retaining a released manual savepoint
 * can delay restoration of earlier IDs until transaction completion. Spring reports rollback before attempting it.
 * If that attempt fails, the IDs have already been restored. Older Spring versions report only the enclosing
 * outcome, so a savepoint rollback on its own leaves the IDs unchanged. With multiple managers, prefer
 * {@code PROPAGATION_NESTED}. Create a manual
 * savepoint while its own manager controls synchronization, as explained by
 * {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.</p>
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudDao
 * @see InsertOps
 */
@SuppressWarnings("RedundantThrows")
sealed interface CrudInsertOps<T, ID, TD extends DaoBase<T, TD>> extends InsertOps<T, TD> permits CrudDao, NonUpdateCrudDao, UncheckedCrudInsertOps {
    /**
     * Returns a {@link Jdbc.BiRowMapper} that extracts an ID from generated-key rows returned by an insert.
     * Override this method when the framework's default ID extraction strategy is not suitable.
     *
     * <p>Returning {@code null} selects the built-in extractor or, for {@link CrudDao} and {@link UncheckedCrudDao},
     * one registered with {@link JdbcUtil#setIdExtractorForDao(Class, Jdbc.BiRowMapper)} before creating the DAO.
     * Override this method to customize extraction on a {@link NonUpdateCrudDao} or {@link UncheckedNonUpdateCrudDao}.
     * A non-null result takes precedence over any registration. This method is called the first time an insert
     * needs an extractor, and its result is then reused for the life of the DAO instance. A custom {@code @Query}
     * INSERT into another table reads that table's key independently of this extractor, including when an entity supplies
     * its parameters. Such an INSERT does not write that table's generated key onto the input entity.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // In the DAO interface, e.g. interface UserDao extends CrudDao<User, Long, UserDao>
     * @Override
     * default Jdbc.BiRowMapper<Long> idExtractor() {
     *     return (rs, columnLabels) -> rs.getLong(1);
     * }
     * }</pre>
     *
     * @return an ID extractor, or {@code null} to use the default extraction strategy
     */
    @SuppressWarnings("SameReturnValue")
    @NonDBOperation
    default Jdbc.BiRowMapper<ID> idExtractor() {
        return null;
    }

    /**
     * Generates a new ID for entity insertion.
     *
     * <p>Override this method for client-side strategies such as UUIDs or sequences. The default
     * implementation throws because ID generation is normally handled by the database.</p>
     *
     * @return the generated ID
     * @throws UnsupportedOperationException if client-side ID generation is not supported
     * @throws SQLException if an overriding implementation fails while accessing the database to generate an ID
     * @deprecated ID generation should typically be handled by the database. Override this method
     *             only when a client-side ID generation strategy is required.
     */
    @Deprecated
    @NonDBOperation
    default ID generateId() throws UnsupportedOperationException, SQLException {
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
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "Doe", "john@example.com");
     * Long userId = userDao.insert(user);
     * System.out.println("Created user with ID: " + userId);
     * }</pre>
     *
     * @param entity the entity to insert (must not be {@code null})
     * @return the ID of the inserted entity (either database-generated or entity-provided)
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled
     *         and the entity's ID is not set, but {@link #generateId()} has not been overridden
     * @throws IllegalStateException if the ownership of a Spring connection holder bound to the data source cannot be determined (the
     *         insert registers the put-back of the entity's ID with a transaction enclosing it)
     * @throws UncheckedSQLException if direct connection acquisition fails or the DAO cannot read auto-commit
     *         on the connection bound to the data source.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    ID insert(final T entity) throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Inserts the specified entity with only the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setEmail("john@example.com");
     * user.setCreatedDate(new java.util.Date());
     * Long userId = userDao.insert(user, Arrays.asList("email", "createdDate"));
     * }</pre>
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
     * @throws UncheckedSQLException if direct connection acquisition fails or the DAO cannot read auto-commit
     *         on the connection bound to the data source.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    ID insert(final T entity, final Collection<String> propNamesToInsert)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Inserts an entity using a custom named SQL insert statement.
     * The SQL should use named parameters (for example, {@code :propName}) that match the entity's property names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO users (name, email, status) VALUES (:name, :email, 'ACTIVE')";
     * User user = new User("John", "john@example.com");
     * Long userId = userDao.insert(sql, user);
     * }</pre>
     *
     * @param namedInsertSql the named parameter SQL insert statement
     * @param entity the entity whose properties will be bound to the named parameters
     * @return the ID of the inserted entity (either database-generated or entity-provided)
     * @throws IllegalArgumentException if {@code namedInsertSql} is {@code null}, empty or blank, or if {@code entity} is {@code null},
     *                                  or if {@code namedInsertSql} contains positional (unnamed) parameters,
     *                                  or if {@code entity} has no property for a named parameter in {@code namedInsertSql}
     *                                  other than the reserved {@code now}, {@code sysTime} and {@code sysDate}
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and the entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as a
     *         {@link NonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows
     * @throws IllegalStateException if the ownership of a Spring connection holder bound to the data source cannot be determined (the
     *         insert registers the put-back of the entity's ID with a transaction enclosing it)
     * @throws UncheckedSQLException if direct connection acquisition fails or the DAO cannot read auto-commit
     *         on the connection bound to the data source.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    ID insert(final String namedInsertSql, final T entity)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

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
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = Arrays.asList(
     *     new User("John", "john@example.com"),
     *     new User("Jane", "jane@example.com")
     * );
     * List<Long> ids = userDao.batchInsert(users);
     * }</pre>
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
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    default List<ID> batchInsert(final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException {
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
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> largeUserList = loadUsers();                      // 10000 users
     * List<Long> ids = userDao.batchInsert(largeUserList, 1000);   // Process in batches of 1000
     * }</pre>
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
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    List<ID> batchInsert(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Performs batch insert with only the specified properties for all entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadUsers();
     * // Only insert email and createdDate for all users
     * List<Long> ids = userDao.batchInsert(users, Arrays.asList("email", "createdDate"));
     * }</pre>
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
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    default List<ID> batchInsert(final Collection<? extends T> entities, final Collection<String> propNamesToInsert)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException {
        return batchInsert(entities, propNamesToInsert, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch insert with only specified properties and custom batch size.
     * This provides fine-grained control over both what fields are inserted and how the batch is processed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> largeUserList = loadUsers();   // 20000 users
     * // Insert only name and email fields in batches of 1000
     * List<Long> ids = userDao.batchInsert(largeUserList, Arrays.asList("name", "email"), 1000);
     * }</pre>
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
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    List<ID> batchInsert(final Collection<? extends T> entities, final Collection<String> propNamesToInsert, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

    /**
     * Performs batch insert using a custom named SQL statement with the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Inserts nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax) and, on a non-update DAO, the statement kind are still validated then.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO users (name, email, status) VALUES (:name, :email, 'PENDING')";
     * List<User> users = loadPendingUsers();
     * List<Long> ids = userDao.batchInsert(sql, users);
     * }</pre>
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
     *                                  or contains positional (unnamed) parameters (checked even when {@code entities} is {@code null} or empty),
     *                                  or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and an entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as a
     *         {@link NonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities}
     *         is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    @Beta
    default List<ID> batchInsert(final String namedInsertSql, final Collection<? extends T> entities)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException {
        return batchInsert(namedInsertSql, entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch insert using a custom named SQL statement with specified batch size.
     * The SQL should use named parameters (for example, {@code :propName}) matching entity properties.
     * Inserts nothing if {@code entities} is {@code null} or empty; {@code namedInsertSql} (including its
     * named-parameter syntax), {@code batchSize} and, on a non-update DAO, the statement kind are still validated then.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "INSERT INTO users (name, email, status, created_date) " +
     *              "VALUES (:name, :email, 'ACTIVE', CURRENT_TIMESTAMP)";
     * List<User> largeUserList = loadNewUsers();   // 15000 users
     * List<Long> ids = userDao.batchInsert(sql, largeUserList, 1000);
     * }</pre>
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
     *                                  or contains positional (unnamed) parameters, or if {@code batchSize} is not positive
     *                                  (all checked even when {@code entities} is {@code null} or empty),
     *                                  or, for a non-empty {@code entities}, if an element of {@code entities} has no property for a named parameter in
     *                                  {@code namedInsertSql} other than the reserved {@code now}, {@code sysTime} and {@code sysDate},
     *                                  or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws UnsupportedOperationException if {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertWithSqlIfIdNotSet()} is
     *         enabled and an entity's ID is not set, but {@link #generateId()} has not been overridden; or if this is a non-update DAO (such as a
     *         {@link NonUpdateCrudDao}) and {@code namedInsertSql} is not a {@code SELECT} or an {@code INSERT} that only adds rows (also when {@code entities}
     *         is {@code null} or empty)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if the DAO cannot
     *         determine transaction ownership or join the required Spring transaction (which requires a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} when participating in Spring).
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails due
     *         to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an INSERT statement, or reading its generated keys fails
     */
    @Beta
    List<ID> batchInsert(final String namedInsertSql, final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UnsupportedOperationException, IllegalStateException, UncheckedSQLException, SQLException;

}
