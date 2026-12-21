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
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.LazyEvaluation;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ClassUtil;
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
 * are caller-owned and must be closed. Overloads taking several property names validate every name before
 * loading any association, including when the input collection is empty. An unconditional load requires
 * a {@code @JoinedBy} property. A conditional load requires an existing property and checks its join
 * mapping only when at least one entity needs the association.</p>
 *
 * <p>Join loads apply the same column expression rules as ordinary reads. The loader rejects SQL
 * comments outside quoted text when it builds a query. A load that needs no query checks for
 * blank names without connecting to the database to interpret dialect-specific syntax.</p>
 *
 * <p>When joins are requested, the built-in find and list methods bypass result caches for the
 * parent lookup and the assembled result. An explicit load into an existing entity still modifies
 * the supplied instance. See {@link JdbcUtil#openDaoCacheScope()}.</p>
 *
 * <p>When a load targets multiple properties by name or by class, it checks all required
 * keys before populating any of them. Materialized reads check the complete parent list. A stream checks
 * one batch at a time. Database or mapping failures can still leave earlier associations
 * populated. Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null},
 * which disables executor use), parallel loaders run on the calling thread so they can see uncommitted writes.
 * Otherwise they run on the executor. A class or property name listed more than once in
 * a collection is processed once. Reads capture the requested classes and columns before querying
 * the parent. Built-in loads retain the selected owners, properties and columns across routing
 * and executor callbacks. An empty property selection at the time of the copy skips loading,
 * even if the original collection initially had names. These snapshots are shallow. Keep
 * each owner's join keys stable until the load completes.</p>
 *
 * <p>Batch reads normally load a property with one query per batch. The loader can query individual
 * keys to confirm matches when Java and SQL comparisons differ. Examples include text that differs
 * in case, accents, character width, spaces or dashes, times and timestamps with different offsets
 * or fractional seconds, and signed zero. The same text checks apply to enum names.
 * With Danish primary collation, for example, both {@code aa} and {@code å} can match the same children.
 * For other collation rules, use a consistent spelling on both sides of the join.
 * Otherwise a returned key that exactly matches one parent can hide a match to another parent.</p>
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, joinEntityClass);

        // WHY: pin dynamically routed dataSource() across parent query and join load so both read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findFirst(selectPropNames, cond);

            if (result.isPresent()) {
                loadJoinEntities(result.get(), joinEntityClass);
            }

            return result;
        });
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
        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (distinctClasses.isEmpty()) {
            return readOps.findFirst(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, distinctClasses);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findFirst(selectPropNames, cond);

            if (result.isPresent()) {
                JoinLoader.load(this, result.get(), distinctClasses);
            }

            return result;
        });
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (!includeAllJoinEntities) {
            return readOps.findFirst(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeAllSourceJoinPropNames(this, sourceColumns);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findFirst(selectPropNames, cond);

            if (result.isPresent()) {
                loadAllJoinEntities(result.get());
            }

            return result;
        });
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, joinEntityClass);

        // WHY: pin dynamically routed dataSource() across parent query and join load so both read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findOnlyOne(selectPropNames, cond);

            if (result.isPresent()) {
                loadJoinEntities(result.get(), joinEntityClass);
            }

            return result;
        });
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
        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (distinctClasses.isEmpty()) {
            return readOps.findOnlyOne(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, distinctClasses);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findOnlyOne(selectPropNames, cond);

            if (result.isPresent()) {
                JoinLoader.load(this, result.get(), distinctClasses);
            }

            return result;
        });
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (!includeAllJoinEntities) {
            return readOps.findOnlyOne(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeAllSourceJoinPropNames(this, sourceColumns);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final Optional<T> result = readOps.findOnlyOne(selectPropNames, cond);

            if (result.isPresent()) {
                loadAllJoinEntities(result.get());
            }

            return result;
        });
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, joinEntityClass);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final List<T> result = readOps.list(selectPropNames, cond);

            JoinLoader.loadBatches(this, result, List.of(joinEntityClass), JdbcUtil.DEFAULT_BATCH_SIZE);

            return result;
        });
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
        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (distinctClasses.isEmpty()) {
            return readOps.list(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceColumns, distinctClasses);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final List<T> result = readOps.list(selectPropNames, cond);

            JoinLoader.loadBatches(this, result, distinctClasses, JdbcUtil.DEFAULT_BATCH_SIZE);

            return result;
        });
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
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        final ReadOps<T, TD> readOps = DaoUtil.getReadOps(this);
        if (!includeAllJoinEntities) {
            return readOps.list(sourceColumns, cond);
        }

        final Collection<String> selectPropNames = DaoUtil.includeAllSourceJoinPropNames(this, sourceColumns);

        // WHY: pin dynamically routed dataSource() across parent query and join loads so all queries read the same database.
        return JoinTasks.callPinned(this, () -> {
            final List<T> result = readOps.list(selectPropNames, cond);

            JoinLoader.loadAllBatches(this, result, JdbcUtil.DEFAULT_BATCH_SIZE);

            return result;
        });
    }

    /**
     * Streams entities that match the specified condition and loads the specified type of join entities for each.
     * The parent stream and all join loads use the data source pinned at creation, if any.
     * Otherwise the stream selects a source on first traversal. Query execution is lazy.
     * During consumption, the stream processes entities in batches of {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage
     * and populates join entities in place on the streamed entities. Direct (non-Spring) connection acquisition failures and any
     * {@link SQLException} thrown while reading entities or loading join entities are thrown/wrapped as {@link UncheckedSQLException};
     * a Spring connection acquisition failure propagates as {@code CannotGetJdbcConnectionException} from a checked DAO (except that
     * batch join loads delegate through {@link #loadJoinEntities(Collection, Class)} and translate one caused by an {@link SQLException}
     * to {@link UncheckedSQLException} when a registered unchecked child DAO executes the join query), while an unchecked DAO translates
     * one caused by an {@link SQLException} to {@link UncheckedSQLException} (except that batch join loads delegate through
     * {@link #loadJoinEntities(Collection, Class)} and propagate {@code CannotGetJdbcConnectionException} untranslated when a
     * registered checked child DAO executes the join query). If no join property of
     * the specified type is found, a join key is disallowed, a map-valued property has multiple rows, or selected columns cannot
     * be mapped to the entity type, an {@link IllegalArgumentException} is thrown during consumption; a read-only join property
     * throws {@link UnsupportedOperationException} during consumption.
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
     * // Load each batch of orders before applying the filter.
     * try (Stream<User> users = userDao.stream(null, Order.class, Filters.orderBy("id"))) {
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
     * @return a lazy {@code Stream} of entities matching the condition with join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    @LazyEvaluation
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        return JoinTasks.streamPinned(DaoUtil.getReadOps(this), DaoUtil.includeSourceJoinPropNames(this, sourceColumns, joinEntityClass), cond,
                batchEntities -> loadJoinEntities(batchEntities, joinEntityClass));
    }

    /**
     * Streams entities that match the specified condition and loads multiple types of join entities for each.
     * When joins are requested, the parent stream and all join loads use the data source pinned at
     * creation, if any. Otherwise the stream selects a source on first traversal. Query execution is lazy.
     * During consumption, the stream processes entities in batches of {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage
     * and populates join entities in place on the streamed entities. Direct (non-Spring) connection acquisition failures and any
     * {@link SQLException} thrown while reading entities or loading join entities are thrown/wrapped as {@link UncheckedSQLException};
     * a Spring connection acquisition failure propagates as {@code CannotGetJdbcConnectionException} from a checked DAO (except that
     * batch join loads delegate through {@link #loadJoinEntities(Collection, Class)} and translate one caused by an {@link SQLException}
     * to {@link UncheckedSQLException} when a registered unchecked child DAO executes the join query), while an unchecked DAO translates
     * one caused by an {@link SQLException} to {@link UncheckedSQLException} (except that batch join loads delegate through
     * {@link #loadJoinEntities(Collection, Class)} and propagate {@code CannotGetJdbcConnectionException} untranslated when a
     * registered checked child DAO executes the join query). If no join property is
     * found for one of the specified types, a join key is disallowed, a map-valued property has multiple rows, or selected columns
     * cannot be mapped to the entity type, an {@link IllegalArgumentException} is thrown during consumption; a read-only join
     * property throws {@link UnsupportedOperationException} during consumption.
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
     * @return a lazy {@code Stream} of entities matching the condition with join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    @LazyEvaluation
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException {
        final Collection<Class<?>> distinctClasses = distinctJoinEntityClasses(joinEntityClasses);
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        if (distinctClasses.isEmpty()) {
            return DaoUtil.getReadOps(this).stream(sourceColumns, cond);
        }

        return JoinTasks.streamPinned(DaoUtil.getReadOps(this), DaoUtil.includeSourceJoinPropNames(this, sourceColumns, distinctClasses), cond,
                batchEntities -> JoinLoader.loadBatches(this, batchEntities, distinctClasses, JdbcUtil.DEFAULT_BATCH_SIZE));
    }

    /**
     * Streams entities that match the specified condition, optionally loading all join entities.
     * When joins are requested, the parent stream and all join loads use the data source pinned at
     * creation, if any. Otherwise the stream selects a source on first traversal. Query execution is lazy.
     * When {@code includeAllJoinEntities} is {@code true}, the stream processes entities in batches of
     * {@link JdbcUtil#DEFAULT_BATCH_SIZE} for efficient memory usage and populates all join properties in place.
     * Direct (non-Spring) connection acquisition failures and any {@link SQLException} thrown while reading entities or loading
     * join entities during stream consumption are thrown/wrapped as {@link UncheckedSQLException}; a Spring connection
     * acquisition failure propagates as {@code CannotGetJdbcConnectionException} from a checked DAO (except that batch join loads
     * delegate through {@link #loadAllJoinEntities(Collection)} and {@code loadJoinEntities} and translate one caused by an
     * {@link SQLException} to {@link UncheckedSQLException} when a registered unchecked child DAO executes the join query), while an
     * unchecked DAO translates one caused by an {@link SQLException} to {@link UncheckedSQLException} (except that batch join loads
     * delegate through {@link #loadAllJoinEntities(Collection)} and {@code loadJoinEntities} and propagate
     * {@code CannotGetJdbcConnectionException} untranslated when a registered checked child DAO executes the join query). A disallowed join key, multiple rows
     * for a map-valued property, or unmappable selected columns throw {@link IllegalArgumentException} during consumption; a
     * read-only join property throws {@link UnsupportedOperationException} during consumption.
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
     * // Read at most 100 users from the stream in ID order.
     * try (Stream<User> users = userDao.stream(null, true, Filters.orderBy("id"))) {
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
     * @return a lazy {@code Stream} of entities matching the condition with join entities loaded as specified
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid
     */
    @Beta
    @LazyEvaluation
    default Stream<T> stream(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException {
        N.checkArgNotNull(cond, cs.cond);
        final List<String> sourceColumns = DaoUtil.snapshotSourceSelectPropNames(sourceSelectPropNames);

        if (includeAllJoinEntities) {
            return JoinTasks.streamPinned(DaoUtil.getReadOps(this), DaoUtil.includeAllSourceJoinPropNames(this, sourceColumns), cond,
                    batchEntities -> loadAllJoinEntities(batchEntities));
        } else {
            return DaoUtil.getReadOps(this).stream(sourceColumns, cond);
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        DaoUtil.checkJoinSelectPropNames(selection);

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() > 1) {
            DaoUtil.checkJoinKeys(this, joinEntityPropNames, entity);
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : joinEntityPropNames) {
                    loadJoinEntities(entity, joinEntityPropName, selection);
                }
            });
            return;
        }

        loadJoinEntities(entity, joinEntityPropNames.getFirst(), selection);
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
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        DaoUtil.checkJoinSelectPropNames(selection);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() > 1) {
            DaoUtil.checkAllJoinKeys(this, joinEntityPropNames, owners);
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : joinEntityPropNames) {
                    loadJoinEntities(owners, joinEntityPropName, selection);
                }
            });
            return;
        }

        loadJoinEntities(owners, joinEntityPropNames.getFirst(), selection);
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
     * <p>The implementation typically uses an IN clause to fetch related entities for a batch, then
     * groups them by foreign key. It replaces existing property values. Parents without a matching
     * row receive an empty collection or map, or {@code null} for a scalar property.</p>
     *
     * <p>For a many-to-many join, repeated copies of an owner and target key pair in the junction
     * table count as one link, as they do in a single-owner lookup. Separate target rows still count
     * separately even if their selected properties are identical.</p>
     *
     * <p>Performance characteristics:</p>
     * <ul>
     *   <li>A batch of up to {@link JdbcUtil#DEFAULT_BATCH_SIZE} parents normally needs one query.</li>
     *   <li>Ambiguous keys may need a query per distinct key. If only some parents match, the loader
     *       can also check unmatched text, binary, temporal and custom scalar keys in groups,
     *       splitting a group only when a row matches.</li>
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
     *                            If {@code null} or empty, no associations are loaded after argument validation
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

        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            return;
        }

        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        if (distinctPropNames.size() > 1) {
            DaoUtil.checkJoinKeys(this, distinctPropNames, entity);
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : distinctPropNames) {
                    loadJoinEntities(entity, joinEntityPropName);
                }
            });
            return;
        }

        loadJoinEntities(entity, N.firstOrNullIfEmpty(distinctPropNames));
    }

    /**
     * Loads multiple join entities for a single entity with optional parallel execution.
     * When parallel execution is enabled, join entities are loaded concurrently for better performance.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.get(1L).orElseThrow();
     * // Load multiple join entities in parallel
     * userDao.loadJoinEntities(user, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel) throws IllegalArgumentException,
            RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
            final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
            if (distinctPropNames.isEmpty()) {
                return;
            }
            loadJoinEntities(entity, distinctPropNames, executor());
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
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @Beta
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            return;
        }

        // Deduplicate and check every name before any task runs so repeated names are validated once.
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkJoinKeys(this, distinctPropNames, entity);

        JoinTasks.load(this, distinctPropNames, executor, name -> loadJoinEntities(entity, name));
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
     *                            If {@code null} or empty, no associations are loaded after argument validation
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
        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return;
        }

        // Deduplicate and check every name first: an invalid one failed once the joins of the names before it had been loaded.
        // Also with no entities, as the single-name overload does: an invalid name passed unchecked when there was nothing to load.
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        if (owners.isEmpty()) {
            return;
        }

        if (distinctPropNames.size() > 1) {
            DaoUtil.checkAllJoinKeys(this, distinctPropNames, owners);
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : distinctPropNames) {
                    loadJoinEntities(owners, joinEntityPropName);
                }
            });
            return;
        }

        loadJoinEntities(owners, N.firstOrNullIfEmpty(distinctPropNames));
    }

    /**
     * Loads multiple join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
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
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
        if (inParallel) {
            final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
            if (distinctPropNames.isEmpty()) {
                DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
                return;
            }
            loadJoinEntities(DaoUtil.snapshotJoinOwners(entities), distinctPropNames, executor());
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
     * List<User> users = userDao.list(Filters.eq("status", "ACTIVE"));
     * try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
     *     userDao.loadJoinEntities(users, List.of("orders", "profile"), workers);
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @Beta
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return;
        }

        // Deduplicate and check every name before any task runs (also with no entities, as the single-name overload does).
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        JoinEntityReadOps.checkJoinEntityPropNames(this, distinctPropNames);

        if (owners.isEmpty()) {
            return;
        }

        // WHY on the calling thread, before any task is submitted (the sequential overload rejects a null element before any
        // statement runs): each task rejected it on its own, so one task per join property was submitted only to fail, the
        // exception carried the rejections of the other tasks as suppressed duplicates, and an executor refusing a task
        // replaced the documented IllegalArgumentException with its RejectedExecutionException.
        DaoUtil.checkEntitiesNotNullAndGetFirst(owners);

        // WHY on the calling thread, before any task is submitted (each task reads the same keys while binding them): a
        // disallowed null/default key was rejected in the task of each property that uses it, the exception carrying the
        // rejections of the other tasks as suppressed duplicates, and an executor refusing a task replaced it.
        DaoUtil.checkAllJoinKeys(this, distinctPropNames, owners);

        JoinTasks.load(this, distinctPropNames, executor, name -> loadJoinEntities(owners, name));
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
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntities(final T entity, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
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
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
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
     * populating them in place. If {@code entities} is {@code null} or empty, no associations are loaded after argument validation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.eq("status", "active"));
     * userDao.loadAllJoinEntities(users);
     * // All join entities are loaded for all users
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        // loadJoinEntities validates non-null elements even when the entity class has no @JoinedBy properties.
        loadJoinEntities(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = userDao.list(Filters.in("id", largeUserIdList));
     * // Load all join entities in parallel for better performance
     * userDao.loadAllJoinEntities(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntities(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntities(DaoUtil.snapshotJoinOwners(entities), executor());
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
     * List<User> users = userDao.list(Filters.eq("status", "ACTIVE"));
     * try (ExecutorService workers = Executors.newFixedThreadPool(4)) {
     *     userDao.loadAllJoinEntities(users, workers);
     * }
     * }</pre>
     *
     * @param entities the collection of entities for which to load all join entities.
     *                 If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntities(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        // loadJoinEntities validates non-null elements even when the entity class has no @JoinedBy properties.
        loadJoinEntities(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        DaoUtil.checkJoinSelectPropNames(selection);

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() > 1) {
            final List<String> collectedAbsent = new ArrayList<>(joinEntityPropNames.size());
            // WHY: validate missing join keys and collect absent property names in one BeanInfo pass
            // without wrapping entity in a temporary List.
            final List<String> absentPropNames = DaoUtil.checkMissingJoinKeysAndCollectAbsent(this, joinEntityPropNames, entity, collectedAbsent)
                    ? collectedAbsent
                    : joinEntityPropNames;
            if (absentPropNames.size() > 1) {
                // WHY: pin dynamically routed dataSource() only when multiple properties actually need loading
                // so calling loadJoinEntitiesIfAbsent on already-populated entities never touches dataSource().
                JoinTasks.runPinned(this, () -> {
                    for (final String joinEntityPropName : absentPropNames) {
                        loadJoinEntitiesIfAbsent(entity, joinEntityPropName, selection);
                    }
                });
                return;
            }
            if (absentPropNames.size() == 1) {
                loadJoinEntitiesIfAbsent(entity, absentPropNames.getFirst(), selection);
            }
            return;
        }

        loadJoinEntitiesIfAbsent(entity, joinEntityPropNames.getFirst(), selection);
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
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        DaoUtil.checkJoinSelectPropNames(selection);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        final Class<?> targetEntityClass = targetEntityClass();
        final List<String> joinEntityPropNames = DaoUtil.getJoinEntityPropNamesByType(targetDaoInterface(), targetEntityClass, targetTableName(),
                joinEntityClass);
        N.checkArgument(N.notEmpty(joinEntityPropNames), "No joined property of type {} found in class {}", joinEntityClass, targetEntityClass);

        if (joinEntityPropNames.size() > 1) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(owners);
            final List<String> collectedAbsent = new ArrayList<>(joinEntityPropNames.size());
            // WHY: validate missing join keys and collect absent property names in one BeanInfo + entity scan
            // instead of resolving BeanInfo and scanning entities twice.
            final List<String> absentPropNames = DaoUtil.checkMissingJoinKeysAndCollectAbsent(this, joinEntityPropNames, owners, collectedAbsent)
                    ? collectedAbsent
                    : joinEntityPropNames;
            if (absentPropNames.size() > 1) {
                // WHY: pin dynamically routed dataSource() only when multiple properties actually need loading
                // so calling loadJoinEntitiesIfAbsent on already-populated entities never touches dataSource().
                JoinTasks.runPinned(this, () -> {
                    for (final String joinEntityPropName : absentPropNames) {
                        loadJoinEntitiesIfAbsent(owners, joinEntityPropName, selection);
                    }
                });
                return;
            }
            if (absentPropNames.size() == 1) {
                loadJoinEntitiesIfAbsent(owners, absentPropNames.getFirst(), selection);
            }
            return;
        }

        loadJoinEntitiesIfAbsent(owners, joinEntityPropNames.getFirst(), selection);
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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

        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        final Class<?> cls = resolveEntityClass(this, entity);
        final PropInfo propInfo = checkCanonicalPropInfo(cls, joinEntityPropName);
        // Also when the property is already set: a null/blank select name was rejected only when the join was loaded (see
        // DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(selection);

        if (propInfo.getPropValue(entity) == null) {
            loadJoinEntities(entity, joinEntityPropName, selection);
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
     *                                  or a column expression in a requested join query contains a SQL comment,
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
        final List<String> selection = DaoUtil.snapshotArguments(joinSelectPropNames);
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);
            // The name must still name a property of the entity class: with no entities, a misspelled name passed unchecked.
            @SuppressWarnings("deprecation")
            final Class<?> entityClass = targetEntityClass();
            if (entityClass != null) {
                checkCanonicalPropInfo(entityClass, joinEntityPropName);
            }
            // As for non-empty entities below (see DaoUtil.checkJoinSelectPropNames).
            DaoUtil.checkJoinSelectPropNames(selection);
            return;
        }

        // Reject all null elements before metadata lookup or property getters can run.
        final T first = DaoUtil.checkEntitiesNotNullAndGetFirst(owners);
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

        final Class<?> cls = resolveEntityClass(this, first);
        final PropInfo propInfo = checkCanonicalPropInfo(cls, joinEntityPropName);
        // Also when the property is set on every entity: a null/blank select name was rejected only when a join was loaded
        // (see DaoUtil.checkJoinSelectPropNames).
        DaoUtil.checkJoinSelectPropNames(selection);

        // Reuse an entirely absent list. Once a populated property breaks the prefix, retain
        // only missing owners, which may be a tiny fraction of a large, mostly loaded list.
        List<T> allAbsent = owners;
        int absentPrefix = 0;
        List<T> filtered = null;

        for (final T entity : owners) {
            if (propInfo.getPropValue(entity) == null) {
                if (allAbsent != null) {
                    absentPrefix++;
                    continue;
                }

                if (filtered == null) {
                    filtered = new ArrayList<>();
                }

                filtered.add(entity);
            } else if (allAbsent != null) {
                if (absentPrefix > 0) {
                    filtered = new ArrayList<>(allAbsent.subList(0, absentPrefix));
                }

                allAbsent = null;
            }
        }

        if (allAbsent != null) {
            loadJoinEntities(allAbsent, joinEntityPropName, selection);
        } else if (filtered != null) {
            loadJoinEntities(filtered, joinEntityPropName, selection);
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
     *                            If {@code null} or empty, no associations are loaded after argument validation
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

        // Every name is checked first (see checkJoinEntityPropNamesIfAbsent): an invalid one failed once the joins of the names
        // before it had been loaded.
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entity, joinEntityPropNames);

        if (absentJoinEntityPropNames.size() > 1) {
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : absentJoinEntityPropNames) {
                    loadJoinEntitiesIfAbsent(entity, joinEntityPropName);
                }
            });
            return;
        }

        if (!absentJoinEntityPropNames.isEmpty()) {
            loadJoinEntitiesIfAbsent(entity, absentJoinEntityPropNames.getFirst());
        }
    }

    /**
     * Loads multiple join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getPartiallyLoadedUser();
     * // Load missing join entities in parallel
     * userDao.loadJoinEntitiesIfAbsent(user, Arrays.asList("orders", "addresses", "reviews"), true);
     * }</pre>
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
            final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
            if (distinctPropNames.isEmpty()) {
                return;
            }
            loadJoinEntitiesIfAbsent(entity, distinctPropNames, executor());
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
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @Beta
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(executor, cs.executor);

        // Validate every name before dispatching any task. Rejecting a bad name part-way through the (lazy) dispatch would
        // throw while the tasks already submitted keep running un-awaited and may still write the entity after the caller
        // has seen the failure.
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, entity, joinEntityPropNames);

        if (absentJoinEntityPropNames.isEmpty()) {
            return;
        }

        JoinTasks.load(this, absentJoinEntityPropNames, executor, name -> loadJoinEntitiesIfAbsent(entity, name));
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
     *                            If {@code null} or empty, no associations are loaded after argument validation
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
        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return;
        }

        // Every name is checked first (see checkJoinEntityPropNamesIfAbsent), also with no entities: an invalid one failed once
        // the joins of the names before it had been loaded, or passed unchecked when there was nothing to load.
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, owners, distinctPropNames);

        if (absentJoinEntityPropNames.size() > 1) {
            JoinTasks.runPinned(this, () -> {
                for (final String joinEntityPropName : absentJoinEntityPropNames) {
                    loadJoinEntitiesIfAbsent(owners, joinEntityPropName);
                }
            });
            return;
        }

        if (!absentJoinEntityPropNames.isEmpty()) {
            loadJoinEntitiesIfAbsent(owners, absentJoinEntityPropNames.getFirst());
        }
    }

    /**
     * Loads multiple join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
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
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException,
            UncheckedInterruptedException {
        if (inParallel) {
            final Collection<String> distinctPropNames = JoinEntityReadOps.snapshotJoinEntityPropNames(joinEntityPropNames);
            if (distinctPropNames.isEmpty()) {
                DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
                return;
            }
            loadJoinEntitiesIfAbsent(DaoUtil.snapshotJoinOwners(entities), distinctPropNames, executor());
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
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @Beta
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        final Collection<String> distinctPropNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctPropNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return;
        }

        // Checked before any task runs, also with no entities, as the sequential overload does (see checkJoinEntityPropNamesIfAbsent).
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        final List<String> absentJoinEntityPropNames = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(this, owners, distinctPropNames);

        if (absentJoinEntityPropNames.isEmpty()) {
            return;
        }

        JoinTasks.load(this, absentJoinEntityPropNames, executor, name -> loadJoinEntitiesIfAbsent(owners, name));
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
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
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
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntitiesIfAbsent(final T entity, final boolean inParallel) throws IllegalArgumentException, RejectedExecutionException,
            UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            N.checkArgNotNull(entity, cs.entity);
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
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws SQLException if acquiring a database connection, or selecting or reading the requested joined rows, fails in a join task
     *         (a task's Spring {@code CannotGetJdbcConnectionException} is reported as its {@code SQLException} cause; one with
     *         another cause propagates unconverted)
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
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
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        // loadJoinEntitiesIfAbsent validates non-null elements even when the entity class has no @JoinedBy properties.
        loadJoinEntitiesIfAbsent(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet());
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getPartiallyLoadedUsers();
     * // Load all missing join entities in parallel for better performance
     * userDao.loadAllJoinEntitiesIfAbsent(users, true);
     * }</pre>
     *
     * @param entities the collection of entities for which to load join entities.
     *                 If {@code null} or empty, no associations are loaded after argument validation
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final boolean inParallel) throws IllegalArgumentException,
            RejectedExecutionException, UncheckedSQLException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        if (inParallel) {
            loadAllJoinEntitiesIfAbsent(DaoUtil.snapshotJoinOwners(entities), executor());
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
     *                 If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *        {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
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
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     */
    @SuppressWarnings("deprecation")
    @Beta
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, SQLException, UnsupportedOperationException, UncheckedInterruptedException {
        N.checkArgNotNull(executor, cs.executor);

        final List<T> owners = DaoUtil.snapshotJoinOwners(entities);
        if (owners.isEmpty()) {
            return;
        }

        // loadJoinEntitiesIfAbsent validates non-null elements even when the entity class has no @JoinedBy properties.
        loadJoinEntitiesIfAbsent(owners, DaoUtil.getEntityJoinInfo(targetDaoInterface(), targetEntityClass(), targetTableName()).keySet(), executor);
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

    private static JoinInfo checkJoinEntityPropName(final Class<?> daoInterface, final Class<?> entityClass, final String tableName,
            final String joinEntityPropName) throws IllegalArgumentException {
        N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);
        return JoinInfo.getPropJoinInfo(daoInterface, entityClass, tableName, joinEntityPropName);
    }

    // Even a Set or singleton can change during the parent query or before a stream is consumed.
    // Validate the snapshot used for projection and loading, reading the caller's collection once.
    static Collection<Class<?>> distinctJoinEntityClasses(final Collection<Class<?>> joinEntityClasses) {
        final Collection<Class<?>> snapshot = DaoUtil.distinctSnapshot(joinEntityClasses);
        N.checkElementNotNull(snapshot, cs.joinEntityClasses);
        return snapshot;
    }

    // Routing, key getters and executor callbacks must all use the names we validated.
    // WHY: a join property name listed more than once was loaded (or deleted) once per occurrence, and an Executor overload
    // ran one task per occurrence, two tasks then writing the same property of the same entities concurrently.
    static Collection<String> snapshotJoinEntityPropNames(final Collection<String> names) {
        return DaoUtil.distinctSnapshot(names);
    }

    /**
     * Resolves the class used to validate join property names.
     *
     * @param dao the DAO that declares the join
     * @param fallbackEntity an owner of the join property
     * @return the DAO's entity class, falling back to the owner's runtime class if the DAO reports none
     */
    @SuppressWarnings("deprecation")
    static Class<?> resolveEntityClass(final JoinEntityBase<?, ?> dao, final Object fallbackEntity) {
        final Class<?> targetEntityClass = dao.targetEntityClass();
        return targetEntityClass != null ? targetEntityClass : fallbackEntity.getClass();
    }

    static PropInfo checkCanonicalPropInfo(final Class<?> cls, final String joinEntityPropName) throws IllegalArgumentException {
        return checkCanonicalPropInfo(ParserUtil.getBeanInfo(cls), joinEntityPropName);
    }

    static PropInfo checkCanonicalPropInfo(final BeanInfo beanInfo, final String joinEntityPropName) throws IllegalArgumentException {
        final PropInfo propInfo = beanInfo.getPropInfo(joinEntityPropName);

        // BeanInfo.getPropInfo matches case-insensitively and ignores underscores; join property lookup requires the exact canonical property name.
        if (propInfo == null || !propInfo.name.equals(joinEntityPropName)) {
            throw new IllegalArgumentException(
                    "No property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(beanInfo.clazz));
        }

        return propInfo;
    }

    /**
     * Single-entity counterpart of {@link #checkJoinEntityPropNamesIfAbsent(JoinEntityBase, Collection, Collection)} that avoids
     * allocating a wrapper collection around {@code entity} and deduplicates repeated property names.
     *
     * @param dao the DAO used to load joins
     * @param entity the owner whose properties are inspected
     * @param joinEntityPropNames the requested property names
     * @return distinct names of null join properties in first-seen order
     * @throws IllegalArgumentException if a name is {@code null}, empty or unknown, a missing property is not a join,
     *         or a missing association requires a disallowed join key
     */
    @SuppressWarnings("deprecation")
    static List<String> checkJoinEntityPropNamesIfAbsent(final JoinEntityBase<?, ?> dao, final Object entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException {
        final Collection<String> distinctNames = snapshotJoinEntityPropNames(joinEntityPropNames);
        if (distinctNames.isEmpty()) {
            return List.of();
        }
        final Class<?> targetEntityClass = dao.targetEntityClass();
        final Class<?> cls = targetEntityClass != null ? targetEntityClass : entity.getClass();
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(cls);
        final List<String> absentJoinEntityPropNames = new ArrayList<>(distinctNames.size());
        List<JoinInfo> absentJoins = null;
        boolean joinMetadataLoaded = false;
        Class<?> daoInterface = null;
        String tableName = null;

        for (final String joinEntityPropName : distinctNames) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

            final PropInfo propInfo = checkCanonicalPropInfo(beanInfo, joinEntityPropName);

            if (propInfo.getPropValue(entity) == null) {
                if (!joinMetadataLoaded) {
                    daoInterface = dao.targetDaoInterface();
                    tableName = dao.targetTableName();
                    joinMetadataLoaded = true;
                }

                final JoinInfo joinInfo = checkJoinEntityPropName(daoInterface, targetEntityClass, tableName, joinEntityPropName);
                if (joinInfo != null) {
                    if (absentJoins == null) {
                        absentJoins = new ArrayList<>(distinctNames.size());
                    }
                    absentJoins.add(joinInfo);
                }

                absentJoinEntityPropNames.add(joinEntityPropName);
            }
        }

        // Validate keys only after every property name passes, so a key error never masks a bad name.
        if (absentJoins != null) {
            for (final JoinInfo joinInfo : absentJoins) {
                joinInfo.checkJoinKeys(entity);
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
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null}, a name breaks these rules,
     *         or a missing association requires a disallowed join key
     */
    @SuppressWarnings("deprecation")
    static List<String> checkJoinEntityPropNamesIfAbsent(final JoinEntityBase<?, ?> dao, final Collection<?> entities,
            final Collection<String> joinEntityPropNames) throws IllegalArgumentException {
        final Collection<String> distinctNames = snapshotJoinEntityPropNames(joinEntityPropNames);

        if (distinctNames.isEmpty()) {
            DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
            return List.of();
        }

        final Class<?> targetEntityClass = dao.targetEntityClass();
        if (N.isEmpty(entities)) {
            // WHY: a DAO without an entity class (a DAO double) has its names resolved against the entities' class, as by
            // resolveEntityClass; with no entities there is no class to check them against, so only their emptiness is checked.
            final BeanInfo entityBeanInfo = targetEntityClass == null ? null : ParserUtil.getBeanInfo(targetEntityClass);

            for (final String joinEntityPropName : distinctNames) {
                N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

                if (entityBeanInfo != null) {
                    checkCanonicalPropInfo(entityBeanInfo, joinEntityPropName);
                }
            }

            return List.of();
        }

        final Object first = DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
        final Class<?> cls = targetEntityClass != null ? targetEntityClass : first.getClass();
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(cls);
        final List<String> absentJoinEntityPropNames = new ArrayList<>(distinctNames.size());
        final List<?> entityList = entities instanceof final List<?> list ? list : null;
        record AbsentJoin(JoinInfo join, PropInfo property, int firstAbsentIndex) {
        }
        List<AbsentJoin> absentJoins = null;
        boolean joinMetadataLoaded = false;
        Class<?> daoInterface = null;
        String tableName = null;

        for (final String joinEntityPropName : distinctNames) {
            N.checkArgNotEmpty(joinEntityPropName, cs.joinEntityPropName);

            final PropInfo propInfo = checkCanonicalPropInfo(beanInfo, joinEntityPropName);

            if (entityList != null) {
                for (int i = 0, size = entityList.size(); i < size; i++) {
                    if (propInfo.getPropValue(entityList.get(i)) == null) {
                        if (!joinMetadataLoaded) {
                            daoInterface = dao.targetDaoInterface();
                            tableName = dao.targetTableName();
                            joinMetadataLoaded = true;
                        }

                        final JoinInfo joinInfo = checkJoinEntityPropName(daoInterface, targetEntityClass, tableName, joinEntityPropName);
                        if (joinInfo != null) {
                            if (absentJoins == null) {
                                absentJoins = new ArrayList<>(distinctNames.size());
                            }
                            absentJoins.add(new AbsentJoin(joinInfo, propInfo, i));
                        }

                        absentJoinEntityPropNames.add(joinEntityPropName);
                        break;
                    }
                }
            } else {
                for (final Object entity : entities) {
                    if (propInfo.getPropValue(entity) == null) {
                        if (!joinMetadataLoaded) {
                            daoInterface = dao.targetDaoInterface();
                            tableName = dao.targetTableName();
                            joinMetadataLoaded = true;
                        }

                        checkJoinEntityPropName(daoInterface, targetEntityClass, tableName, joinEntityPropName);

                        absentJoinEntityPropNames.add(joinEntityPropName);
                        break;
                    }
                }
            }
        }

        if (entityList != null) {
            // Resume from each property's first absent index so leading non-null entities are not scanned twice.
            if (absentJoins != null) {
                for (final AbsentJoin absent : absentJoins) {
                    absent.join.checkJoinKeys(entityList.get(absent.firstAbsentIndex));
                    for (int i = absent.firstAbsentIndex + 1, size = entityList.size(); i < size; i++) {
                        final Object entity = entityList.get(i);
                        if (absent.property.getPropValue(entity) == null) {
                            absent.join.checkJoinKeys(entity);
                        }
                    }
                }
            }
        } else if (!absentJoinEntityPropNames.isEmpty()) {
            DaoUtil.checkMissingJoinKeys(dao, absentJoinEntityPropNames, entities);
        }

        return absentJoinEntityPropNames;
    }
}
