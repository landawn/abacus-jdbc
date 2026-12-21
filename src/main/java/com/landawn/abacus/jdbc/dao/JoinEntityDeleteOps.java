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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * Delete-side view of {@link JoinEntityHelper}: declares the join-entity <i>delete</i> operations
 * ({@code deleteJoinEntities} and {@code deleteAllJoinEntities} families); the internal accessor
 * methods it relies on are inherited from {@link JoinEntityBase}.
 *
 * <p>Mixed together with {@link JoinEntityReadOps} it forms the full {@link JoinEntityHelper}.
 * It is intentionally omitted from read-only DAOs so that join-entity deletion is unavailable at
 * compile time rather than throwing at runtime.</p>
 *
 * <p><b>&#9888; Warning:</b> Outside a transaction, parallel delete operations run on the executor, each delete on a
 * connection of its own and committed on its own, and may continue after another task fails: partial database deletion is
 * therefore possible unless the application supplies stronger coordination. Inside a transaction on the DAO's data source
 * (or when transaction ownership cannot be determined or {@code dataSource()} returns {@code null}),
 * they delete as the sequential overloads do, on the calling thread without using the executor, stopping at the first failure.
 * A join property name listed more than once in a collection is deleted once. Deletes retain the
 * validated names and owners even if a routing or executor callback changes the supplied collections.
 * An empty property selection at the time of the copy returns zero after argument validation
 * and does not start a transaction. Keep the join key values on the owners stable until deletion finishes.</p>
 *
 * <p>Within a {@link com.landawn.abacus.jdbc.JdbcUtil#openDaoCacheScope() cache scope}, a join
 * delete invalidates entries for the source and referenced tables, including any junction tables
 * mapped to that target by the source DAO. The database handles any cascading deletes.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing {@link Dao} interface type that owns this helper
 *
 * @see JoinEntityHelper
 * @see JoinEntityReadOps
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface JoinEntityDeleteOps<T, TD extends Dao<T, TD>> extends JoinEntityBase<T, TD> permits JoinEntityHelper, UncheckedJoinEntityDeleteOps {
    /**
     * Deletes all join entities of the specified type for a single entity.
     * If multiple properties in the entity class are joined to the specified type, all of them are deleted within a single transaction.
     * This deletes the related rows from the database; the in-memory join properties of {@code entity} are left unchanged.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete all orders associated with the user
     * int deletedCount = userDao.deleteJoinEntities(user, Order.class);
     * }</pre>
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityClass the class of the join entities to delete
     * @return the total number of deleted records
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null},
     *                                  or if no join property of the specified type is found in the entity class,
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    @SuppressWarnings("deprecation")
    default int deleteJoinEntities(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() == 1) {
            return deleteJoinEntities(entity, joinEntityPropNames.get(0));
        } else {
            // Before the scope begins, as the names are: a disallowed null/default join key was rejected only while the first
            // DELETE was bound inside the scope, whose failure then marked the caller's transaction rollback-only.
            DaoUtil.checkJoinKeys(this, joinEntityPropNames, entity);

            return deleteInTransaction(joinEntityPropNames, name -> deleteJoinEntities(entity, name));
        }
    }

    /**
     * Deletes all join entities of the specified type for a collection of entities.
     * If multiple properties in the entity class are joined to the specified type, all of them are deleted within a single transaction.
     * This deletes the related rows from the database; the in-memory join properties of the entities are left unchanged.
     * If {@code entities} is {@code null} or empty, this method returns 0 without executing a DELETE statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("status", "inactive"));
     * // Delete all orders for inactive users
     * int deletedCount = userDao.deleteJoinEntities(users, Order.class);
     * }</pre>
     *
     * @param entities the collection of entities for which to delete join entities.
     *                 If {@code null} or empty, this method returns 0 without executing a DELETE statement
     * @param joinEntityClass the class of the join entities to delete
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    @SuppressWarnings("deprecation")
    default int deleteJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return 0;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() == 1) {
            return deleteJoinEntities(owners, joinEntityPropNames.get(0));
        } else {
            // Before the scope begins, as the names are: a null element, or a disallowed null/default join key, was rejected by
            // the first delete inside the scope, whose failure then marked the caller's transaction rollback-only.
            DaoUtil.checkEntitiesNotNullAndGetFirst(owners);
            DaoUtil.checkAllJoinKeys(this, joinEntityPropNames, owners);

            return deleteInTransaction(joinEntityPropNames, name -> deleteJoinEntities(owners, name));
        }
    }

    /**
     * Deletes join entities for a single entity by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     * This is an abstract method whose implementation is provided by the generated DAO.
     *
     * <p>This method deletes all related entities for the specified join property. The deletion
     * is based on the foreign key relationship defined in the {@code @JoinedBy} annotation. The
     * method constructs and executes a DELETE statement targeting the join entity table with a
     * WHERE clause matching the foreign key value(s) from the parent entity.</p>
     *
     * <p>Important notes:</p>
     * <ul>
     *   <li>This operation does NOT modify the in-memory join property of the entity</li>
     *   <li>The deletion is permanent and cannot be rolled back unless within a transaction</li>
     *   <li>Cascade deletion of further nested entities depends on database constraints</li>
     *   <li>For a many-to-many join (through an intermediate entity), the referenced entity rows themselves are deleted, located
     *       through the intermediate table; the intermediate-table rows are not deleted by this method and are expected to be
     *       removed by the database, e.g. by an {@code ON DELETE CASCADE} foreign key</li>
     *   <li>For transactional deletion of multiple properties, use {@link #deleteJoinEntities(Object, Collection)}</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete all addresses associated with the user
     * int deletedCount = userDao.deleteJoinEntities(user, "addresses");
     * System.out.println("Deleted " + deletedCount + " addresses");
     * }</pre>
     *
     * @param entity the entity for which to delete join entities. Must not be {@code null}
     * @param joinEntityPropName the property name of the join entities to delete. Must be the exact (case- and
     *                           underscore-sensitive) name of a property of the DAO's entity class that is
     *                           annotated with {@code @JoinedBy}
     * @return the total number of deleted records. Returns 0 if no matching records were found
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or does not exist or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException not thrown by the current implementation, which executes a single DELETE statement
     *         and starts no transaction of its own
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing the DELETE statement fails
     * @throws ArithmeticException not thrown by the current implementation, which returns the update count of its single
     *         DELETE statement
     */
    int deleteJoinEntities(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

    /**
     * Deletes join entities for a collection of entities by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     * This is an abstract method whose implementation is provided by the generated DAO.
     *
     * <p>The generated DAO issues one DELETE per group of up to
     * {@link com.landawn.abacus.jdbc.JdbcUtil#DEFAULT_BATCH_SIZE} parents. When the input contains more than
     * one parent, all groups share a transaction. A single parent needs no additional transaction scope.
     * The row count depends on how many related records match, which can differ from the parent count.</p>
     *
     * <p>Important notes:</p>
     * <ul>
     *   <li>This operation does NOT modify the in-memory join properties of the entities</li>
     *   <li>All deletions are permanent unless executed within a transaction</li>
     *   <li>For a many-to-many join (through an intermediate entity), the referenced entity rows themselves are deleted, located
     *       through the intermediate table; the intermediate-table rows are not deleted by this method and are expected to be
     *       removed by the database, e.g. by an {@code ON DELETE CASCADE} foreign key</li>
     *   <li>For transactional deletion of multiple properties, use {@link #deleteJoinEntities(Collection, Collection)}</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.in("id", userIdsToClean));
     * // Delete all reviews for these users
     * int deletedCount = userDao.deleteJoinEntities(users, "reviews");
     * System.out.println("Deleted " + deletedCount + " reviews for " + users.size() + " users");
     * }</pre>
     *
     * @param entities the collection of entities for which to delete join entities.
     *                 If {@code null} or empty, this method returns 0 without executing a DELETE statement
     * @param joinEntityPropName the property name of the join entities to delete. Must be the exact (case- and
     *                           underscore-sensitive) name of a property of the DAO's entity class that is
     *                           annotated with {@code @JoinedBy}
     * @return the total number of deleted records across all parent entities. Returns 0 if no
     *         matching records were found or if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or does not exist or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)});
     *         also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null}, so the
     *         shared transaction cannot be opened (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    int deleteJoinEntities(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException;

    /**
     * Deletes multiple join entities for a single entity by property names.
     * Multiple distinct properties share one transaction. Repeated names are processed once.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete orders and addresses in a single transaction
     * int deletedCount = userDao.deleteJoinEntities(user, Arrays.asList("orders", "addresses"));
     * }</pre>
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);

        final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            return 0;
        }

        if (distinctPropNames.size() == 1) {
            return deleteJoinEntities(entity, N.firstOrNullIfEmpty(distinctPropNames));
        }

        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        // WHY: validate join keys before the transaction scope begins; otherwise a disallowed null/default key
        // rejected while binding the first DELETE would mark an enclosing caller transaction rollback-only.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        return deleteInTransaction(distinctPropNames, name -> deleteJoinEntities(entity, name));
    }

    /**
     * Deletes multiple join entities for a single entity with optional parallel execution.
     * Note: when {@code inParallel} is {@code true} outside a transaction, the deletions are dispatched to the default
     * executor and therefore are not executed within a single transaction; inside a transaction on the DAO's data source,
     * they run in it, as with {@code inParallel} {@code false}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete multiple join entity types in parallel (not transactional outside a transaction)
     * int deletedCount = userDao.deleteJoinEntities(user, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteJoinEntities(Object, Collection)
     * @deprecated with {@code inParallel} enabled, parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Object, Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
            return deleteJoinEntities(entity, JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames), executor());
        } else {
            return deleteJoinEntities(entity, joinEntityPropNames);
        }
    }

    /**
     * Deletes multiple join entities for a single entity using a custom executor for parallel execution.
     * Note: outside a transaction, the deletes run on the executor's threads, each committing on a connection of its own;
     * inside a transaction on the DAO's data source, they run on the calling thread, in the transaction, as the sequential
     * overload does (stopping at the first failure).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * java.util.concurrent.ExecutorService deleteExecutor =
     *     java.util.concurrent.Executors.newFixedThreadPool(3);
     * try {
     *     int deletedCount = userDao.deleteJoinEntities(user, Arrays.asList("orders", "addresses"), deleteExecutor);
     * } finally {
     *     deleteExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *        when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *        joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any property name in
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)}); inside a transaction on the
     *         DAO's data source the deletes run as {@link #deleteJoinEntities(Object, Collection)} does, and outside a transaction each delete task
     *         executes a single DELETE statement and starts no transaction
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if, inside a transaction, acquiring a required database connection outside Spring
     *         (or through an unchecked DAO that translates SQL causes), or beginning or completing the transaction scope,
     *         fails (see {@link #deleteJoinEntities(Object, Collection)})
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, outside a transaction,
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteJoinEntities(Object, Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Object, Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            return 0;
        }

        // WHY: validate property names and join keys BEFORE consulting JoinTasks.transactionState(this)
        // so invalid arguments fail fast with IllegalArgumentException instead of touching dataSource()
        // or transaction state first, and before submitting any task to executor.
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        // In a transaction on the DAO's data source, resolve dataSource() ONCE and pin it across the
        // sequential delete(s) so a dynamically routed dataSource() cannot switch to another database
        // and escape the caller's transaction.
        final JoinTasks.TransactionState txState = JoinTasks.transactionState(this);
        if (txState.inTransaction()) {
            if (distinctPropNames.size() == 1) {
                final String propName = N.firstOrNullIfEmpty(distinctPropNames);
                // WHY: skip pushing a redundant ThreadLocal pin frame when the resolved data source is already pinned.
                if (txState.dao() != null && txState.dataSource() != null && DaoUtil.pinnedDataSource(txState.dao()) != txState.dataSource()) {
                    return DaoUtil.withPinnedDataSource(txState.dao(), txState.dataSource(), () -> deleteJoinEntities(entity, propName));
                }

                return deleteJoinEntities(entity, propName);
            }

            return deleteInTransaction(DaoUtil.getReadOps(this), txState.dataSource(), distinctPropNames, name -> deleteJoinEntities(entity, name));
        }

        return JoinTasks.delete(this, txState, distinctPropNames, executor, name -> deleteJoinEntities(entity, name));
    }

    /**
     * Deletes multiple join entities for a collection of entities by property names.
     * All statements share a transaction when there are multiple parents or multiple distinct properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("accountStatus", "terminated"));
     * // Delete all related data for terminated accounts
     * int deletedCount = userDao.deleteJoinEntities(users, Arrays.asList("orders", "addresses", "paymentMethods"));
     * }</pre>
     *
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *                 {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return 0;
        }

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            // The names are checked also with no entities, as the single-name overload does: an invalid one passed unchecked
            // when there was nothing to delete.
            JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);
            return 0;
        }

        if (distinctPropNames.size() == 1) {
            return deleteJoinEntities(owners, N.firstOrNullIfEmpty(distinctPropNames));
        }

        // Every name is checked before the scope begins: an invalid one failed once the deletes of the names before it had run
        // in the scope, whose failure then marked the caller's transaction rollback-only.
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        // Before the scope begins, as the names are: a null element, or a disallowed null/default join key, was rejected by the
        // first delete inside the scope, whose failure then marked the caller's transaction rollback-only.
        DaoUtil.checkEntitiesNotNullAndGetFirst(owners);
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, owners);

        return deleteInTransaction(distinctPropNames, name -> deleteJoinEntities(owners, name));
    }

    /**
     * Deletes multiple join entities for a collection of entities with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getBulkUsersForDeletion();
     * // Delete join entities in parallel for performance (not transactional outside a transaction)
     * int deletedCount = userDao.deleteJoinEntities(users, Arrays.asList("orders", "addresses"), true);
     * }</pre>
     *
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *                 {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteJoinEntities(Collection, Collection)
     * @deprecated with {@code inParallel} enabled, parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Collection, Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            SQLException, ArithmeticException {
        if (inParallel) {
            return deleteJoinEntities(DaoUtil.snapshotJoinOwners(entities), JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames), executor());
        } else {
            return deleteJoinEntities(entities, joinEntityPropNames);
        }
    }

    /**
     * Deletes multiple join entities for a collection of entities using a custom executor for parallel execution.
     * Note: outside a transaction, the deletes run on the executor's threads, each committing on a connection of its own;
     * inside a transaction on the DAO's data source, they run on the calling thread, in the transaction, as the sequential
     * overload does (stopping at the first failure).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getBulkUsersForDeletion();
     * java.util.concurrent.ExecutorService bulkDeleteExecutor =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     int deletedCount = userDao.deleteJoinEntities(users, Arrays.asList("orders", "addresses"), bulkDeleteExecutor);
     * } finally {
     *     bulkDeleteExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *                 {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *        when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *        joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any property name in
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if, inside a transaction, acquiring a required database connection outside Spring
     *         (or through an unchecked DAO that translates SQL causes), or beginning or completing the transaction scope,
     *         fails (see {@link #deleteJoinEntities(Collection, Collection)})
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, outside a transaction,
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteJoinEntities(Collection, Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Collection, Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            SQLException, ArithmeticException {
        N.checkArgNotNull(executor, cs.executor);

        final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return 0;
        }

        // WHY: validate property names, non-null elements, and join keys BEFORE consulting
        // JoinTasks.transactionState(this) so invalid arguments fail fast without touching dataSource()
        // or transaction state first, and before submitting any task to executor.
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        if (owners.isEmpty()) {
            return 0;
        }

        DaoUtil.checkEntitiesNotNullAndGetFirst(owners);
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, owners);

        // In a transaction on the DAO's data source, resolve dataSource() ONCE and pin it across the
        // sequential delete(s) so a dynamically routed dataSource() cannot switch to another database
        // and escape the caller's transaction.
        final JoinTasks.TransactionState txState = JoinTasks.transactionState(this);
        if (txState.inTransaction()) {
            if (distinctPropNames.size() == 1) {
                final String propName = N.firstOrNullIfEmpty(distinctPropNames);
                // WHY: skip pushing a redundant ThreadLocal pin frame when the resolved data source is already pinned.
                if (txState.dao() != null && txState.dataSource() != null && DaoUtil.pinnedDataSource(txState.dao()) != txState.dataSource()) {
                    return DaoUtil.withPinnedDataSource(txState.dao(), txState.dataSource(), () -> deleteJoinEntities(owners, propName));
                }

                return deleteJoinEntities(owners, propName);
            }

            return deleteInTransaction(DaoUtil.getReadOps(this), txState.dataSource(), distinctPropNames, name -> deleteJoinEntities(owners, name));
        }

        return JoinTasks.delete(this, txState, distinctPropNames, executor, name -> deleteJoinEntities(owners, name));
    }

    /**
     * Deletes all join entities for a single entity.
     * This deletes the rows referenced by every property annotated with {@code @JoinedBy};
     * the in-memory join properties of {@code entity} are left unchanged.
     * Multiple properties share one transaction. A single property needs no additional transaction scope.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete all related data (orders, addresses, reviews, etc.)
     * int deletedCount = userDao.deleteAllJoinEntities(user);
     * }</pre>
     *
     * @param entity the entity for which to delete all join entities
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    @SuppressWarnings("deprecation")
    default int deleteAllJoinEntities(final T entity)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);

        return deleteJoinEntities(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Deletes all join entities for a single entity with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete all join entities in parallel (not transactional outside a transaction)
     * int deletedCount = userDao.deleteAllJoinEntities(user, true);
     * }</pre>
     *
     * @param entity the entity for which to delete all join entities
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteAllJoinEntities(Object)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Object)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final T entity, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
            return deleteAllJoinEntities(entity, executor());
        } else {
            return deleteAllJoinEntities(entity);
        }
    }

    /**
     * Deletes all join entities for a single entity using a custom executor for parallel execution.
     * Note: outside a transaction, the deletes run on the executor's threads, each committing on a connection of its own;
     * inside a transaction on the DAO's data source, they run on the calling thread, in the transaction, as the sequential
     * overload does (stopping at the first failure).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * java.util.concurrent.ExecutorService cleanupExecutor =
     *     java.util.concurrent.Executors.newCachedThreadPool();
     * try {
     *     int deletedCount = userDao.deleteAllJoinEntities(user, cleanupExecutor);
     * } finally {
     *     cleanupExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to delete all join entities
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *        when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *        joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)}); inside a transaction on the
     *         DAO's data source the deletes run as {@link #deleteJoinEntities(Object, Collection)} does, and outside a transaction each delete task
     *         executes a single DELETE statement and starts no transaction
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if, inside a transaction, acquiring a required database connection outside Spring
     *         (or through an unchecked DAO that translates SQL causes), or beginning or completing the transaction scope,
     *         fails (see {@link #deleteJoinEntities(Object, Collection)})
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, outside a transaction,
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteAllJoinEntities(Object)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Object)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final T entity, final Executor executor) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        return deleteJoinEntities(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

    /**
     * Deletes all join entities for a collection of entities.
     * This deletes the rows referenced by every property annotated with {@code @JoinedBy} for each entity;
     * the in-memory join properties of the entities are left unchanged.
     * All statements share a transaction when there are multiple parents or multiple properties.
     * If {@code entities} is {@code null} or empty, this method returns 0 without executing a DELETE statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("markedForDeletion", true));
     * // Delete all related data for users marked for deletion
     * int deletedCount = userDao.deleteAllJoinEntities(users);
     * }</pre>
     *
     * @param entities the collection of entities for which to delete all join entities.
     *                 If {@code null} or empty, this method returns 0 without executing a DELETE statement
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty or the entity class
     *         has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes,
     *         or starting or completing an internally required transaction fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     */
    @SuppressWarnings("deprecation")
    default int deleteAllJoinEntities(final Collection<T> entities)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, ArithmeticException {
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return 0;
        }

        return deleteJoinEntities(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Deletes all join entities for a collection of entities with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getInactiveUsers();
     * // Delete all join entities in parallel for performance (not transactional outside a transaction)
     * int deletedCount = userDao.deleteAllJoinEntities(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to delete all join entities. If {@code null} or empty, 0 is returned
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty or the entity class
     *         has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteAllJoinEntities(Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
            return deleteAllJoinEntities(DaoUtil.snapshotJoinOwners(entities), executor());
        } else {
            return deleteAllJoinEntities(entities);
        }
    }

    /**
     * Deletes all join entities for a collection of entities using a custom executor for parallel execution.
     * Note: outside a transaction, the deletes run on the executor's threads, each committing on a connection of its own;
     * inside a transaction on the DAO's data source, they run on the calling thread, in the transaction, as the sequential
     * overload does (stopping at the first failure).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getAllUsersForPurge();
     * java.util.concurrent.ExecutorService massCleanupExecutor =
     *     java.util.concurrent.Executors.newWorkStealingPool(8);
     * try {
     *     int deletedCount = userDao.deleteAllJoinEntities(users, massCleanupExecutor);
     * } finally {
     *     massCleanupExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to delete all join entities. If {@code null} or empty, 0 is returned
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *        when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *        joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty or the entity class
     *         has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. The exception is also thrown if a delete task fails with {@code InterruptedException}.
     *         This restores the caller's interrupt status only if that task ran on the calling thread, including
     *         through a direct executor. An earlier failure or a task {@code Error} takes precedence and carries
     *         the interruption as a suppressed failure.
     * @throws UncheckedSQLException if, inside a transaction, acquiring a required database connection outside Spring
     *         (or through an unchecked DAO that translates SQL causes), or beginning or completing the transaction scope,
     *         fails (see {@link #deleteJoinEntities(Collection, Collection)})
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, outside a transaction,
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see #deleteAllJoinEntities(Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Collection)} to run the deletes in one transaction.
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final Collection<T> entities, final Executor executor) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(executor, cs.executor);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return 0;
        }

        return deleteJoinEntities(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

    // Callers validate every key before opening this scope. A failed nested scope marks its outer
    // transaction rollback-only, which would be surprising for an input validation error.
    private int deleteInTransaction(final Collection<String> names, final Throwables.ToIntFunction<String, SQLException> delete) throws SQLException {
        final DaoBase<?, ?> daoBase = DaoUtil.getReadOps(this);
        // WHY: honor an active outer DaoUtil.withPinnedDataSource on a custom DaoBase instead of
        // re-querying dataSource(), which could route to a different target or overwrite the outer pin.
        final DataSource pinned = DaoUtil.pinnedDataSource(daoBase);
        final DataSource ds = pinned != null ? pinned : daoBase.dataSource();
        return deleteInTransaction(daoBase, ds, names, delete);
    }

    private int deleteInTransaction(final DaoBase<?, ?> readOps, final DataSource ds, final Collection<String> names,
            final Throwables.ToIntFunction<String, SQLException> delete) throws SQLException {
        if (ds == null) {
            // A DAO without a data source (see DaoUtil.callPinned) has no transaction to open. Fail before any
            // DELETE rather than silently lose the documented all-or-nothing scope (beginTransaction(null)
            // would reject it with an unrelated IllegalArgumentException).
            throw DaoUtil.noDataSourceForTransaction("Deleting the join entities of more than one property");
        }

        final Throwables.Supplier<Integer, SQLException> deleteAll = () -> {
            int deleted = 0;
            for (final String name : names) {
                deleted = Math.addExact(deleted, delete.applyAsInt(name));
            }
            return deleted;
        };

        final SqlTransaction transaction = JdbcUtil.beginTransaction(ds);
        Throwable failure = null;

        try {
            // WHY: pin the transaction's DataSource across all property deletes so a dynamically
            // routed dataSource() cannot switch targets mid-transaction, skipping a redundant frame
            // whenever ds is already pinned on the calling thread.
            final int count = DaoUtil.pinnedDataSource(readOps) == ds ? deleteAll.get() : DaoUtil.withPinnedDataSource(readOps, ds, deleteAll);

            transaction.commit();
            return count;
        } catch (final Throwable e) { //NOSONAR
            failure = e;
            throw e;
        } finally {
            DaoUtil.rollbackIfNotCommitted(transaction, failure);
        }
    }
}
