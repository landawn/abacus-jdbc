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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.util.N;

/**
 * Delete-side view of {@link UncheckedJoinEntityHelper}: the join-entity <i>delete</i> operations
 * ({@code deleteJoinEntities}/{@code deleteAllJoinEntities} families) that throw
 * {@link UncheckedSQLException} instead of the checked
 * {@link SQLException}.
 *
 * <p>Mixed together with {@link UncheckedJoinEntityReadOps} and {@link JoinEntityHelper} it forms
 * the full {@link UncheckedJoinEntityHelper}. It is intentionally omitted from read-only unchecked
 * DAOs so join-entity deletion is unavailable at compile time.</p>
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
 * <p><b>Connection acquisition failures:</b> join entities are deleted through a DAO extending {@link Dao} created for the
 * join entity class on the same data source, or through this DAO if there is none. As described for
 * {@link UncheckedJoinEntityReadOps}, an unchecked DAO translates a Spring connection-acquisition failure caused by
 * an {@link SQLException} into {@link UncheckedSQLException}, but a checked DAO doesn't. Nor is it translated when a
 * sequential operation opens a transaction, which it does to delete the join entities of more than one join property, or
 * of more than one entity, together. When running tasks asynchronously outside an active transaction, the {@link Executor}
 * and {@code inParallel = true} overloads translate SQL-caused Spring connection-acquisition failures regardless of which DAO runs their tasks (non-SQL
 * causes and the sequential calling-thread fallback follow the sequential rules).</p>
 *
 * @param <T> the entity type that this helper manages
 * @param <TD> the self-referencing {@link UncheckedDao} interface type that owns this helper
 * @see JoinEntityDeleteOps
 * @see UncheckedJoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings("RedundantThrows")
sealed interface UncheckedJoinEntityDeleteOps<T, TD extends UncheckedDao<T, TD>> extends JoinEntityDeleteOps<T, TD> permits UncheckedJoinEntityHelper {
    /**
     * Deletes all join entities of the specified type for a single entity.
     * If multiple properties in the entity class are joined to the specified type, all of them are deleted within a single transaction.
     * This deletes the related rows from the database; the in-memory join properties of {@code entity} are left unchanged.
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityClass the class of the join entities to delete
     * @return the total number of deleted records
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null},
     *         or if no join property of the specified type is found in the entity class,
     *         or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.lang.Object,java.lang.Class)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    default int deleteJoinEntities(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entity, joinEntityClass);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes all join entities of the specified type for a collection of entities.
     * If multiple properties in the entity class are joined to the specified type, all of them are deleted within a single transaction.
     * This deletes the related rows from the database; the in-memory join properties of the entities are left unchanged.
     * If {@code entities} is {@code null} or empty, this method returns 0 without executing a DELETE statement.
     *
     * @param entities the collection of entities for which to delete join entities.
     *         If {@code null} or empty, this method returns 0 without executing a DELETE statement
     * @param joinEntityClass the class of the join entities to delete
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *         or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.util.Collection,java.lang.Class)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    default int deleteJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entities, joinEntityClass);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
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
     * @param entity the entity for which to delete join entities. Must not be {@code null}
     * @param joinEntityPropName the property name of the join entities to delete. Must be the exact (case- and
     *         underscore-sensitive) name of a property of the DAO's entity class that is
     *         annotated with {@code @JoinedBy}
     * @return the total number of deleted records. Returns 0 if no matching records were found
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *         or does not exist or is not properly annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException not thrown by the current implementation, which executes a single DELETE statement
     *         and starts no transaction of its own
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws ArithmeticException not thrown by the current implementation, which returns the update count of its single
     *         DELETE statement
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.lang.Object,java.lang.String)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    int deleteJoinEntities(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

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
     * @param entities the collection of entities for which to delete join entities.
     *         If {@code null} or empty, this method returns 0 without executing a DELETE statement
     * @param joinEntityPropName the property name of the join entities to delete. Must be the exact (case- and
     *         underscore-sensitive) name of a property of the DAO's entity class that is
     *         annotated with {@code @JoinedBy}
     * @return the total number of deleted records across all parent entities. Returns 0 if no
     *         matching records were found or if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty,
     *         or does not exist or is not properly annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity opens a transaction scope), the ownership of the Spring connection holder bound to the data source
     *         cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it can be
     *         identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)});
     *         also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null}, so the
     *         shared transaction cannot be opened (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.util.Collection,java.lang.String)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    int deleteJoinEntities(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException;

    /**
     * Deletes multiple join entities for a single entity by property names.
     * Multiple distinct properties share one transaction. Repeated names are processed once.
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *         or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.lang.Object,java.util.Collection)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entity, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes multiple join entities for a single entity with optional parallel execution.
     * Note: when {@code inParallel} is {@code true} outside a transaction, the deletions are dispatched to the default
     * executor and therefore are not executed within a single transaction; inside a transaction on the DAO's data source,
     * they run in it, as with {@code inParallel} {@code false}.
     *
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *         or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.lang.Object,java.util.Collection,boolean)">Example for JoinEntityHelper.deleteJoinEntities</a>
     * @see #deleteJoinEntities(Object, Collection)
     * @deprecated with {@code inParallel} enabled, parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Object, Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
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
     * @param entity the entity for which to delete join entities
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *         when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *         joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any property name in
     *         {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.lang.Object,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.deleteJoinEntities</a>
     * @see #deleteJoinEntities(Object, Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Object, Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor) throws IllegalArgumentException,
            IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entity, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes multiple join entities for a collection of entities by property names.
     * All statements share a transaction when there are multiple parents or multiple distinct properties.
     *
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *         {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *         or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws IllegalStateException if more than one entity or join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one entity or join property opens a transaction scope), the ownership of the Spring connection holder bound to
     *         the data source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction
     *         owning it can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.util.Collection,java.util.Collection)">Example for JoinEntityHelper.deleteJoinEntities</a>
     */
    @Override
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entities, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes multiple join entities for a collection of entities with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
     *
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *         {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if any property name in {@code joinEntityPropNames} is {@code null}, empty, does not exist,
     *         or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key,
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.util.Collection,java.util.Collection,boolean)">Example for JoinEntityHelper.deleteJoinEntities</a>
     * @see #deleteJoinEntities(Collection, Collection)
     * @deprecated with {@code inParallel} enabled, parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Collection, Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            ArithmeticException {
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
     * @param entities the collection of entities for which to delete join entities. If {@code null} or empty, 0 is returned once
     *         {@code joinEntityPropNames} is checked
     * @param joinEntityPropNames the property names of the join entities to delete. If {@code null} or empty, 0 is returned after argument validation
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *         when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *         joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code entities} or {@code joinEntityPropNames} is {@code null} or empty
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any property name in
     *         {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not annotated with {@code @JoinedBy},
     *         or a join being deleted has a disallowed null/default key,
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteJoinEntities(java.util.Collection,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.deleteJoinEntities</a>
     * @see #deleteJoinEntities(Collection, Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteJoinEntities(Collection, Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, IllegalStateException, RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException,
            ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteJoinEntities(entities, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes all join entities for a single entity.
     * This deletes the rows referenced by every property annotated with {@code @JoinedBy};
     * the in-memory join properties of {@code entity} are left unchanged.
     * Multiple properties share one transaction. A single property needs no additional transaction scope.
     *
     * @param entity the entity for which to delete all join entities
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being deleted has a disallowed null/default key
     * @throws IllegalStateException if more than one join property is to be deleted while the DAO's {@code dataSource()} returns
     *         {@code null}, so no transaction can be opened or detected (rejected before any statement runs); or if the call runs inside a
     *         Spring-managed transaction it cannot participate in: no
     *         {@link com.landawn.abacus.jdbc.SpringTransactionTracker} was registered with its transaction manager before that transaction began
     *         (required when more than one join property opens a transaction scope), the ownership of the Spring connection holder bound to the data
     *         source cannot be determined, or that transaction exposes its connection through a handle of its own while no JPA transaction owning it
     *         can be identified (see {@link com.landawn.abacus.jdbc.JdbcUtil#beginTransaction(javax.sql.DataSource)})
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.lang.Object)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     */
    @Override
    default int deleteAllJoinEntities(final T entity) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteAllJoinEntities(entity);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes all join entities for a single entity with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
     *
     * @param entity the entity for which to delete all join entities
     * @param inParallel if {@code true}, join entities will be deleted in parallel
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being deleted has a disallowed null/default key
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.lang.Object,boolean)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     * @see #deleteAllJoinEntities(Object)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Object)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteAllJoinEntities(final T entity, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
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
     * @param entity the entity for which to delete all join entities
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *         when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *         joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if the entity class has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *         or a join being deleted has a disallowed null/default key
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.lang.Object,java.util.concurrent.Executor)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     * @see #deleteAllJoinEntities(Object)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Object)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteAllJoinEntities(final T entity, final Executor executor) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteAllJoinEntities(entity, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes all join entities for a collection of entities.
     * This deletes the rows referenced by every property annotated with {@code @JoinedBy} for each entity;
     * the in-memory join properties of the entities are left unchanged.
     * All statements share a transaction when there are multiple parents or multiple properties.
     * If {@code entities} is {@code null} or empty, this method returns 0 without executing a DELETE statement.
     *
     * @param entities the collection of entities for which to delete all join entities.
     *         If {@code null} or empty, this method returns 0 without executing a DELETE statement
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.util.Collection)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     */
    @Override
    default int deleteAllJoinEntities(final Collection<T> entities)
            throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteAllJoinEntities(entities);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Deletes all join entities for a collection of entities with optional parallel execution.
     * Note: outside a transaction, parallel deletions are not executed within a single transaction; inside a transaction on
     * the DAO's data source, they run in it, as with {@code inParallel} {@code false}.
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.util.Collection,boolean)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     * @see #deleteAllJoinEntities(Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteAllJoinEntities(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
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
     * @param entities the collection of entities for which to delete all join entities. If {@code null} or empty, 0 is returned
     * @param executor the executor to use for parallel deletion; not used inside a transaction on the DAO's data source,
     *         when transaction ownership cannot be determined, or when {@code dataSource()} returns {@code null}, where the
     *         joins are deleted sequentially on the calling thread
     * @return the total number of deleted records, or 0 if {@code entities} is {@code null} or empty or the entity class
     *         has no {@code @JoinedBy} property
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *         or a join being deleted has a disallowed null/default key,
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
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause,
     *         or a required transaction cannot be started or completed
     * @throws ArithmeticException if the total deleted-row count overflows an {@code int}
     * @see <a href="JoinEntityHelper.html#deleteAllJoinEntities(java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.deleteAllJoinEntities</a>
     * @see #deleteAllJoinEntities(Collection)
     * @deprecated parallel deletes outside a transaction commit independently.
     *             Use {@code deleteAllJoinEntities(Collection)} to run the deletes in one transaction.
     */
    @Beta
    @Deprecated
    @Override
    default int deleteAllJoinEntities(final Collection<T> entities, final Executor executor) throws IllegalArgumentException, IllegalStateException,
            RejectedExecutionException, UncheckedInterruptedException, UncheckedSQLException, ArithmeticException {
        try {
            return JoinEntityDeleteOps.super.deleteAllJoinEntities(entities, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }
}
