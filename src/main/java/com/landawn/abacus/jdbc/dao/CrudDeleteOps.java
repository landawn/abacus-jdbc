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

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Delete capability of {@link CrudDao}: {@code delete}/{@code deleteById}/{@code batchDelete}/{@code batchDeleteByIds}.
 * Extends {@link DeleteOps}.
 * 
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface CrudDeleteOps<T, ID, TD extends DaoBase<T, TD>> extends DeleteOps<T, TD> permits CrudDao, UncheckedCrudDeleteOps {
    /**
     * Deletes an entity from the database, identifying it by its ID property(ies).
     * The entity must have its ID field(s) populated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.getOrNull(userId);
     * int deletedRows = userDao.delete(user);
     * if (deletedRows > 0) {
     *     System.out.println("User deleted successfully");
     * }
     * }</pre>
     *
     * @param entity the entity to delete (must have its ID populated)
     * @return the number of rows deleted (typically 1 if successful, 0 if not found)
     * @throws IllegalArgumentException if {@code entity} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     */
    int delete(final T entity) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Deletes an entity by its ID.
     * This is more efficient than loading the entity first and then deleting it.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int deletedRows = userDao.deleteById(userId);
     * if (deletedRows == 0) {
     *     System.out.println("User not found");
     * }
     * }</pre>
     *
     * @param id the ID of the entity to delete
     * @return the number of rows deleted (typically 1 if successful, 0 if not found)
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     */
    int deleteById(final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Performs batch delete of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Each entity must have its ID field(s) populated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> usersToDelete = getInactiveUsers();
     * int totalDeleted = userDao.batchDelete(usersToDelete);
     * System.out.println(totalDeleted + " users deleted");
     * }</pre>
     *
     * @param entities the collection of entities to delete
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails, or starting or completing an internally required transaction fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null} (checked for every element before any statement runs or a
     *         transaction scope begins), or an entity lacks a property required by the generated DELETE statement
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    default int batchDelete(final Collection<? extends T> entities)
            throws IllegalStateException, UncheckedSQLException, SQLException, IllegalArgumentException, ArithmeticException {
        return batchDelete(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch delete of multiple entities with a specified batch size.
     * Large collections will be processed in batches of the specified size.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> largeDeleteList = getInactiveUsers();   // 20000 inactive users
     * int totalDeleted = userDao.batchDelete(largeDeleteList, 1000);
     * System.out.println(totalDeleted + " users deleted");
     * }</pre>
     *
     * @param entities the collection of entities to delete
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     *                     With more than one element, all of them run in one transaction, even if they fit in one batch.
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *         if an element of {@code entities} is {@code null} (checked for every element before any statement runs or a
     *         transaction scope begins), or an entity lacks a property required by the generated DELETE statement
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails, or starting or completing an internally required transaction fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    int batchDelete(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

    /**
     * Deletes multiple entities by their IDs using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * This is more efficient than deleting entities one by one.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L, 4L, 5L);
     * int deletedCount = userDao.batchDeleteByIds(userIds);
     * System.out.println(deletedCount + " users deleted");
     * }</pre>
     *
     * @param ids the collection of IDs to delete
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code ids} is {@code null} or empty
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails, or starting or completing an internally required transaction fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws IllegalArgumentException if an element of {@code ids} is {@code null} and the entity uses a composite ID (checked for every element
     *         before any statement runs or a transaction scope begins; a {@code null} single-property ID is bound as
     *         {@code id = NULL} and deletes no row)
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    default int batchDeleteByIds(final Collection<? extends ID> ids)
            throws IllegalStateException, UncheckedSQLException, SQLException, IllegalArgumentException, ArithmeticException {
        return batchDeleteByIds(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Deletes multiple entities by their IDs with a specified batch size.
     * Each ID is deleted by its own by-ID DELETE statement; the statements are sent in JDBC batches of {@code batchSize}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> largeIdList = getExpiredUserIds();   // 40000 IDs
     * // Send the DELETE statements in JDBC batches of 2000
     * int deletedCount = userDao.batchDeleteByIds(largeIdList, 2000);
     * }</pre>
     *
     * @param ids the collection of IDs to delete
     * @param batchSize the number of IDs to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     *                     With more than one element, all of them run in one transaction, even if they fit in one batch.
     * @return the total number of rows deleted (batch entries for which the driver reports {@code Statement.SUCCESS_NO_INFO}
     *         contribute 0); 0, without executing any statement, if {@code ids} is {@code null} or empty
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *         or if an element of {@code ids} is {@code null} and the entity uses a composite ID (checked for every element
     *         before any statement runs or a transaction scope begins; a {@code null} single-property ID is bound as
     *         {@code id = NULL} and deletes no row)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one element opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails, or starting or completing an internally required transaction fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total affected-row count overflows an {@code int}
     */
    int batchDeleteByIds(final Collection<? extends ID> ids, final int batchSize)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

}
