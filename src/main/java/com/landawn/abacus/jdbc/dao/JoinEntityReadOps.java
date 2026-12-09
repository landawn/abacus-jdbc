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
import java.util.LinkedHashSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.List;
import java.util.Set;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Optional;

/**
 * Read-side view of {@link JoinEntityHelper}: declares the join-entity <i>load</i> operations
 * ({@code findFirst}/{@code findOnlyOne}/{@code list}/{@code stream} with join loading, and the
 * {@code loadJoinEntities}/{@code loadAllJoinEntities}/{@code loadJoinEntitiesIfAbsent} families)
 * together with the internal accessor methods (inherited from {@link JoinEntityBase}) they rely on.
 *
 * <p>This interface contains no operation that modifies the database, so it can be mixed into
 * read-only DAOs (see {@link ReadOnlyJoinEntityHelper}) without exposing any delete capability.</p>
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
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO interface type, bounded by {@link DaoBase}, that owns this helper
 *
 * @see JoinEntityHelper
 * @see JoinEntityDeleteOps
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface JoinEntityReadOps<T, TD extends DaoBase<T, TD>> extends JoinEntityBase<T, TD>
        permits CrudJoinEntityReadOps, UncheckedJoinEntityReadOps, JoinEntityHelper, ReadOnlyJoinEntityHelper {
    /**
     * Finds the first entity that matches the specified condition and loads the specified type of join entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find first user with their orders loaded
     * Optional<User> user = userDao.findFirst(Arrays.asList("id", "name"), Order.class, Filters.eq("email", "john@example.com"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * // Find first user with both orders and addresses loaded
     * Optional<User> user = userDao.findFirst(null, Arrays.asList(Order.class, Address.class), Filters.eq("id", 1L));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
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
     * // Find first user with all join entities loaded
     * Optional<User> user = userDao.findFirst(null, true, Filters.eq("status", "active"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * // Find the only user with specific email and load their orders
     * Optional<User> user = userDao.findOnlyOne(null, Order.class, Filters.eq("email", "unique@example.com"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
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
     * // Find the only user with specific ID and load multiple join entities
     * Optional<User> user = userDao.findOnlyOne(null, Arrays.asList(Order.class, Address.class), Filters.eq("id", 1L));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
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
     * // Find the only active user and load all their join entities
     * Optional<User> user = userDao.findOnlyOne(Arrays.asList("id", "name", "email"), true, Filters.eq("status", "active"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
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
     * List<User> users = userDao.list(null, Order.class, Filters.eq("status", "active"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> list(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * // Get all users with both orders and addresses loaded
     * List<User> users = userDao.list(null, Arrays.asList(Order.class, Address.class), Filters.gt("createdDate", lastWeek));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> list(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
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
     * // Get all premium users with all their related data loaded
     * List<User> users = userDao.list(Arrays.asList("id", "name", "email"), true, Filters.eq("membershipType", "premium"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> list(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * Streams entities that match the specified condition and loads the specified type of join entities for each.
     * The stream processes entities in batches of {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage.
     * Join entities are populated in place on the streamed entities. Any {@link SQLException} thrown while loading
     * join entities during stream consumption is wrapped as an {@link UncheckedSQLException}; if no join property of
     * the specified type is found, an {@link IllegalArgumentException} is thrown during stream consumption.
     * This is a beta API and may change in a future release.
     *
     * <p>The parent query keeps its connection open while each batch's join queries run. Outside a
     * transaction that binds the connection, those queries need additional available connection
     * pool capacity. A single-connection pool cannot serve both queries; concurrent parent streams can
     * exhaust a larger pool in the same way. Limit concurrent streams or reserve capacity for join
     * queries. Batching does not release the parent connection between batches.</p>
     *
     * <p>Inside a transaction that binds the parent connection, join queries reuse that connection.
     * The driver must support another statement while the parent result remains open; for example,
     * Connector/J's {@code Integer.MIN_VALUE} streaming mode can reject this. Increasing pool capacity
     * does not resolve this same-connection restriction.</p>
     *
     * <p>Choose driver-supported buffering that permits another active statement, materialize parents
     * and close their cursor before loading joins, or explicitly use paging or a server-side join.
     * This method does not select those alternatives automatically. Close the returned stream with
     * try-with-resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream all users and load their orders, processing in batches
     * try (Stream<User> users = userDao.stream(null, Order.class, Filters.alwaysTrue())) {
     *     users.filter(user -> user.getOrders().size() > 5)
     *          .forEach(user -> processUserWithManyOrders(user));
     * }
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return a {@code Stream} of entities matching the condition with join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        return DaoUtil.getReadOps(this)
                .stream(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass), cond) //
                .split(JdbcUtil.DEFAULT_BATCH_SIZE)
                .onEach(batchEntities -> {
                    try {
                        loadJoinEntities(batchEntities, joinEntityClass);
                    } catch (final SQLException e) {
                        throw new UncheckedSQLException(e);
                    }
                })
                .flatmap(Fn.identity());
    }

    /**
     * Streams entities that match the specified condition and loads multiple types of join entities for each.
     * The stream processes entities in batches of {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage.
     * Join entities are populated in place on the streamed entities. Any {@link SQLException} thrown while loading
     * join entities during stream consumption is wrapped as an {@link UncheckedSQLException}; if no join property is
     * found for one of the specified types, an {@link IllegalArgumentException} is thrown during stream consumption.
     * If {@code joinEntityClasses} is {@code null} or empty, the underlying entity stream is returned unmodified.
     * The join entity classes are copied when this method is called; later changes to {@code joinEntityClasses} do not
     * affect the returned stream.
     * This is a beta API and may change in a future release.
     *
     * <p>When join entities are requested, the parent query keeps its connection open while each
     * batch's join queries run. Outside a transaction that binds the connection, those queries
     * need additional available connection pool capacity. A single-connection pool cannot serve both
     * queries; concurrent parent streams can exhaust a larger pool in the same way. Limit concurrent
     * streams or reserve capacity for join queries.
     * Batching does not release the parent connection between batches.</p>
     *
     * <p>Inside a transaction that binds the parent connection, join queries reuse that connection.
     * The driver must support another statement while the parent result remains open; for example,
     * Connector/J's {@code Integer.MIN_VALUE} streaming mode can reject this. Increasing pool capacity
     * does not resolve this same-connection restriction.</p>
     *
     * <p>Choose driver-supported buffering that permits another active statement, materialize parents
     * and close their cursor before loading joins, or explicitly use paging or a server-side join.
     * This method does not select those alternatives automatically. Close the returned stream with
     * try-with-resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream users with multiple join entities loaded
     * try (Stream<User> users = userDao.stream(null, Arrays.asList(Order.class, Address.class, PaymentMethod.class), Filters.eq("country", "US"))) {
     *     users.forEach(user -> analyzeUserProfile(user));
     * }
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *                          If {@code null} or empty, no join entities are loaded
     * @param cond the condition to match
     * @return a {@code Stream} of entities matching the condition with join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        if (N.isEmpty(joinEntityClasses)) {
            return DaoUtil.getReadOps(this).stream(sourceSelectPropNames, cond);
        }

        // Always a private copy (distinctJoinEntityClasses returns the caller's own Set or single-element collection): the
        // lambda below runs when the stream is consumed, so a collection the caller changes or clears after this method
        // returned must not change which join entities are loaded.
        final Collection<Class<?>> distinctClasses = new LinkedHashSet<>(joinEntityClasses);

        return DaoUtil.getReadOps(this)
                .stream(DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctClasses), cond)
                .split(JdbcUtil.DEFAULT_BATCH_SIZE) //
                .onEach(batchEntities -> {
                    try {
                        for (final Class<?> joinEntityClass : distinctClasses) {
                            loadJoinEntities(batchEntities, joinEntityClass);
                        }
                    } catch (final SQLException e) {
                        throw new UncheckedSQLException(e);
                    }
                })
                .flatmap(Fn.identity());
    }

    /**
     * Streams entities that match the specified condition, optionally loading all join entities.
     * When {@code includeAllJoinEntities} is {@code true}, the stream processes entities in batches of
     * {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage; any {@link SQLException} thrown
     * while loading join entities during stream consumption is wrapped as an {@link UncheckedSQLException}.
     * When {@code includeAllJoinEntities} is {@code false}, the underlying entity stream is returned without modification.
     * This is a beta API and may change in a future release.
     *
     * <p>When {@code includeAllJoinEntities} is {@code true}, the parent query keeps its connection
     * open while each batch's join queries run. Outside a transaction that binds the connection,
     * those queries need additional available connection pool capacity. A single-connection pool cannot
     * serve both queries; concurrent parent streams can exhaust a larger pool in the same way. Limit
     * concurrent streams or reserve capacity for join queries. Batching does not release the parent
     * connection between batches.</p>
     *
     * <p>Inside a transaction that binds the parent connection, join queries reuse that connection.
     * The driver must support another statement while the parent result remains open; for example,
     * Connector/J's {@code Integer.MIN_VALUE} streaming mode can reject this. Increasing pool capacity
     * does not resolve this same-connection restriction.</p>
     *
     * <p>Choose driver-supported buffering that permits another active statement, materialize parents
     * and close their cursor before loading joins, or explicitly use paging or a server-side join.
     * This method does not select those alternatives automatically. Close the returned stream with
     * try-with-resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream all entities with complete data
     * try (Stream<User> users = userDao.stream(null, true, Filters.alwaysTrue())) {
     *     users.limit(100)
     *          .forEach(user -> exportUserData(user));
     * }
     * }</pre>
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                       If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *                       required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return a {@code Stream} of entities matching the condition with join entities loaded as specified
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException {
        N.checkArgNotNull(cond, cs.cond);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        if (includeAllJoinEntities) {
            return DaoUtil.getReadOps(this)
                    .stream(DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames), cond)
                    .split(JdbcUtil.DEFAULT_BATCH_SIZE) //
                    .onEach(batchEntities -> {
                        try {
                            loadAllJoinEntities(batchEntities);
                        } catch (final SQLException e) {
                            throw new UncheckedSQLException(e);
                        }
                    })
                    .flatmap(Fn.identity());

        } else {
            return DaoUtil.getReadOps(this).stream(sourceSelectPropNames, cond);
        }
    }

    /**
     * Loads join entities of the specified type for a single entity.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * userDao.loadJoinEntities(user, Order.class);
     * // Now user.getOrders() contains the loaded orders
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        loadJoinEntities(entity, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a single entity with specific property selection.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Load only specific fields from orders
     * userDao.loadJoinEntities(user, Order.class, Arrays.asList("id", "totalAmount", "orderDate"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadJoinEntities(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = userDao.list(Filters.in("id", Arrays.asList(1L, 2L, 3L)));
     * userDao.loadJoinEntities(users, Order.class);
     * // All users now have their orders loaded
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = userDao.list(Filters.eq("status", "active"));
     * // Load only essential order information
     * userDao.loadJoinEntities(users, Order.class, Arrays.asList("id", "totalAmount"));
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityClass} and {@code joinSelectPropNames}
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * User user = userDao.get(1L).orElseThrow();
     * userDao.loadJoinEntities(user, "orders");
     * // The 'orders' property is now populated
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code joinEntityPropName} is {@code null} or empty, or if the
     *                                  {@code joinEntityPropName} does not exist or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        loadJoinEntities(entity, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a single entity by property name with specific property selection.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     * This is an abstract method whose implementation is provided by the generated DAO.
     *
     * <p>This method is the core implementation for loading join entities. It queries the database
     * for related entities based on the join relationship defined in the {@code @JoinedBy} annotation
     * and populates the specified property in the entity.</p>
     *
     * <p>The implementation handles collection, map, and scalar properties. Every invocation replaces
     * the current property value: no match is represented by an empty collection or map, or by
     * {@code null} for a scalar property. A map-valued join supports at most one matching row and
     * stores it under the source entity's join key.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Load only specific fields from the 'addresses' join entity
     * userDao.loadJoinEntities(user, "addresses", Arrays.asList("street", "city", "zipCode"));
     *
     * // Load all fields from 'orders' join entity
     * userDao.loadJoinEntities(user, "orders", null);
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    void loadJoinEntities(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Loads join entities for a collection of entities by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("country", "US"));
     * userDao.loadJoinEntities(users, "paymentMethods");
     * // All users now have their payment methods loaded
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *                 after checking {@code joinEntityPropName}
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty, or if the {@code joinEntityPropName} does not exist or is not
     *                                  properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * <p>Performance characteristics:</p>
     * <ul>
     *   <li>For N parent entities, this method executes one query per batch (batched by {@link JdbcUtil#DEFAULT_BATCH_SIZE}) instead of O(N) queries</li>
     *   <li>Large collections may be automatically batched to prevent excessive memory usage</li>
     *   <li>Selecting fewer properties via {@code joinSelectPropNames} can significantly improve performance</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.between("createdDate", startDate, endDate));
     * // Load only essential fields from addresses
     * userDao.loadJoinEntities(users, "addresses", Arrays.asList("city", "country"));
     *
     * // Load all fields from orders for multiple users
     * userDao.loadJoinEntities(users, "orders", null);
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    void loadJoinEntities(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException;

    /**
     * Loads multiple join entities for a single entity by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * userDao.loadJoinEntities(user, Arrays.asList("orders", "addresses", "paymentMethods"));
     * // Multiple join entities are now loaded
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load.
     *                            If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first: an invalid one failed once the joins of the names before it had been loaded.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        for (final String joinEntityPropName : distinctJoinEntityPropNames(joinEntityPropNames)) {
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
     * User user = userDao.get(1L).orElseThrow();
     * // Load multiple join entities in parallel
     * userDao.loadJoinEntities(user, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel) throws IllegalArgumentException,
            RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * User user = userDao.get(1L).orElseThrow();
     * java.util.concurrent.ExecutorService customExecutor =
     *     java.util.concurrent.Executors.newFixedThreadPool(4);
     * try {
     *     userDao.loadJoinEntities(user, Arrays.asList("orders", "addresses"), customExecutor);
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
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked before any task runs: an invalid one failed in its own task, after the tasks of the names before
        // it had run (and filled in their joins).
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        final Collection<String> distinctPropNames = distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntities(entity, joinEntityPropName), taskExecutor));

        DaoUtil.complete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads multiple join entities for a collection of entities by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("accountType", "premium"));
     * userDao.loadJoinEntities(users, Arrays.asList("orders", "subscriptions"));
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load.
     *                            If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Every name is checked first: an invalid one failed once the joins of the names before it had been loaded. Also with
        // no entities, as the single-name overload does: an invalid name passed unchecked when there was nothing to load.
        JoinEntityReadOps.checkJoinEntityPropNames(this, joinEntityPropNames);

        if (N.isEmpty(entities)) {
            return;
        }

        for (final String joinEntityPropName : distinctJoinEntityPropNames(joinEntityPropNames)) {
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
     * List<User> users = userDao.list(Filters.in("id", userIds));
     * // Load multiple join entity types in parallel for better performance
     * userDao.loadJoinEntities(users, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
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
     * List<User> users = userDao.list(Filters.alwaysTrue());
     * java.util.concurrent.ExecutorService customExecutor =
     *     java.util.concurrent.Executors.newCachedThreadPool();
     * try {
     *     userDao.loadJoinEntities(users, Arrays.asList("orders", "addresses", "reviews"), customExecutor);
     * } finally {
     *     customExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any of the
     *                                  {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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

        final Collection<String> distinctPropNames = distinctJoinEntityPropNames(joinEntityPropNames);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, entities);

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = submitJoinTasks(distinctPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntities(entities, joinEntityPropName), taskExecutor));

        DaoUtil.complete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads all join entities for a single entity.
     * This method loads all properties annotated with {@code @JoinedBy} in the entity class, populating them in place.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * userDao.loadAllJoinEntities(user);
     * // All join entities (orders, addresses, etc.) are now loaded
     * }</pre>
     *
     * @param entity the entity for which to load all join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadAllJoinEntities(final T entity) throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * User user = userDao.get(1L).orElseThrow();
     * // Load all join entities in parallel
     * userDao.loadAllJoinEntities(user, true);
     * }</pre>
     *
     * @param entity the entity for which to load all join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntities(final T entity, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * User user = userDao.get(1L).orElseThrow();
     * java.util.concurrent.ExecutorService customPool =
     *     new java.util.concurrent.ForkJoinPool(8);
     * try {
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
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntities(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * List<User> users = userDao.list(Filters.eq("status", "active"));
     * userDao.loadAllJoinEntities(users);
     * // All join entities are loaded for all users
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadAllJoinEntities(final Collection<T> entities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = userDao.list(Filters.in("id", largeUserIdList));
     * // Load all join entities in parallel for better performance
     * userDao.loadAllJoinEntities(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntities(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * List<User> users = userDao.list(Filters.alwaysTrue());
     * java.util.concurrent.ExecutorService batchExecutor =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     userDao.loadAllJoinEntities(users, batchExecutor);
     * } finally {
     *     batchExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntities(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * // Load orders only if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(user, Order.class);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *                                  specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final T entity, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entity, joinEntityClass, null);
    }

    /**
     * Loads join entities of the specified type for a single entity only if the corresponding join properties are currently {@code null},
     * with specific property selection.
     * If multiple properties in the entity class are joined to the specified type, only those whose value is {@code null} are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * // Load addresses with specific fields only if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(user, Address.class, Arrays.asList("street", "city"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadJoinEntitiesIfAbsent(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * // Load orders only for users who don't have them loaded yet
     * userDao.loadJoinEntitiesIfAbsent(users, Order.class);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * // Load payment methods with limited fields for users who don't have them loaded
     * userDao.loadJoinEntitiesIfAbsent(users, PaymentMethod.class, Arrays.asList("type", "lastFourDigits"));
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityClass} and {@code joinSelectPropNames}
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * User user = getCachedUser();
     * // Load orders only if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(user, "orders");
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final T entity, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entity, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a single entity by property name only if the property is currently {@code null},
     * with specific property selection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * // Load addresses with specific fields only if not already loaded
     * userDao.loadJoinEntitiesIfAbsent(user, "addresses", Arrays.asList("city", "country"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

        final Class<?> cls = resolveEntityClass(this, entity);
        final PropInfo propInfo = checkCanonicalPropInfo(cls, joinEntityPropName);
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
     * List<User> users = getPartiallyLoadedUsers();
     * // Load reviews only for users who don't have them loaded yet
     * userDao.loadJoinEntitiesIfAbsent(users, "reviews");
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final String joinEntityPropName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        loadJoinEntitiesIfAbsent(entities, joinEntityPropName, null);
    }

    /**
     * Loads join entities for a collection of entities by property name only if the property is currently {@code null},
     * with specific property selection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getPartiallyLoadedUsers();
     * // Load subscriptions with limited fields for users who don't have them loaded
     * userDao.loadJoinEntitiesIfAbsent(users, "subscriptions", Arrays.asList("planType", "expiryDate"));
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
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);
            // The name must still name a property of the entity class: with no entities, a misspelled name passed unchecked.
            JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entities, Collections.singletonList(joinEntityPropName));
            // As for non-empty entities below (see DaoUtil.checkJoinSelectPropNames).
            DaoUtil.checkJoinSelectPropNames(joinSelectPropNames);
            return;
        }

        // Reject all null elements before metadata lookup or property getters can run.
        final T first = checkEntitiesNotNullAndGetFirst(entities);
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

        final Class<?> cls = resolveEntityClass(this, first);
        final PropInfo propInfo = checkCanonicalPropInfo(cls, joinEntityPropName);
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
     * User user = getPartiallyLoadedUser();
     * // Load only the join entities that haven't been loaded yet
     * userDao.loadJoinEntitiesIfAbsent(user, Arrays.asList("orders", "addresses", "reviews"));
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load.
     *                            If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *                                  is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * User user = getPartiallyLoadedUser();
     * // Load missing join entities in parallel
     * userDao.loadJoinEntitiesIfAbsent(user, Arrays.asList("orders", "addresses", "reviews"), true);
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
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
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
     * User user = getPartiallyLoadedUser();
     * java.util.concurrent.ExecutorService lazyLoadExecutor =
     *     java.util.concurrent.Executors.newFixedThreadPool(3);
     * try {
     *     userDao.loadJoinEntitiesIfAbsent(user, Arrays.asList("orders", "addresses"), lazyLoadExecutor);
     * } finally {
     *     lazyLoadExecutor.shutdown();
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
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
        final List<ContinuableFuture<Void>> futures = submitJoinTasks(absentJoinEntityPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntitiesIfAbsent(entity, joinEntityPropName), taskExecutor));

        DaoUtil.complete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads multiple join entities for a collection of entities by property names only if they are currently {@code null}.
     * Only properties with {@code null} values will have their join entities loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getPartiallyLoadedUsers();
     * // Load only missing join entities for all users
     * userDao.loadJoinEntitiesIfAbsent(users, Arrays.asList("orders", "addresses"));
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load.
     *                            If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null} or empty
     *                                  or is not the exact name of a property of the DAO's entity class
     *                                  (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *                                  as is a property declared only by a subclass of the DAO's entity class),
     *                                  or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * // Load missing join entities in parallel for better performance
     * userDao.loadJoinEntitiesIfAbsent(users, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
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
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * java.util.concurrent.ExecutorService batchLazyLoader =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     userDao.loadJoinEntitiesIfAbsent(users, Arrays.asList("orders", "addresses"), batchLazyLoader);
     * } finally {
     *     batchLazyLoader.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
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
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        if (N.isEmpty(joinEntityPropNames)) {
            return;
        }

        // Checked before any task runs, also with no entities, as the sequential overload does (see checkJoinEntityPropNamesIfAbsent).
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entities, joinEntityPropNames);

        if (absentJoinEntityPropNames.isEmpty()) {
            return;
        }

        final Executor taskExecutor = JoinEntityReadOps.joinTaskExecutor(this, executor);
        final List<ContinuableFuture<Void>> futures = submitJoinTasks(absentJoinEntityPropNames,
                joinEntityPropName -> ContinuableFuture.run(() -> loadJoinEntitiesIfAbsent(entities, joinEntityPropName), taskExecutor));

        DaoUtil.complete(futures, taskExecutor == DaoUtil.CALLING_THREAD);
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null}.
     * This method checks all properties annotated with {@code @JoinedBy} and loads only those that are {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartiallyLoadedUser();
     * // Load all missing join entities
     * userDao.loadAllJoinEntitiesIfAbsent(user);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadAllJoinEntitiesIfAbsent(final T entity)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        loadJoinEntitiesIfAbsent(entity, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartiallyLoadedUser();
     * // Load all missing join entities in parallel
     * userDao.loadAllJoinEntitiesIfAbsent(user, true);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntitiesIfAbsent(final T entity, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * User user = getPartiallyLoadedUser();
     * java.util.concurrent.ExecutorService customExecutor =
     *     java.util.concurrent.Executors.newCachedThreadPool();
     * try {
     *     userDao.loadAllJoinEntitiesIfAbsent(user, customExecutor);
     * } finally {
     *     customExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntitiesIfAbsent(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * // Load all missing join entities for all users
     * userDao.loadAllJoinEntitiesIfAbsent(users);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @SuppressWarnings("deprecation")
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UnsupportedOperationException {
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
     * // Load all missing join entities in parallel for better performance
     * userDao.loadAllJoinEntitiesIfAbsent(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if {@code inParallel} is {@code false} and acquiring a required database connection fails outside Spring
     *         or through an unchecked DAO that translates SQL causes; untranslated Spring acquisition failures propagate as
     *         {@code CannotGetJdbcConnectionException}
     * @throws SQLException if selecting or reading the requested joined rows fails, or, when {@code inParallel} is {@code true},
     *         acquiring a database connection fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException,
            RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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
     * List<User> users = getPartiallyLoadedUsers();
     * java.util.concurrent.ExecutorService batchExecutor =
     *     java.util.concurrent.Executors.newWorkStealingPool();
     * try {
     *     userDao.loadAllJoinEntitiesIfAbsent(users, batchExecutor);
     * } finally {
     *     batchExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns immediately
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source, where the joins
     *        are loaded on the calling thread, in the transaction
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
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
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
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

    /**
     * Returns the executor that the parallel join load tasks of {@code dao} run with: {@code executor}, or the calling thread
     * itself while it runs a transaction on the DAO's data source (see
     * {@link com.landawn.abacus.jdbc.JdbcUtil#isInTransaction(javax.sql.DataSource)}; also when that can't be determined). A
     * task on another thread ran outside the transaction, on a connection of its own: it missed the transaction's uncommitted
     * writes, and it could wait on the transaction's locks, or for a connection of an exhausted pool, while the calling thread
     * waited for it. (The parallel join deletes don't use it: in such a transaction they run as their sequential overloads do.)
     * The tasks of a load that got {@link DaoUtil#CALLING_THREAD} are completed with calling-thread semantics (see
     * {@link DaoUtil#complete(List, boolean)}).
     *
     * @param dao the DAO the join tasks run on
     * @param executor the executor requested for the join tasks
     * @return the executor to run them with: {@code executor} or {@link DaoUtil#CALLING_THREAD}
     */
    static Executor joinTaskExecutor(final JoinEntityBase<?, ?> dao, final Executor executor) {
        return isInTransaction(dao) ? DaoUtil.CALLING_THREAD : executor;
    }

    /**
     * Returns whether the calling thread runs in a transaction on the data source of {@code dao} (see
     * {@link JdbcUtil#isInTransaction(javax.sql.DataSource)}), the join tasks of a parallel load or delete then running on
     * it, in the transaction (see {@link #joinTaskExecutor(JoinEntityBase, Executor)} for the loads; the deletes then run as
     * their sequential overloads do).
     *
     * @param dao the DAO the join tasks run on
     * @return {@code true} if it does, or if that can't be determined (the calling thread is always a safe choice)
     */
    static boolean isInTransaction(final JoinEntityBase<?, ?> dao) {
        // An UncheckedDaoBase is a DaoBase too.
        final javax.sql.DataSource ds = dao instanceof final DaoBase<?, ?> daoBase ? daoBase.dataSource() : null;

        try {
            return ds == null || JdbcUtil.isInTransaction(ds);
        } catch (final RuntimeException e) {
            return true;
        }
    }

    /**
     * Checks that every name in {@code joinEntityPropNames} names a join entity property of the DAO's entity class (one
     * annotated with {@code @JoinedBy}), before the join loads and deletes of several names run any: an invalid name failed
     * only once the names before it had been loaded or deleted, in its own task for the executor-based ones (so a parallel
     * delete outside a transaction committed the deletes of the valid names before throwing), and, for a sequential delete,
     * inside the scope the deletes run in, which then marked the caller's transaction rollback-only. Each name is checked as
     * the single-name methods check it, with the same exception.
     *
     * @param dao the DAO the joins are loaded or deleted through
     * @param joinEntityPropNames the property names
     * @throws IllegalArgumentException if a name is {@code null} or empty, or names no join entity property
     */
    @SuppressWarnings("deprecation")
    static void checkJoinEntityPropNames(final JoinEntityBase<?, ?> dao, final Collection<String> joinEntityPropNames) throws IllegalArgumentException {
        if (joinEntityPropNames.isEmpty()) {
            return;
        }

        final Class<?> daoInterface = dao.targetDaoInterface();
        final Class<?> entityClass = dao.targetEntityClass();
        final String tableName = dao.targetTableName();

        for (final String joinEntityPropName : joinEntityPropNames) {
            checkJoinEntityPropName(daoInterface, entityClass, tableName, joinEntityPropName);
        }
    }

    private static void checkJoinEntityPropName(final Class<?> daoInterface, final Class<?> entityClass, final String tableName,
            final String joinEntityPropName) throws IllegalArgumentException {
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);
        JoinInfo.getPropJoinInfo(daoInterface, entityClass, tableName, joinEntityPropName);
    }

    // WHY: a join entity class listed more than once ran the join SELECTs of its properties once per occurrence (each load
    // replacing the result of the one before), also in the find/list/stream/get/batchGet overloads taking several classes.
    static Collection<Class<?>> distinctJoinEntityClasses(final Collection<Class<?>> joinEntityClasses) {
        // null-safe: callers such as getOrNull/batchGet document a null collection as "no join entities loaded".
        if (N.isEmpty(joinEntityClasses) || joinEntityClasses.size() <= 1 || joinEntityClasses instanceof Set<?>) {
            return joinEntityClasses;
        }

        return new LinkedHashSet<>(joinEntityClasses);
    }

    // WHY: a join property name listed more than once was loaded (or deleted) once per occurrence, and an Executor overload
    // ran one task per occurrence, two tasks then writing the same property of the same entities concurrently.
    static Collection<String> distinctJoinEntityPropNames(final Collection<String> joinEntityPropNames) {
        // null-safe, as distinctJoinEntityClasses; callers validate or skip a null/empty collection themselves.
        if (N.isEmpty(joinEntityPropNames) || joinEntityPropNames.size() <= 1 || joinEntityPropNames instanceof Set<?>) {
            return joinEntityPropNames;
        }

        return new LinkedHashSet<>(joinEntityPropNames);
    }

    static <T> T checkEntitiesNotNullAndGetFirst(final Collection<? extends T> entities) {
        final java.util.Iterator<? extends T> it = entities.iterator();
        final T first = it.next();
        N.checkArgNotNull(first, "The first element in the specified collection 'entities' cannot be null");

        while (it.hasNext()) {
            if (it.next() == null) {
                throw new IllegalArgumentException("An element of 'entities' cannot be null");
            }
        }

        return first;
    }

    /**
     * The class whose properties name the join properties: the DAO's entity class, or, for a DAO that reports none (a DAO
     * double), the class of {@code fallbackEntity}.
     */
    @SuppressWarnings("deprecation")
    static Class<?> resolveEntityClass(final JoinEntityBase<?, ?> dao, final Object fallbackEntity) {
        final Class<?> targetEntityClass = dao.targetEntityClass();
        return targetEntityClass != null ? targetEntityClass : fallbackEntity.getClass();
    }

    static PropInfo checkCanonicalPropInfo(final Class<?> cls, final String joinEntityPropName) throws IllegalArgumentException {
        final PropInfo propInfo = ParserUtil.getBeanInfo(cls).getPropInfo(joinEntityPropName);

        // BeanInfo.getPropInfo matches case-insensitively and ignores underscores; join property lookup requires the exact canonical property name.
        if (propInfo == null || !propInfo.name.equals(joinEntityPropName)) {
            throw new IllegalArgumentException("No property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(cls));
        }

        return propInfo;
    }

    /**
     * Single-entity counterpart of {@link #checkJoinEntityPropNamesIfAbsent(JoinEntityBase, Collection, Collection)} that avoids
     * allocating a wrapper collection around {@code entity} and deduplicates repeated property names.
     */
    @SuppressWarnings("deprecation")
    static List<String> checkJoinEntityPropNamesIfAbsent(final JoinEntityBase<?, ?> dao, final Object entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException {
        final Class<?> cls = resolveEntityClass(dao, entity);
        final ParserUtil.BeanInfo beanInfo = ParserUtil.getBeanInfo(cls);
        final List<String> absentJoinEntityPropNames = new ArrayList<>(joinEntityPropNames.size());
        boolean joinMetadataLoaded = false;
        Class<?> daoInterface = null;
        Class<?> targetEntityClass = null;
        String tableName = null;

        for (final String joinEntityPropName : joinEntityPropNames) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

            final PropInfo propInfo = beanInfo.getPropInfo(joinEntityPropName);

            if (propInfo == null || !propInfo.name.equals(joinEntityPropName)) {
                throw new IllegalArgumentException(
                        "No property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(cls));
            }

            if (propInfo.getPropValue(entity) == null) {
                if (!joinMetadataLoaded) {
                    daoInterface = dao.targetDaoInterface();
                    targetEntityClass = dao.targetEntityClass();
                    tableName = dao.targetTableName();
                    joinMetadataLoaded = true;
                }

                checkJoinEntityPropName(daoInterface, targetEntityClass, tableName, joinEntityPropName);

                if (!absentJoinEntityPropNames.contains(joinEntityPropName)) {
                    absentJoinEntityPropNames.add(joinEntityPropName);
                }
            }
        }

        return absentJoinEntityPropNames;
    }

    /**
     * As {@link #checkJoinEntityPropNames(JoinEntityBase, Collection)}, for the {@code loadJoinEntitiesIfAbsent} of several
     * names, with the rules, the order and the exceptions of the single-name overloads, name by name: no element of
     * {@code entities} may be {@code null}, every name must be non-empty and name a property of the entity class, and one that
     * is {@code null} on at least one entity must be a join entity property. WHY name by name: checking that every name exists
     * first reported another name, with another message, than the sequential overload. With no entities ({@code null} or empty),
     * no property is {@code null} on an entity: every name must be non-empty and name a property of the DAO's entity class (if
     * the DAO reports none, only non-empty), and none is to load. WHY: with no entities, the names went unchecked.
     *
     * @param dao the DAO the joins are loaded through
     * @param entities the entities; may be {@code null} or empty
     * @param joinEntityPropNames the property names
     * @return the distinct names whose property is {@code null} on at least one entity, in first-seen order: the ones to load
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null}, or a name breaks these rules
     */
    @SuppressWarnings("deprecation")
    static List<String> checkJoinEntityPropNamesIfAbsent(final JoinEntityBase<?, ?> dao, final Collection<?> entities,
            final Collection<String> joinEntityPropNames) throws IllegalArgumentException {
        if (N.isEmpty(entities)) {
            final Class<?> entityClass = dao.targetEntityClass();
            // WHY: a DAO without an entity class (a DAO double) has its names resolved against the entities' class, as by
            // resolveEntityClass; with no entities there is no class to check them against, so only their emptiness is checked.
            final ParserUtil.BeanInfo entityBeanInfo = entityClass == null ? null : ParserUtil.getBeanInfo(entityClass);

            for (final String joinEntityPropName : joinEntityPropNames) {
                N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                if (entityBeanInfo == null) {
                    continue;
                }

                final PropInfo propInfo = entityBeanInfo.getPropInfo(joinEntityPropName);

                if (propInfo == null || !propInfo.name.equals(joinEntityPropName)) {
                    throw new IllegalArgumentException(
                            "No property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(entityClass));
                }
            }

            return Collections.emptyList();
        }

        final Object first = checkEntitiesNotNullAndGetFirst(entities);
        final Class<?> cls = resolveEntityClass(dao, first);
        final ParserUtil.BeanInfo beanInfo = ParserUtil.getBeanInfo(cls);
        final List<String> absentJoinEntityPropNames = new ArrayList<>(joinEntityPropNames.size());
        boolean joinMetadataLoaded = false;
        Class<?> daoInterface = null;
        Class<?> targetEntityClass = null;
        String tableName = null;

        for (final String joinEntityPropName : joinEntityPropNames) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

            final PropInfo propInfo = beanInfo.getPropInfo(joinEntityPropName);

            if (propInfo == null || !propInfo.name.equals(joinEntityPropName)) {
                throw new IllegalArgumentException(
                        "No property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(cls));
            }

            for (final Object entity : entities) {
                if (propInfo.getPropValue(entity) == null) {
                    if (!joinMetadataLoaded) {
                        daoInterface = dao.targetDaoInterface();
                        targetEntityClass = dao.targetEntityClass();
                        tableName = dao.targetTableName();
                        joinMetadataLoaded = true;
                    }

                    checkJoinEntityPropName(daoInterface, targetEntityClass, tableName, joinEntityPropName);

                    if (!absentJoinEntityPropNames.contains(joinEntityPropName)) {
                        absentJoinEntityPropNames.add(joinEntityPropName);
                    }

                    break;
                }
            }
        }

        return absentJoinEntityPropNames;
    }

    /**
     * Submits one parallel join task per property name, as used by the executor-based join load/delete methods.
     * If submitting a task fails (typically a {@link RejectedExecutionException} from a saturated or shut-down executor),
     * the tasks already submitted are awaited before that failure is rethrown, with their failures attached as suppressed;
     * an {@link Error} such a task threw is rethrown instead, with the submission failure suppressed on it, as
     * {@code DaoUtil.complete(...)} rethrows the first {@code Error} a task threw (see
     * {@code DaoUtil.collectSubmittedTaskFailure}). The wait is not cut short by an interrupt of the calling thread; its
     * interrupt status is restored before the failure is rethrown.
     *
     * @param <R> the task result type
     * @param joinEntityPropNames the join property names, one task per name
     * @param taskSubmitter submits the task for one property name to the executor
     * @return the futures of all submitted tasks, in iteration order of {@code joinEntityPropNames}
     */
    static <R> List<ContinuableFuture<R>> submitJoinTasks(final Collection<String> joinEntityPropNames,
            final Function<? super String, ContinuableFuture<R>> taskSubmitter) {
        final List<ContinuableFuture<R>> futures = new ArrayList<>(joinEntityPropNames.size());

        try {
            for (final String joinEntityPropName : joinEntityPropNames) {
                futures.add(taskSubmitter.apply(joinEntityPropName));
            }
        } catch (final RuntimeException | Error submitFailure) {
            // Don't surface the rejection while the tasks already submitted may still be running: they would keep
            // writing the entities (or deleting rows) after the caller has seen the failure, and their own failures
            // would be lost. The wait must survive an interrupt: getAsResult() returns at once when interrupted (and
            // restores the flag, so every later wait would return at once as well), which let the rejection escape
            // while a task was still running.
            boolean interrupted = false;
            // WHY not always the submission failure: an Error a submitted task threw stayed suppressed under the
            // RejectedExecutionException, while DaoUtil.complete(...) makes the first task Error primary (see
            // DaoUtil.collectFailure); a caller handling the rejection went on after an OutOfMemoryError or LinkageError.
            Throwable failure = submitFailure;

            for (final ContinuableFuture<R> future : futures) {
                while (true) {
                    try {
                        future.get();
                        break;
                    } catch (final InterruptedException e) {
                        interrupted = true;
                    } catch (final ExecutionException e) {
                        failure = DaoUtil.collectSubmittedTaskFailure(failure, e.getCause() == null ? e : e.getCause());
                        break;
                    } catch (final RuntimeException e) { // e.g. CancellationException
                        failure = DaoUtil.collectSubmittedTaskFailure(failure, e);
                        break;
                    }
                }
            }

            if (interrupted) {
                Thread.currentThread().interrupt();
            }

            if (failure instanceof final Error error) {
                throw error;
            }

            throw (RuntimeException) failure;
        }

        return futures;
    }

}
