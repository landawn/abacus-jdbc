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
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.List;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.u.Optional;

/**
 * Read-side view of {@link UncheckedJoinEntityHelper}: the join-entity <i>load</i> operations
 * (find/list/stream with join loading and the {@code loadJoinEntities}/{@code loadAllJoinEntities}/
 * {@code loadJoinEntitiesIfAbsent} families) that throw {@link UncheckedSQLException}
 * instead of the checked {@link SQLException}.
 *
 * <p>Contains no database-modifying operation, so it can be mixed into read-only unchecked DAOs
 * (see {@link UncheckedReadOnlyJoinEntityHelper}) without exposing any delete capability.</p>
 *
 * <p>A {@code null} or empty source-property selection loads all default source properties. Properties used as source
 * join keys are selected automatically and may therefore be populated even when omitted from a selective read. Streams
 * are caller-owned and must be closed. The overloads taking several property names check all of them, by the rules of
 * the single-name overload, before loading the join of any. The names are checked also with no entities to load (a
 * {@code null} or empty collection): the {@code loadJoinEntities} overloads reject a name that is not a {@code @JoinedBy}
 * property, and the {@code loadJoinEntitiesIfAbsent} overloads, for which no property is then {@code null} on an entity, a
 * {@code null} or empty name or one that names no property of the DAO's entity class. Parallel loaders may partially
 * populate entities before a task fails. Inside a transaction on the DAO's data source, their tasks run on the calling
 * thread, in the transaction (on other threads they would run outside it, each on a connection of its own, and miss its
 * uncommitted writes); outside one, on the executor. A join entity class or a join property name listed more than once in
 * a collection is processed once.</p>
 *
 * <p>The inherited join-enrichment stream overloads keep the parent query's connection open while
 * loading each batch's join entities. Outside a transaction that binds the connection, join
 * queries need additional available connection pool capacity. A single-connection pool cannot serve
 * both queries, and concurrent parent streams can exhaust a larger pool. Limit concurrent streams
 * or reserve capacity for join queries; batching does not release the parent connection. The same
 * requirement applies to the inherited single-class, class-collection and all-join stream overloads.</p>
 *
 * <p>Inside a transaction that binds the parent connection, join queries reuse that connection.
 * The driver must support another statement while the parent result remains open; for example,
 * Connector/J's {@code Integer.MIN_VALUE} streaming mode can reject this. Increasing pool capacity
 * does not resolve this same-connection restriction.</p>
 *
 * <p>Choose driver-supported buffering that permits another active statement, materialize parents
 * and close their cursor before loading joins, or explicitly use paging or a server-side join.
 * The inherited stream methods do not select those alternatives automatically. Close returned streams
 * with try-with-resources.</p>
 *
 * <p><b>Connection acquisition failures:</b> with Spring connection acquisition enabled, Spring reports every failure to
 * obtain a connection as an unchecked runtime exception. Join entities are loaded through a DAO created for the
 * join entity class on the same data source, or through this DAO if there is none. An unchecked DAO translates such an
 * exception caused by an {@link SQLException} into {@link UncheckedSQLException}, leaving an
 * untranslated acquisition failure only for a data source that returns {@code null} or throws an
 * {@code IllegalStateException}; a checked DAO (such as a {@link CrudDao}) lets it through for any acquisition failure.
 * The {@link Executor} overloads translate it like an unchecked DAO, whichever DAO runs their tasks.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO interface type, bounded by {@link UncheckedDaoBase}, that owns this helper
 *
 * @see JoinEntityReadOps
 * @see UncheckedJoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings("resource")
sealed interface UncheckedJoinEntityReadOps<T, TD extends UncheckedDaoBase<T, TD>> extends JoinEntityReadOps<T, TD>
        permits UncheckedJoinEntityDeleteOps, UncheckedCrudJoinEntityReadOps, UncheckedReadOnlyJoinEntityHelper {

    /**
     * Finds the first entity that matches the specified condition and loads the specified type of join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find user and load their orders
     * Optional<User> user = userDao.findFirst(
     *     null,         // select all user properties
     *     Order.class,  // also load orders
     *     Filters.eq("email", "john@example.com")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property of the specified type exists in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Optional<T> result = DaoUtil.getReadOps(this).findFirst(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass), cond);

        if (result.isPresent()) {
            loadJoinEntities(result.get(), joinEntityClass);
        }

        return result;
    }

    /**
     * Finds the first entity that matches the specified condition and loads multiple types of join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find user and load both orders and profile
     * Optional<User> user = userDao.findFirst(
     *     Arrays.asList("id", "name", "email"),
     *     Arrays.asList(Order.class, UserProfile.class),
     *     Filters.eq("status", "ACTIVE")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *                          If {@code null} or empty, no join entities are loaded and the matched entity is returned as-is
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = JoinEntityReadOps.distinctJoinEntityClasses(joinEntityClasses);
        final Optional<T> result = DaoUtil.getReadOps(this).findFirst(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctClasses), cond);

        if (result.isPresent() && N.notEmpty(distinctClasses)) {
            for (final Class<?> joinEntityClass : distinctClasses) {
                loadJoinEntities(result.get(), joinEntityClass);
            }
        }

        return result;
    }

    /**
     * Finds the first entity that matches the specified condition, optionally loading all join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find user and load all related entities
     * Optional<User> user = userDao.findFirst(
     *     null,  // select all properties
     *     true,  // load all join entities
     *     Filters.eq("id", 1)
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Optional<T> result = DaoUtil.getReadOps(this)
                .findFirst(includeAllJoinEntities ? DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames) : sourceSelectPropNames, cond);

        if (includeAllJoinEntities && result.isPresent()) {
            loadAllJoinEntities(result.get());
        }

        return result;
    }

    /**
     * Finds the only entity that matches the specified condition and loads the specified type of join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find unique user by email and load profile
     * Optional<User> user = userDao.findOnlyOne(
     *     null,
     *     UserProfile.class,
     *     Filters.eq("email", "unique@example.com")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property of the specified type exists in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Optional<T> result = DaoUtil.getReadOps(this).findOnlyOne(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass), cond);

        if (result.isPresent()) {
            loadJoinEntities(result.get(), joinEntityClass);
        }

        return result;
    }

    /**
     * Finds the only entity that matches the specified condition and loads multiple types of join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = userDao.findOnlyOne(
     *     Arrays.asList("id", "name"),
     *     Arrays.asList(Order.class, UserProfile.class, Address.class),
     *     Filters.eq("username", "john_doe")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *                          If {@code null} or empty, no join entities are loaded and the matched entity is returned as-is
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = JoinEntityReadOps.distinctJoinEntityClasses(joinEntityClasses);
        final Optional<T> result = DaoUtil.getReadOps(this).findOnlyOne(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctClasses), cond);

        if (result.isPresent() && N.notEmpty(distinctClasses)) {
            for (final Class<?> joinEntityClass : distinctClasses) {
                loadJoinEntities(result.get(), joinEntityClass);
            }
        }

        return result;
    }

    /**
     * Finds the only entity that matches the specified condition, optionally loading all join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = userDao.findOnlyOne(
     *     Arrays.asList("id", "name", "email"),
     *     true,  // load all join entities
     *     Filters.eq("accountNumber", "ACC-12345")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Optional<T> result = DaoUtil.getReadOps(this)
                .findOnlyOne(includeAllJoinEntities ? DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames) : sourceSelectPropNames, cond);

        if (includeAllJoinEntities && result.isPresent()) {
            loadAllJoinEntities(result.get());
        }

        return result;
    }

    /**
     * Retrieves a list of entities that match the specified condition and loads the specified type of join entities for each.
     * For result sets larger than {@link JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get all active users with their orders loaded
     * List<User> users = userDao.list(
     *     null,         // select all user properties
     *     Order.class,  // load orders for each user
     *     Filters.eq("status", "ACTIVE")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return a list of entities matching the condition with the specified join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property of the specified type exists in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final List<T> result = DaoUtil.getReadOps(this).list(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass), cond);

        if (N.notEmpty(result)) {
            if (result.size() <= JdbcUtil.DEFAULT_BATCH_SIZE) {
                loadJoinEntities(result, joinEntityClass);
            } else {
                N.runByBatch(result, JdbcUtil.DEFAULT_BATCH_SIZE, batchEntities -> loadJoinEntities(batchEntities, joinEntityClass));
            }
        }

        return result;
    }

    /**
     * Retrieves a list of entities that match the specified condition and loads multiple types of join entities for each.
     * For result sets larger than {@link JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get users with orders, profiles, and addresses loaded
     * List<User> users = userDao.list(
     *     Arrays.asList("id", "name", "email"),
     *     Arrays.asList(Order.class, UserProfile.class, Address.class),
     *     Filters.in("department", Arrays.asList("IT", "Sales"))
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *                          If {@code null} or empty, no join entities are loaded and the matched entities are returned as-is
     * @param cond the condition to match
     * @return a list of entities matching the condition with the specified join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = JoinEntityReadOps.distinctJoinEntityClasses(joinEntityClasses);
        final List<T> result = DaoUtil.getReadOps(this).list(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctClasses), cond);

        if (N.notEmpty(result) && N.notEmpty(distinctClasses)) {
            if (result.size() <= JdbcUtil.DEFAULT_BATCH_SIZE) {
                for (final Class<?> joinEntityClass : distinctClasses) {
                    loadJoinEntities(result, joinEntityClass);
                }
            } else {
                N.runByBatch(result, JdbcUtil.DEFAULT_BATCH_SIZE, batchEntities -> {
                    for (final Class<?> joinEntityClass : distinctClasses) {
                        loadJoinEntities(batchEntities, joinEntityClass);
                    }
                });
            }
        }

        return result;
    }

    /**
     * Retrieves a list of entities that match the specified condition, optionally loading all join entities.
     * For result sets larger than {@link JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get all premium users with all relationships loaded
     * List<User> users = userDao.list(
     *     null,
     *     true,  // load all join entities
     *     Filters.eq("accountType", "PREMIUM")
     * );
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return a list of entities matching the condition with join entities loaded as specified
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or preparing or executing the SELECT statement, binding its parameters, or reading
     *         its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final List<T> result = DaoUtil.getReadOps(this)
                .list(includeAllJoinEntities ? DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames) : sourceSelectPropNames, cond);

        if (includeAllJoinEntities && N.notEmpty(result)) {
            if (result.size() <= JdbcUtil.DEFAULT_BATCH_SIZE) {
                loadAllJoinEntities(result);
            } else {
                N.runByBatch(result, JdbcUtil.DEFAULT_BATCH_SIZE, this::loadAllJoinEntities);
            }
        }

        return result;
    }

    /**
     * Loads join entities of the specified type for a single entity.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load all orders for this user
     * userDao.loadJoinEntities(user, Order.class);
     * // Now user.getOrders() will contain the loaded orders
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntities(entity, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a single entity with specific property selection.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load orders but only fetch id, orderDate, and total
     * userDao.loadJoinEntities(
     *     user,
     *     Order.class,
     *     Arrays.asList("id", "orderDate", "total")
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadJoinEntities(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        // Up front, as the other arguments (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        for (final String joinEntityPropName : joinEntityPropNames) {
            loadJoinEntities(entity, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads join entities of the specified type for a collection of entities.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("status", "ACTIVE"));
     * // Load orders for all users in batch
     * userDao.loadJoinEntities(users, Order.class);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns immediately
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntities(entities, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a collection of entities with specific property selection.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     * The loaded join entities are populated in place on each entity in the collection.
     * If {@code entities} is {@code null} or empty, this method returns without performing any query, once
     * {@code joinEntityClass} and {@code joinSelectPropNames} are checked.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.gt("createdDate", lastMonth));
     * // Load minimal order info for all users
     * userDao.loadJoinEntities(
     *     users,
     *     Order.class,
     *     Arrays.asList("id", "total", "status")
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns after
     *                 checking {@code joinEntityClass} and {@code joinSelectPropNames}
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        // Before the empty return: a null/blank select name was rejected only when a join query was built, so it passed
        // unnoticed with no entities (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        if (N.isEmpty(entities)) {
            return;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        for (final String joinEntityPropName : joinEntityPropNames) {
            loadJoinEntities(entities, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads join entities for a single entity by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Specifically load the "orders" property
     * userDao.loadJoinEntities(user, "orders");
     * // Load the "profile" property
     * userDao.loadJoinEntities(user, "profile");
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code joinEntityPropName} is {@code null} or empty, or if the
     *                                  {@code joinEntityPropName} does not exist or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntities(entity, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a single entity by property name with specific property selection.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     * This is an abstract method whose implementation is provided by the generated DAO.
     *
     * <p>This method is the core implementation for loading join entities. It queries the database
     * for related entities based on the join relationship defined in the {@code @JoinedBy} annotation
     * and populates the specified property in the entity. Unlike the checked version in
     * {@link JoinEntityReadOps}, this method throws {@link UncheckedSQLException} instead of
     * {@link SQLException}.</p>
     *
     * <p>The implementation handles collection, map, and scalar properties. Every invocation replaces
     * the current property value: no match is represented by an empty collection or map, or by
     * {@code null} for a scalar property. A map-valued join supports at most one matching row and
     * stores it under the source entity's join key.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load orders property with only specific fields
     * userDao.loadJoinEntities(
     *     user,
     *     "orders",
     *     Arrays.asList("id", "orderDate", "total", "status")
     * );
     *
     * // Use in functional context without try-catch
     * Optional.ofNullable(userDao.getOrNull(userId))
     *     .ifPresent(u -> userDao.loadJoinEntities(u, "addresses", null));
     * }</pre>
     *
     * @param entity the entity for which to load join entities. Must not be {@code null}
     * @param joinEntityPropName the property name of the join entities to load. Must be the exact (case- and
     *                           underscore-sensitive) name of a property of the DAO's entity class that is
     *                           annotated with {@code @JoinedBy}
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically.
     *                       This parameter is useful for performance optimization when only
     *                       specific fields are needed
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code joinEntityPropName} is {@code null} or empty, or if the
     *                                  {@code joinEntityPropName} does not exist or is not properly annotated with {@code @JoinedBy},
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    void loadJoinEntities(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Loads join entities for a collection of entities by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("department", "Sales"));
     * // Load orders for all users
     * userDao.loadJoinEntities(users, "orders");
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropName}
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty, or if the {@code joinEntityPropName} does not exist or is not
     *                                  properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntities(entities, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a collection of entities by property name with specific property selection.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     * This is an abstract method whose implementation is provided by the generated DAO.
     *
     * <p>This method is the core batch implementation for loading join entities. It efficiently loads
     * related entities for multiple parent entities in a single operation, avoiding the N+1 query problem.
     * The implementation typically uses an IN clause to fetch all related entities in one query, then
     * distributes them to the appropriate parent entities based on the foreign key relationship.
     * Existing property values are replaced; parents without a matching row receive an empty collection
     * or map, or {@code null} for a scalar property.</p>
     *
     * <p>Unlike the checked version in {@link JoinEntityReadOps}, this method throws {@link UncheckedSQLException}
     * instead of {@link SQLException}, making it suitable for use in functional programming contexts
     * such as Stream operations and lambda expressions without requiring explicit exception handling.</p>
     *
     * <p>Performance characteristics:</p>
     * <ul>
     *   <li>For N parent entities, this method executes one query per batch (batched by {@link JdbcUtil#DEFAULT_BATCH_SIZE}) instead of O(N) queries</li>
     *   <li>Large collections may be automatically batched to prevent excessive memory usage</li>
     *   <li>Selecting fewer properties via {@code joinSelectPropNames} can significantly improve performance</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.batchGet(userIds);
     * // Load address property with selected fields for all users in a single batched query
     * userDao.loadJoinEntities(
     *     users,
     *     "addresses",
     *     Arrays.asList("street", "city", "country", "isPrimary")
     * );
     *
     * // Load orders for all users without try-catch (UncheckedSQLException is unchecked)
     * userDao.loadJoinEntities(users, "orders", null);
     * List<User> usersWithManyOrders = users.stream()
     *     .filter(u -> u.getOrders().size() > 5)
     *     .toList();
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropName} and {@code joinSelectPropNames}
     * @param joinEntityPropName the property name of the join entities to load. Must be the exact (case- and
     *                           underscore-sensitive) name of a property of the DAO's entity class that is
     *                           annotated with {@code @JoinedBy}
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically.
     *                       Specifying only needed properties can significantly improve query
     *                       performance and reduce memory usage
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty, or if the {@code joinEntityPropName} does not exist or is not
     *                                  properly annotated with {@code @JoinedBy},
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    void loadJoinEntities(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Loads multiple join entities for a single entity by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load specific join properties
     * userDao.loadJoinEntities(
     *     user,
     *     Arrays.asList("orders", "profile", "addresses")
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first: an invalid one failed once the joins of the names before it had been loaded.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        for (final String joinEntityPropName : JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames)) {
            loadJoinEntities(entity, joinEntityPropName);
        }
    }

    /**
     * Loads multiple join entities for a single entity with optional parallel execution.
     * When parallel execution is enabled, join entities are loaded concurrently for better performance.
     * Inside a transaction on the DAO's data source, the loads run on the calling thread, in the transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load multiple properties in parallel
     * userDao.loadJoinEntities(
     *     user,
     *     Arrays.asList("orders", "reviews", "wishlist"),
     *     true  // load in parallel
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadJoinEntities(entity, joinEntityPropNames, executor());
        } else {
            loadJoinEntities(entity, joinEntityPropNames);
        }
    }

    /**
     * Loads multiple join entities for a single entity using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * java.util.concurrent.ExecutorService customExecutor =
     *     java.util.concurrent.Executors.newFixedThreadPool(4);
     * try {
     *     userDao.loadJoinEntities(
     *         user,
     *         Arrays.asList("orders", "reviews", "addresses", "payments"),
     *         customExecutor
     *     );
     * } finally {
     *     customExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any of the {@code joinEntityPropNames}
     *                                  is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @Beta
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked before any task runs: an invalid one failed in its own task, after the tasks of the names before
        // it had run (and filled in their joins).
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = JoinEntityReadOps.submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntities(entity, joinEntityPropName), taskExecutor));

        DaoUtil.uncheckedComplete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads multiple join entities for a collection of entities by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("status", "ACTIVE"));
     * // Load multiple properties for all users
     * userDao.loadJoinEntities(
     *     users,
     *     Arrays.asList("orders", "addresses")
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first: an invalid one failed once the joins of the names before it had been loaded. Also with
        // no entities, as the single-name overload does: an invalid name passed unchecked when there was nothing to load.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        if (N.isEmpty(entities)) {
            return;
        }

        for (final String joinEntityPropName : JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames)) {
            loadJoinEntities(entities, joinEntityPropName);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source, the loads run on the calling thread, in the transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.batchGet(userIds);
     * // Load multiple properties in parallel for better performance
     * userDao.loadJoinEntities(
     *     users,
     *     Arrays.asList("orders", "reviews", "addresses"),
     *     true  // load in parallel
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadJoinEntities(entities, joinEntityPropNames, executor());
        } else {
            loadJoinEntities(entities, joinEntityPropNames);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading multiple join entity types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.isNotNull("premiumAccount"));
     * java.util.concurrent.ExecutorService batchExecutor =
     *     java.util.concurrent.Executors.newCachedThreadPool();
     * try {
     *     userDao.loadJoinEntities(
     *         users,
     *         Arrays.asList("orders", "subscriptions", "invoices"),
     *         batchExecutor
     *     );
     * } finally {
     *     batchExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any of the
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @Beta
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked before any task runs: an invalid one failed in its own task, after the tasks of the names before
        // it had run (and filled in their joins). Also with no entities, as the single-name overload does.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        if (N.isEmpty(entities)) {
            return;
        }

        // WHY on the calling thread, before any task is submitted (the sequential overload rejects a null element before any
        // statement runs): each task rejected it on its own, so one task per join property was submitted only to fail, the
        // exception carried the rejections of the other tasks as suppressed duplicates, and an executor refusing a task
        // replaced the documented IllegalArgumentException with its RejectedExecutionException.
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        final Collection<String> distinctPropNames = JoinEntityReadOps.distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, entities);

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = JoinEntityReadOps.submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntities(entities, joinEntityPropName), taskExecutor));

        DaoUtil.uncheckedComplete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads all join entities for a single entity.
     * This method loads all properties annotated with {@code @JoinedBy} in the entity class, populating them in place.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load all related entities (orders, profile, addresses, etc.)
     * userDao.loadAllJoinEntities(user);
     * }</pre>
     *
     * @param entity the entity for which to load all join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadAllJoinEntities(final T entity) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        loadJoinEntities(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a single entity with optional parallel execution.
     * When parallel execution is enabled, all join entities are loaded concurrently for better performance.
     * Inside a transaction on the DAO's data source, the loads run on the calling thread, in the transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * // Load all join entities in parallel for better performance
     * userDao.loadAllJoinEntities(user, true);
     * }</pre>
     *
     * @param entity the entity for which to load all join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntities(final T entity, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntities(entity, executor());
        } else {
            loadAllJoinEntities(entity);
        }
    }

    /**
     * Loads all join entities for a single entity using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading all join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(userId).orElseThrow();
     * java.util.concurrent.ExecutorService customPool =
     *     new java.util.concurrent.ForkJoinPool(8);
     * try {
     *     // Load all join entities with custom thread pool
     *     userDao.loadAllJoinEntities(user, customPool);
     * } finally {
     *     customPool.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to load all join entities
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntities(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        loadJoinEntities(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

    /**
     * Loads all join entities for a collection of entities.
     * This method loads all properties annotated with {@code @JoinedBy} in the entity class for each entity,
     * populating them in place. If {@code entities} is {@code null} or empty, this method returns immediately.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("accountType", "PREMIUM"));
     * // Load all relationships for all users
     * userDao.loadAllJoinEntities(users);
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadAllJoinEntities(final Collection<T> entities) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            return;
        }

        // Rejected here, before any statement runs (as the Executor overload does before any task): the per-property loads below
        // reject a null element with a message of their own, and nothing would for an entity class without a @JoinedBy property
        // (only a DAO double has one: JdbcUtil.createDao rejects a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        loadJoinEntities(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source, the loads run on the calling thread, in the transaction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.batchGet(userIds);
     * // Load all join entities in parallel for better performance
     * userDao.loadAllJoinEntities(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntities(final Collection<T> entities, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntities(entities, executor());
        } else {
            loadAllJoinEntities(entities);
        }
    }

    /**
     * Loads all join entities for a collection of entities using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading all join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.isNotNull("vipStatus"));
     * java.util.concurrent.ExecutorService loadingPool =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     // Load all relationships with custom executor
     *     userDao.loadAllJoinEntities(users, loadingPool);
     * } finally {
     *     loadingPool.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntities(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(entities)) {
            return;
        }

        // Rejected here, on the calling thread, before any task is submitted. The overload called below checks it again after the
        // names, but not for an entity class without a @JoinedBy property (only a DAO double has one: JdbcUtil.createDao rejects
        // a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        loadJoinEntities(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

    /**
     * Loads join entities of the specified type for a single entity only if the corresponding join properties are currently {@code null}.
     * If multiple properties in the entity class are joined to the specified type, only those whose value is {@code null} are loaded.
     * This method is useful for lazy loading scenarios.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * // Only load orders if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(user, Order.class);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entity, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a single entity only if the corresponding join properties are currently {@code null},
     * with specific property selection.
     * If multiple properties in the entity class are joined to the specified type, only those whose value is {@code null} are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartiallyLoadedUser();
     * // Load profile with specific fields if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(
     *     user,
     *     UserProfile.class,
     *     Arrays.asList("bio", "avatarUrl", "preferences")
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        // Up front, as the other arguments (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        for (final String joinEntityPropName : joinEntityPropNames) {
            loadJoinEntitiesIfAbsent(entity, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads join entities of the specified type for a collection of entities only if the corresponding join properties are currently {@code null}.
     * For each join property in the entity class joined to the specified type, only entities whose value for that property is {@code null}
     * will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * // Only load orders for users that don't have them loaded
     * userDao.loadJoinEntitiesIfAbsent(users, Order.class);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns immediately
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entities, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a collection of entities only if the corresponding join properties are currently {@code null},
     * with specific property selection.
     * For each join property in the entity class joined to the specified type, only entities whose value for that property is {@code null}
     * will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getPartiallyCachedUsers();
     * // Load minimal address info only for users without addresses
     * userDao.loadJoinEntitiesIfAbsent(
     *     users,
     *     Address.class,
     *     Arrays.asList("city", "country")
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns after
     *                 checking {@code joinEntityClass} and {@code joinSelectPropNames}
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        // Before the empty return: a null/blank select name was rejected only when a join query was built, so it passed
        // unnoticed with no entities (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        if (N.isEmpty(entities)) {
            return;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        for (final String joinEntityPropName : joinEntityPropNames) {
            loadJoinEntitiesIfAbsent(entities, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads join entities for a single entity by property name only if the property is currently {@code null}.
     * This method is useful for lazy loading specific join properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * // Only load profile if user.getProfile() is null
     * userDao.loadJoinEntitiesIfAbsent(user, "profile");
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null}
     *                                  and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entity, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a single entity by property name only if the property is currently {@code null},
     * with specific property selection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * // Load addresses with specific fields if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(
     *     user,
     *     "addresses",
     *     Arrays.asList("street", "city", "postalCode")
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null}
     *                                  and is not annotated with {@code @JoinedBy},
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

        final Class<?> cls = JoinEntityReadOps.resolveEntityClass(this, entity);
        final PropInfo propInfo = JoinEntityReadOps.checkCanonicalPropInfo(cls, joinEntityPropName);
        // Also when the property is already set: a null/blank select name was rejected only when the join was loaded (see
        // DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        if (propInfo.getPropValue(entity) == null) {
            loadJoinEntities(entity, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads join entities for a collection of entities by property name only if the property is currently {@code null}.
     * Only entities with {@code null} values for the specified property will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getMixedUsers();
     * // Only load orders for users that don't have them
     * userDao.loadJoinEntitiesIfAbsent(users, "orders");
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after validating {@code joinEntityPropName}
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entities} contains {@code null},
     *                                  if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or that property is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entities, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a collection of entities by property name only if the property is currently {@code null},
     * with specific property selection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * // Load payment methods with minimal info for users without them
     * userDao.loadJoinEntitiesIfAbsent(
     *     users,
     *     "paymentMethods",
     *     Arrays.asList("type", "lastFourDigits", "expiryDate")
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after validating {@code joinEntityPropName} and {@code joinSelectPropNames}
     * @param joinEntityPropName the property name of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *                       If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *                       required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entities} contains {@code null},
     *                                  if {@code joinEntityPropName} is {@code null} or empty,
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or that property is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *                                  also when no join entities are to be loaded),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);
            // The name must still name a property of the entity class: with no entities, a misspelled name passed unchecked.
            JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entities, Collections.singletonList(joinEntityPropName));
            // As for non-empty entities below (see DaoUtil.checkJoinSelectPropNames).
            DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);
            return;
        }

        // Reject all null elements before metadata lookup or property getters can run.
        final T first = JoinEntityReadOps.checkEntitiesNotNullAndGetFirst(entities);
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

        final Class<?> cls = JoinEntityReadOps.resolveEntityClass(this, first);
        final PropInfo propInfo = JoinEntityReadOps.checkCanonicalPropInfo(cls, joinEntityPropName);
        // Also when the property is set on every entity: a null/blank select name was rejected only when a join was loaded
        // (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);

        List<T> newEntities = null;

        for (final T entity : entities) {
            if (propInfo.getPropValue(entity) == null) {
                if (newEntities == null) {
                    newEntities = new ArrayList<>();
                }

                newEntities.add(entity);
            }
        }

        if (newEntities != null) {
            loadJoinEntities(newEntities, joinEntityPropName, joinSelectPropNames);
        }
    }

    /**
     * Loads multiple join entities for a single entity by property names only if they are currently {@code null}.
     * Only properties with {@code null} values will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartialUser();
     * // Load multiple properties if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(
     *     user,
     *     Arrays.asList("orders", "profile", "preferences")
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first (see checkJoinEntityPropNamesIfAbsent): an invalid one failed once the joins of the names
        // before it had been loaded.
        for (final String joinEntityPropName : JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entity, joinEntityPropNames)) {
            loadJoinEntitiesIfAbsent(entity, joinEntityPropName);
        }
    }

    /**
     * Loads multiple join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * // Load missing properties in parallel
     * userDao.loadJoinEntitiesIfAbsent(
     *     user,
     *     Arrays.asList("orders", "reviews", "wishlist"),
     *     true  // parallel loading
     * );
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadJoinEntitiesIfAbsent(entity, joinEntityPropNames, executor());
        } else {
            loadJoinEntitiesIfAbsent(entity, joinEntityPropNames);
        }
    }

    /**
     * Loads multiple join entities for a single entity only if they are currently {@code null},
     * using a custom executor for parallel execution.
     * Every property name is checked before any task is submitted (to be non-empty, to be the exact name of a property of the
     * DAO's entity class, and, if the property is currently {@code null}, to be annotated with {@code @JoinedBy}), so an invalid
     * name fails without starting any load.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * java.util.concurrent.ExecutorService lazyLoader =
     *     java.util.concurrent.Executors.newCachedThreadPool();
     * try {
     *     userDao.loadJoinEntitiesIfAbsent(
     *         user,
     *         Arrays.asList("heavyData1", "heavyData2", "heavyData3"),
     *         lazyLoader
     *     );
     * } finally {
     *     lazyLoader.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any of the
     *                                  {@code joinEntityPropNames} is {@code null} or empty or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Validate every name before dispatching any task. Rejecting a bad name part-way through the (lazy) dispatch would
        // throw while the tasks already submitted keep running un-awaited and may still write the entity after the caller
        // has seen the failure.
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entity, joinEntityPropNames);

        if (absentJoinEntityPropNames.isEmpty()) {
            return;
        }

        // On the calling thread inside a transaction, as the other parallel overloads: on the executor's threads the loads ran
        // outside it, each on a connection of its own, and missed its uncommitted writes.
        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = JoinEntityReadOps.submitJoinTasks(absentJoinEntityPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntitiesIfAbsent(entity, joinEntityPropName), taskExecutor));

        DaoUtil.uncheckedComplete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads multiple join entities for a collection of entities by property names only if they are currently {@code null}.
     * Only properties with {@code null} values will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getMixedCacheUsers();
     * // Load missing properties for all users
     * userDao.loadJoinEntitiesIfAbsent(
     *     users,
     *     Arrays.asList("orders", "addresses")
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null} or empty
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first (see checkJoinEntityPropNamesIfAbsent), also with no entities: an invalid one failed once
        // the joins of the names before it had been loaded, or passed unchecked when there was nothing to load.
        for (final String joinEntityPropName : JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entities, joinEntityPropNames)) {
            loadJoinEntitiesIfAbsent(entities, joinEntityPropName);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getLargeUserList();
     * // Efficiently load missing data in parallel
     * userDao.loadJoinEntitiesIfAbsent(
     *     users,
     *     Arrays.asList("orders", "subscriptions", "activities"),
     *     true
     * );
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null} or empty
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadJoinEntitiesIfAbsent(entities, joinEntityPropNames, executor());
        } else {
            loadJoinEntitiesIfAbsent(entities, joinEntityPropNames);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getThousandsOfUsers();
     * java.util.concurrent.ExecutorService fjPool =
     *     new java.util.concurrent.ForkJoinPool(16);
     * try {
     *     userDao.loadJoinEntitiesIfAbsent(
     *         users,
     *         Arrays.asList("transactions", "analytics", "recommendations"),
     *         fjPool
     *     );
     * } finally {
     *     fjPool.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any of the
     *                                  {@code joinEntityPropNames} is {@code null} or empty or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Checked before any task runs, also with no entities, as the sequential overload does (see JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent).
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entities, joinEntityPropNames);

        if (absentJoinEntityPropNames.isEmpty()) {
            return;
        }

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = JoinEntityReadOps.submitJoinTasks(absentJoinEntityPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntitiesIfAbsent(entities, joinEntityPropName), taskExecutor));

        DaoUtil.uncheckedComplete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null}.
     * This method checks all properties annotated with {@code @JoinedBy} and loads only those that are {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * // Load all missing relationships
     * userDao.loadAllJoinEntitiesIfAbsent(user);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        loadJoinEntitiesIfAbsent(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartialUser();
     * // Load all missing relationships in parallel
     * userDao.loadAllJoinEntitiesIfAbsent(user, true);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntitiesIfAbsent(entity, executor());
        } else {
            loadAllJoinEntitiesIfAbsent(entity);
        }
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * java.util.concurrent.ScheduledExecutorService scheduler =
     *     java.util.concurrent.Executors.newScheduledThreadPool(4);
     * try {
     *     userDao.loadAllJoinEntitiesIfAbsent(user, scheduler);
     * } finally {
     *     scheduler.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        loadJoinEntitiesIfAbsent(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null}.
     * This method checks all properties annotated with {@code @JoinedBy} and loads only those that are {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * // Load all missing relationships for all users
     * userDao.loadAllJoinEntitiesIfAbsent(users);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            return;
        }

        // Rejected here, before any statement runs or property is read. The overload called below checks it again with the
        // names, but not for an entity class without a @JoinedBy property (only a DAO double has one: JdbcUtil.createDao rejects
        // a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        loadJoinEntitiesIfAbsent(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getPartiallyLoadedUsers();
     * // Load all missing relationships in parallel
     * userDao.loadAllJoinEntitiesIfAbsent(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntitiesIfAbsent(entities, executor());
        } else {
            loadAllJoinEntitiesIfAbsent(entities);
        }
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getLargeUserCollection();
     * java.util.concurrent.ExecutorService batchLoader =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     userDao.loadAllJoinEntitiesIfAbsent(users, batchLoader);
     * } finally {
     *     batchLoader.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if acquiring a connection fails with a translated SQL cause (untranslated Spring failures
     *         propagate as {@code CannotGetJdbcConnectionException}, as described in {@link UncheckedJoinEntityReadOps}), or selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown when a join task itself fails with an
     *         {@code InterruptedException}, with the interrupt status set only inside a transaction on the DAO's data source,
     *         where the tasks run on the calling thread. It is not thrown when a task awaited before the interruption failed,
     *         or a task threw an {@code Error}: that failure is thrown instead, with the interruption suppressed on it (the
     *         interrupt status being restored, or set, as above)
     */
    @SuppressWarnings("deprecation")
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(entities)) {
            return;
        }

        // Rejected here, on the calling thread, before any task is submitted. The overload called below checks it again with the
        // names, but not for an entity class without a @JoinedBy property (only a DAO double has one: JdbcUtil.createDao rejects
        // a join-helper DAO whose entity has no join property).
        DaoUtil.checkEntitiesNotNullAndGetFirst(entities);

        loadJoinEntitiesIfAbsent(entities, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
    }

}
