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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.List;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.N;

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
 * therefore possible unless the application supplies stronger coordination. Inside a transaction on the DAO's data source,
 * they delete as the sequential overloads do, on the calling thread, in the transaction, stopping at the first failure.
 * A join property name listed more than once in a collection is deleted once.</p>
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
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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

            int result = 0;
            final DataSource ds = DaoUtil.getReadOps(this).dataSource();
            final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
            Throwable failure = null;

            try {
                for (final String joinEntityPropName : joinEntityPropNames) {
                    result = Math.addExact(result, deleteJoinEntities(entity, joinEntityPropName));
                }

                tran.commit();
            } catch (final Throwable e) { //NOSONAR
                failure = e;
                throw e;
            } finally {
                DaoUtil.rollbackIfNotCommitted(tran, failure);
            }

            return result;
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
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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

        if (N.isEmpty(entities)) {
            return 0;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() == 1) {
            return deleteJoinEntities(entities, joinEntityPropNames.get(0));
        } else {
            // Before the scope begins, as the names are: a null element, or a disallowed null/default join key, was rejected by
            // the first delete inside the scope, whose failure then marked the caller's transaction rollback-only.
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            DaoUtil.checkAllJoinKeys(this, joinEntityPropNames, entities);

            int result = 0;
            final DataSource ds = DaoUtil.getReadOps(this).dataSource();
            final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
            Throwable failure = null;

            try {
                for (final String joinEntityPropName : joinEntityPropNames) {
                    result = Math.addExact(result, deleteJoinEntities(entities, joinEntityPropName));
                }

                tran.commit();
            } catch (final Throwable e) { //NOSONAR
                failure = e;
                throw e;
            } finally {
                DaoUtil.rollbackIfNotCommitted(tran, failure);
            }

            return result;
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
     * <p>This method efficiently deletes all related entities for multiple parent entities in a batch operation.
     * The implementation typically uses an IN clause to delete all related records in one or more SQL statements,
     * avoiding the N+1 delete problem. For large collections, the deletion may be automatically batched to
     * prevent SQL statement size limits from being exceeded. When more than one entity is given, all of these
     * DELETE statements are executed within a single transaction.</p>
     *
     * <p>Performance characteristics:</p>
     * <ul>
     *   <li>For N parent entities, executes O(1) or O(N / batch size) DELETE statements instead of O(N)</li>
     *   <li>Much more efficient than deleting join entities one parent at a time</li>
     *   <li>The actual number of deleted records may be less than or greater than the number of parent entities</li>
     * </ul>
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
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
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
     * This operation is performed within a transaction when multiple properties are specified.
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
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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

        if (N.isEmpty(joinEntityPropNames)) {
            return 0;
        }

        if (joinEntityPropNames.size() == 1) {
            return deleteJoinEntities(entity, N.firstOrNullIfEmpty(joinEntityPropNames));
        }

        // Every name is checked before the scope begins: an invalid one failed once the deletes of the names before it had run
        // in the scope, whose failure then marked the caller's transaction rollback-only.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        if (distinctPropNames.size() == 1) {
            return deleteJoinEntities(entity, N.firstOrNullIfEmpty(distinctPropNames));
        }

        // Before the scope begins, as the names are: a disallowed null/default join key was rejected only while the first DELETE
        // was bound inside the scope, whose failure then marked the caller's transaction rollback-only.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        int result = 0;
        final DataSource ds = DaoUtil.getReadOps(this).dataSource();
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        Throwable failure = null;

        try {
            for (final String joinEntityPropName : distinctPropNames) {
                result = Math.addExact(result, deleteJoinEntities(entity, joinEntityPropName));
            }

            tran.commit();
        } catch (final Throwable e) { //NOSONAR
            failure = e;
            throw e;
        } finally {
            DaoUtil.rollbackIfNotCommitted(tran, failure);
        }

        return result;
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
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated when {@code inParallel} is {@code true}, outside a transaction the parallel deletes commit one by one, each on
     *             a connection of its own; prefer {@link #deleteJoinEntities(Object, Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
            return deleteJoinEntities(entity, joinEntityPropNames, executor());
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
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source, where the
     *        joins are deleted on the calling thread, in the transaction
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any property name in
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if, inside a transaction, beginning or completing the scope the deletes of several properties
     *         run in fails (see {@link #deleteJoinEntities(Object, Collection)})
     * @throws SQLException if acquiring a database connection, or preparing, binding, or executing a DELETE statement, fails in a
     *         delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteJoinEntities(Object, Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return 0;
        }

        // In a transaction on the DAO's data source, as the sequential overload (which checks every name first): the deletes run
        // one after another on the calling thread, in the transaction, and stop at the first failure (several of them in one
        // nested scope, whose failure marks the transaction rollback-only). WHY: on the executor's threads, each delete ran outside
        // the transaction, on a connection of its own, and committed on its own, whatever the transaction's outcome; a task could
        // also wait on the transaction's locks.
        if (JoinEntityReadOps.isInTransaction(this)) {
            return deleteJoinEntities(entity, joinEntityPropNames);
        }

        // Every name is checked before any task runs: an invalid one failed in its own task, after the tasks of the names before
        // it had run (and committed their deletes).
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (the sequential overload checks them before its scope begins):
        // a disallowed null/default key of one join property was rejected only in that property's task, after the tasks of the
        // other properties had deleted (and committed) their rows.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        final List<ContinuableFuture<Integer>> futures = JoinEntityReadOps.submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.call(() -> deleteJoinEntities(entity, joinEntityPropName), executor));

        return DaoUtil.completeSum(futures);
    }

    /**
     * Deletes multiple join entities for a collection of entities by property names.
     * This operation is performed within a transaction when multiple properties are specified.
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
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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
        if (N.isEmpty(joinEntityPropNames)) {
            return 0;
        }

        if (N.isEmpty(entities)) {
            // The names are checked also with no entities, as the single-name overload does: an invalid one passed unchecked
            // when there was nothing to delete.
            JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);
            return 0;
        }

        if (joinEntityPropNames.size() == 1) {
            return deleteJoinEntities(entities, N.firstOrNullIfEmpty(joinEntityPropNames));
        }

        // Every name is checked before the scope begins: an invalid one failed once the deletes of the names before it had run
        // in the scope, whose failure then marked the caller's transaction rollback-only.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        if (distinctPropNames.size() == 1) {
            return deleteJoinEntities(entities, N.firstOrNullIfEmpty(distinctPropNames));
        }

        // Before the scope begins, as the names are: a null element, or a disallowed null/default join key, was rejected by the
        // first delete inside the scope, whose failure then marked the caller's transaction rollback-only.
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, entities);

        int result = 0;
        final DataSource ds = DaoUtil.getReadOps(this).dataSource();
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);
        Throwable failure = null;

        try {
            for (final String joinEntityPropName : distinctPropNames) {
                result = Math.addExact(result, deleteJoinEntities(entities, joinEntityPropName));
            }

            tran.commit();
        } catch (final Throwable e) { //NOSONAR
            failure = e;
            throw e;
        } finally {
            DaoUtil.rollbackIfNotCommitted(tran, failure);
        }

        return result;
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
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *                                  or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated when {@code inParallel} is {@code true}, outside a transaction the parallel deletes commit one by one, each on
     *             a connection of its own; prefer {@link #deleteJoinEntities(Collection, Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            SQLException, ArithmeticException {
        if (inParallel) {
            return deleteJoinEntities(entities, joinEntityPropNames, executor());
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
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source, where the
     *        joins are deleted on the calling thread, in the transaction
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any property name in
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if, inside a transaction, beginning or completing the scope the deletes of several properties
     *         run in fails (see {@link #deleteJoinEntities(Collection, Collection)})
     * @throws SQLException if acquiring a database connection, starting or completing an internally required transaction, or preparing,
     *         binding, or executing a DELETE statement fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteJoinEntities(Collection, Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            SQLException, ArithmeticException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return 0;
        }

        if (N.isEmpty(entities)) {
            // The names are checked also with no entities, as the single-name overload does: an invalid one passed unchecked
            // when there was nothing to delete.
            JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);
            return 0;
        }

        // In a transaction on the DAO's data source, as the sequential overload (which checks every name first): the deletes run
        // one after another on the calling thread, in the transaction, and stop at the first failure (several of them in one
        // nested scope, whose failure marks the transaction rollback-only). WHY: on the executor's threads, each delete ran outside
        // the transaction, on a connection of its own, and committed on its own, whatever the transaction's outcome; a task could
        // also wait on the transaction's locks.
        if (JoinEntityReadOps.isInTransaction(this)) {
            return deleteJoinEntities(entities, joinEntityPropNames);
        }

        // Every name is checked before any task runs: an invalid one failed in its own task, after the tasks of the names before
        // it had run (and committed their deletes).
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (the sequential overload rejects a null element before any
        // statement runs): each task rejected it on its own, so one task per join property was submitted only to fail, the
        // exception carried the rejections of the other tasks as suppressed duplicates, and an executor refusing a task
        // replaced the documented IllegalArgumentException with its RejectedExecutionException.
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (the sequential overload checks them before its scope begins):
        // a disallowed null/default key of one join property was rejected only in that property's task, after the tasks of the
        // other properties had deleted (and committed) their rows.
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, entities);

        final List<ContinuableFuture<Integer>> futures = JoinEntityReadOps.submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.call(() -> deleteJoinEntities(entities, joinEntityPropName), executor));

        return DaoUtil.completeSum(futures);
    }

    /**
     * Deletes all join entities for a single entity.
     * This deletes the rows referenced by every property annotated with {@code @JoinedBy};
     * the in-memory join properties of {@code entity} are left unchanged.
     * All of these deletions are performed within a single transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Delete all related data (orders, addresses, reviews, etc.)
     * int deletedCount = userDao.deleteAllJoinEntities(user);
     * }</pre>
     *
     * @param entity the entity for which to delete all join entities
     * @return the total number of deleted records
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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
     * @return the total number of deleted records
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteAllJoinEntities(Object)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final T entity, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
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
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source, where the
     *        joins are deleted on the calling thread, in the transaction
     * @return the total number of deleted records
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if, inside a transaction, beginning or completing the scope the deletes of several properties
     *         run in fails (see {@link #deleteJoinEntities(Object, Collection)})
     * @throws SQLException if acquiring a database connection, or preparing, binding, or executing a DELETE statement, fails in a
     *         delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteAllJoinEntities(Object)} for transactional behavior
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
     * All of these deletions are performed within a single transaction.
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
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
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
        if (N.isEmpty(entities)) {
            return 0;
        }

        // Rejected here, before any statement runs (as the Executor overload does before any task): the overload called below
        // checks it again for several join properties, leaves it to the delete of a single one (which has a message of its
        // own), and returns without any check for an entity class without a @JoinedBy property (only a DAO double has one:
        // JdbcUtil.createDao rejects a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        return deleteJoinEntities(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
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
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if {@code inParallel} is {@code false}, or the call runs inside a transaction (where the deletes run
     *         as with {@code inParallel} {@code false}), and acquiring a required database connection, or starting or completing an
     *         internally required transaction, fails; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing, binding, or executing a DELETE statement fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection or starting or completing an internally required transaction fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteAllJoinEntities(Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        if (inParallel) {
            return deleteAllJoinEntities(entities, executor());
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
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source, where the
     *        joins are deleted on the calling thread, in the transaction
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel delete tasks to finish.
     *         The wait is not cut short: the exception is thrown only once every delete task has finished, so the deletes that
     *         succeeded are committed (outside a transaction) and their row count is lost; the thread's interrupt status is
     *         restored. It is also thrown, without the interrupt status being set, when a delete task itself fails with an
     *         {@code InterruptedException} (delete tasks run only outside a transaction). It is not thrown when a task awaited
     *         before the interruption failed, or a task threw an {@code Error}: that failure is thrown instead, with the
     *         interruption suppressed on it (the interrupt status being restored, or not, as above)
     * @throws UncheckedSQLException if, inside a transaction, beginning or completing the scope the deletes of several properties
     *         run in fails (see {@link #deleteJoinEntities(Collection, Collection)})
     * @throws SQLException if acquiring a database connection, starting or completing an internally required transaction, or preparing,
     *         binding, or executing a DELETE statement fails in a delete task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @deprecated outside a transaction, the parallel deletes commit one by one, each on a connection of its own; prefer
     *             {@link #deleteAllJoinEntities(Collection)} for transactional behavior
     */
    @Deprecated
    @Beta
    default int deleteAllJoinEntities(final Collection<T> entities, final Executor executor) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(entities)) {
            return 0;
        }

        // Rejected here, on the calling thread, before any task is submitted. The overload called below checks it again after the
        // names, but not for an entity class without a @JoinedBy property (only a DAO double has one: JdbcUtil.createDao rejects
        // a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        return deleteJoinEntities(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }
}
