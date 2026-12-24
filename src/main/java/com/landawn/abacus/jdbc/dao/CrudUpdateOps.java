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
import java.util.Map;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.util.N;

/**
 * Update capability of {@link CrudDao}: id/entity-based {@code update}/{@code batchUpdate}.
 * Extends {@link UpdateOps}.
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudDao
 */
@SuppressWarnings("RedundantThrows")
sealed interface CrudUpdateOps<T, ID, TD extends DaoBase<T, TD>> extends UpdateOps<T, TD> permits CrudDao, UncheckedCrudUpdateOps {
    /**
     * Updates an existing row using the entity's ID properties as the search key.
     * The statement writes all updatable non-ID properties, including nulls.
     * A {@code null} ID component is bound as {@code key = NULL}, which matches no row, so nothing is updated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * user.setEmail("newemail@example.com");
     * user.setLastModified(new java.util.Date());
     * int updatedRows = userDao.update(user);
     * }</pre>
     *
     * @param entity the entity with updated values (must have its ID populated)
     * @return the number of rows updated (typically 1 if successful, 0 if not found); also 0, without executing any
     *         statement, if the entity class has no updatable non-ID property
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    int update(final T entity) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Updates only the specified properties of an existing entity.
     * Properties not included in {@code propNamesToUpdate} will not be modified.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setId(userId);
     * user.setEmail("newemail@example.com");
     * user.setLastModified(new java.util.Date());
     * // Only update email and lastModified fields
     * int rows = userDao.update(user, Arrays.asList("email", "lastModified"));
     * }</pre>
     *
     * @param entity the entity containing the values to update
     * @param propNamesToUpdate the distinct property names to update (must not be {@code null} or empty); an element that is a raw
     *                          SET expression, such as {@code "score = score + 5"}, is used as the assignment itself, without
     *                          a generated placeholder (property names in it are mapped to column names).
     *                         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *                         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *                         also counts as a write to that column. Omit SQL comments from raw assignments.
     *                         Selecting an ID property by name binds the same value in {@code SET} and
     *                         {@code WHERE}, even when the value is a stream.
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code propNamesToUpdate} is {@code null} or empty, if
     *         a target is repeated, null, blank, a property that is not a mapped column ({@code @Transient}, {@code @JoinedBy})
     *         or neither an entity property nor a raw SET expression, or if a raw SET expression contains a SQL comment
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    int update(final T entity, final Collection<String> propNamesToUpdate) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Updates a single property of the entity identified by ID.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * userDao.update("lastLoginTime", new java.util.Date(), userId);
     * userDao.update("failedLoginAttempts", 0, userId);
     * }</pre>
     *
     * @param propName the property or column to update. Recognized property aliases use the mapped column.
     * @param propValue the new value for the property or a {@code Condition} supplying a SQL expression
     * @param id the ID of the entity to update
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code propName} is null, blank, contains a SQL comment or names a property that is not a
     *         mapped column ({@code @Transient}, {@code @JoinedBy}), if {@code id} is null,
     *         or if the DAO cannot resolve a literal or comment boundary in a value expression. Examples
     *         are an unfinished block comment, an executable {@code /*!} or {@code /*M!} comment on MySQL or MariaDB, and
     *         another comment opener inside a {@code /*+} optimizer hint on Oracle, MySQL or MariaDB
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     * @see #update(Map, Object)
     */
    default int update(final String propName, final Object propValue, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(propName, cs.propName);
        N.checkArgNotNull(id, cs.id);

        return update(DaoUtil.singleUpdate(propName, propValue), id);
    }

    /**
     * Updates multiple properties of an entity identified by ID without loading the entire entity.
     * Keys that resolve to an entity property, including spelling variants such as {@code FIRST_NAME} for
     * {@code firstName}, write the property's mapped column; a key naming a property that is not a mapped column is rejected.
     * Other keys are passed to the SQL builder as column names.
     * Use a {@code Condition} value such as {@code Filters.expr("score + 1")} for a SQL expression.
     * Column names cannot contain SQL comments. The DAO reads comments in a value expression with the
     * database's syntax, and rejects those it cannot pass safely to the SQL builder, as listed for
     * {@code IllegalArgumentException} below. A null or type-compatible value uses the property's JDBC conversion, including custom
     * {@code @Type} mappings. Other values bind by runtime type. An {@code InputStream} or {@code Reader}
     * for a property using the default object handler binds as a binary or character stream.
     *
     * <p>For a composite ID, every ID property is matched, as by {@code getOrNull(id)} and {@code deleteById(id)}: an
     * {@code EntityId} that lacks one of the ID properties, or holds {@code null} for one, matches no row.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> updates = new HashMap<>();
     * updates.put("status", "ACTIVE");
     * updates.put("lastModified", new java.util.Date());
     * updates.put("modifiedBy", currentUserId);
     * userDao.update(updates, userId);
     * }</pre>
     *
     * @param updateProps property or column names and the values to assign
     * @param id the ID of the entity to update
     * @return the number of rows updated
     * @throws IllegalArgumentException if {@code id} is null, if {@code updateProps} is null or empty, contains a
     *         null or blank key, assigns the same property twice or names a property that is not a mapped column
     *         ({@code @Transient}, {@code @JoinedBy}), if a key contains a SQL comment, or if the DAO cannot
     *         resolve a literal or comment boundary in a value expression. Examples
     *         are an unfinished block comment, an executable {@code /*!} or {@code /*M!} comment on MySQL or MariaDB, and
     *         another comment opener inside a {@code /*+} optimizer hint on Oracle, MySQL or MariaDB
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    int update(final Map<String, Object> updateProps, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Performs batch update of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * The statement writes all updatable non-ID properties of each entity.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadUsersToUpdate();
     * users.forEach(u -> u.setLastModified(new java.util.Date()));
     * int totalUpdated = userDao.batchUpdate(users);
     * }</pre>
     *
     * @param entities the collection of entities to update
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null}
     *         or empty or the entity class has no updatable non-ID property
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if direct connection acquisition fails or a transaction cannot start or finish
     *         due to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    default int batchUpdate(final Collection<? extends T> entities)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        return batchUpdate(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch update of multiple entities with a specified batch size.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> largeUserList = loadUsers();   // 5000 users
     * largeUserList.forEach(u -> u.setLastModified(new java.util.Date()));
     * // Process in batches of 500
     * int totalUpdated = userDao.batchUpdate(largeUserList, 500);
     * }</pre>
     *
     * @param entities the collection of entities to update
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *                  when the input contains more than one element.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null}
     *         or empty or the entity class has no updatable non-ID property
     * @throws IllegalArgumentException if {@code batchSize} is not positive (checked even when {@code entities} is {@code null} or empty),
     *         or if an element of {@code entities} is {@code null} (checked for every element before any row is written)
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if direct connection acquisition fails or a transaction cannot start or finish
     *         due to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    int batchUpdate(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

    /**
     * Performs batch update of multiple entities updating only the specified properties.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadUsers();
     * users.forEach(u -> {
     *     u.setStatus("INACTIVE");
     *     u.setDeactivatedDate(new java.util.Date());
     * });
     * int rows = userDao.batchUpdate(users, Arrays.asList("status", "deactivatedDate"));
     * }</pre>
     *
     * @param entities the collection of entities to update
     * @param propNamesToUpdate the distinct property names to update for all entities (must not be {@code null} or empty);
     *                          an element may also be a raw SET expression such as {@code "score = score + 5"}.
     *                         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *                         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *                         also counts as a write to that column. Omit SQL comments from raw assignments.
     *                         Selecting an ID property by name binds the same value in {@code SET} and
     *                         {@code WHERE}, even when the value is a stream.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code propNamesToUpdate} is {@code null} or empty, if a target is repeated, null, blank,
     *         a property that is not a mapped column ({@code @Transient}, {@code @JoinedBy}) or neither an entity property nor a
     *         raw SET expression (checked even when {@code entities} is {@code null} or empty),
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written), or,
     *         when {@code entities} has an element, if a raw SET expression contains a SQL comment
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if direct connection acquisition fails or a transaction cannot start or finish
     *         due to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    default int batchUpdate(final Collection<? extends T> entities, final Collection<String> propNamesToUpdate)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        return batchUpdate(entities, propNamesToUpdate, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch update of multiple entities updating only specified properties with custom batch size.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadLargeUserList();   // 10000 users
     * users.forEach(u -> {
     *     u.setStatus("VERIFIED");
     *     u.setVerifiedDate(new java.util.Date());
     * });
     * // Update only status and verifiedDate in batches of 500
     * int rows = userDao.batchUpdate(users, Arrays.asList("status", "verifiedDate"), 500);
     * }</pre>
     *
     * @param entities the collection of entities to update
     * @param propNamesToUpdate the distinct property names to update for all entities (must not be {@code null} or empty);
     *                          an element may also be a raw SET expression such as {@code "score = score + 5"}.
     *                         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *                         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *                         also counts as a write to that column. Omit SQL comments from raw assignments.
     *                         Selecting an ID property by name binds the same value in {@code SET} and
     *                         {@code WHERE}, even when the value is a stream.
     * @param batchSize maximum number of entities per JDBC batch. All batches share one transaction
     *                  when the input contains more than one element.
     * @return the total number of rows updated (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code propNamesToUpdate} is {@code null} or empty, if a target is repeated, null, blank,
     *         a property that is not a mapped column ({@code @Transient}, {@code @JoinedBy}) or neither an entity property nor a
     *         raw SET expression, or if {@code batchSize} is not positive
     *         (all checked even when {@code entities} is {@code null} or empty),
     *         if an element of {@code entities} is {@code null} (checked for every element before any row is written), or,
     *         when {@code entities} has an element, if a raw SET expression contains a SQL comment
     * @throws IllegalStateException if a transaction scope is required (more than one element) and the DAO's
     *         {@code dataSource()} returns {@code null} (rejected before any statement runs), or if a multi-element
     *         operation cannot participate in a Spring transaction, for example because its manager lacks a
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker}.
     *         See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} for the participation requirements.
     * @throws UncheckedSQLException if direct connection acquisition fails or a transaction cannot start or finish
     *         due to a SQL error. Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    int batchUpdate(final Collection<? extends T> entities, final Collection<String> propNamesToUpdate, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

}
