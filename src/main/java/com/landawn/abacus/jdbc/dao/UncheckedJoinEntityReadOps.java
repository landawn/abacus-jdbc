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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.condition.Condition;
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
 * are caller-owned and must be closed. Overloads taking several property names validate every name before
 * loading any association, including when the input collection is empty. An unconditional load requires
 * a {@code @JoinedBy} property. A conditional load requires an existing property and checks its join
 * mapping only when at least one entity needs the association.</p>
 *
 * <p>Join loads apply the same column expression rules as ordinary reads. The loader rejects SQL
 * comments outside quoted text when it builds a query. A load that needs no query checks for
 * blank names without connecting to the database to interpret dialect-specific syntax.</p>
 *
 * <p>JDBC handles (such as a {@code Blob}) read for parents and children are transferred to the caller or released as
 * described in {@link JoinEntityReadOps}.</p>
 *
 * <p>When joins are requested, the built-in find and list methods bypass result caches for the
 * parent lookup and the assembled result. An explicit load into an existing entity still modifies
 * the supplied instance. See {@link com.landawn.abacus.jdbc.JdbcUtil#openDaoCacheScope()}.</p>
 *
 * <p>When a load targets multiple properties by name or by class, it checks all required
 * keys before populating any of them. Materialized reads check the complete parent list. A stream checks
 * one batch at a time. Database or mapping failures can still leave earlier associations
 * populated. Inside a transaction on the DAO's data source (or when transaction ownership cannot be determined or
 * {@code dataSource()} returns {@code null}), parallel loaders run on the calling thread so they can see uncommitted
 * writes. Otherwise they run on the executor. A class or property name listed more than once in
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
 * The {@link Executor} and {@code inParallel = true} overloads translate it like an unchecked DAO, whichever DAO runs their tasks.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO interface type, bounded by {@link UncheckedDaoBase}, that owns this helper
 *
 * @see JoinEntityReadOps
 * @see UncheckedJoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings("RedundantThrows")
sealed interface UncheckedJoinEntityReadOps<T, TD extends UncheckedDaoBase<T, TD>> extends JoinEntityReadOps<T, TD>
        permits UncheckedJoinEntityHelper, UncheckedCrudJoinEntityReadOps, UncheckedReadOnlyJoinEntityHelper {

    /**
     * Finds the first entity that matches the specified condition and loads the specified type of join entities.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property of the specified type exists in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findFirst(java.util.Collection,java.lang.Class,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findFirst</a>
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findFirst(sourceSelectPropNames, joinEntityClass, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Finds the first entity that matches the specified condition and loads multiple types of join entities.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *         If {@code null} or empty, no join entities are loaded and the matched entity is returned as-is
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findFirst(java.util.Collection,java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findFirst</a>
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findFirst(sourceSelectPropNames, joinEntityClasses, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Finds the first entity that matches the specified condition, optionally loading all join entities.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findFirst(java.util.Collection,boolean,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findFirst</a>
     */
    @Override
    default Optional<T> findFirst(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findFirst(sourceSelectPropNames, includeAllJoinEntities, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Finds the only entity that matches the specified condition and loads the specified type of join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property of the specified type exists in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findOnlyOne(java.util.Collection,java.lang.Class,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findOnlyOne</a>
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findOnlyOne(sourceSelectPropNames, joinEntityClass, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Finds the only entity that matches the specified condition and loads multiple types of join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *         If {@code null} or empty, no join entities are loaded and the matched entity is returned as-is
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findOnlyOne(java.util.Collection,java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findOnlyOne</a>
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findOnlyOne(sourceSelectPropNames, joinEntityClasses, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Finds the only entity that matches the specified condition, optionally loading all join entities.
     * Throws an exception if more than one entity matches the condition.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return an {@code Optional} containing the only matching entity with join entities loaded, or empty if no match
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the condition
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#findOnlyOne(java.util.Collection,boolean,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.findOnlyOne</a>
     */
    @Override
    default Optional<T> findOnlyOne(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.findOnlyOne(sourceSelectPropNames, includeAllJoinEntities, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves a list of entities that match the specified condition and loads the specified type of join entities for each.
     * For result sets larger than {@link com.landawn.abacus.jdbc.JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @param cond the condition to match
     * @return a list of entities matching the condition with the specified join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClass} or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property of the specified type exists in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#list(java.util.Collection,java.lang.Class,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.list</a>
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.list(sourceSelectPropNames, joinEntityClass, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves a list of entities that match the specified condition and loads multiple types of join entities for each.
     * For result sets larger than {@link com.landawn.abacus.jdbc.JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load.
     *         If {@code null} or empty, no join entities are loaded and the matched entities are returned as-is
     * @param cond the condition to match
     * @return a list of entities matching the condition with the specified join entities loaded
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element, or {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a matching entity is found and no join property exists for one of the specified types in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#list(java.util.Collection,java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.list</a>
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.list(sourceSelectPropNames, joinEntityClasses, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves a list of entities that match the specified condition, optionally loading all join entities.
     * For result sets larger than {@link com.landawn.abacus.jdbc.JdbcUtil#DEFAULT_BATCH_SIZE}, the join-entity loading is performed in batches.
     * This is a beta API and may change in a future release.
     *
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default properties of the main entity are selected; when non-empty,
     *         required source join-key properties are included automatically when {@code includeAllJoinEntities} is {@code true}
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @param cond the condition to match
     * @return a list of entities matching the condition with join entities loaded as specified
     * @throws IllegalArgumentException if {@code cond} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#list(java.util.Collection,boolean,com.landawn.abacus.query.condition.Condition)">Example for JoinEntityHelper.list</a>
     */
    @Beta
    @Override
    default List<T> list(final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            return JoinEntityReadOps.super.list(sourceSelectPropNames, includeAllJoinEntities, cond);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities of the specified type for a single entity.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *         specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.lang.Class)">Example for JoinEntityHelper.loadJoinEntities</a>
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
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *         specified type is found in the entity class,
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.lang.Class,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    default void loadJoinEntities(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entity, joinEntityClass, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities of the specified type for a collection of entities.
     * If multiple properties in the entity class are joined to the specified type, all of them will be loaded.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.lang.Class)">Example for JoinEntityHelper.loadJoinEntities</a>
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
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityClass} and {@code joinSelectPropNames}
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.lang.Class,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entities, joinEntityClass, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities for a single entity by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code joinEntityPropName} is {@code null} or empty, or if the
     *         {@code joinEntityPropName} does not exist or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.lang.String)">Example for JoinEntityHelper.loadJoinEntities</a>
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
     * and populates the specified property in the entity.</p>
     *
     * <p>The implementation handles collection, map, and scalar properties. Every invocation replaces
     * the current property value: no match is represented by an empty collection or map, or by
     * {@code null} for a scalar property. A map-valued join supports at most one matching row and
     * stores it under the source entity's join key.</p>
     *
     * @param entity the entity for which to load join entities. Must not be {@code null}
     * @param joinEntityPropName the property name of the join entities to load. Must be the exact (case- and
     *         underscore-sensitive) name of a property of the DAO's entity class that is
     *         annotated with {@code @JoinedBy}
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically.
     *         This parameter is useful for performance optimization when only
     *         specific fields are needed
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code joinEntityPropName} is {@code null} or empty, or if the
     *         {@code joinEntityPropName} does not exist or is not properly annotated with {@code @JoinedBy},
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.lang.String,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    void loadJoinEntities(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Loads join entities for a collection of entities by property name.
     * The property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * @param entities the collection of entities for which to load join entities. If {@code null} or empty, this method returns
     *         after checking {@code joinEntityPropName}
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty, or if the {@code joinEntityPropName} does not exist or is not
     *         properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.lang.String)">Example for JoinEntityHelper.loadJoinEntities</a>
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
     *   <li>A batch of up to {@link com.landawn.abacus.jdbc.JdbcUtil#DEFAULT_BATCH_SIZE} parents normally needs one query.</li>
     *   <li>Ambiguous keys may need a query per distinct key. If only some parents match, the loader
     *       can also check unmatched text, binary, temporal and custom scalar keys in groups,
     *       splitting a group only when a row matches.</li>
     *   <li>Selecting fewer properties via {@code joinSelectPropNames} can significantly improve performance</li>
     * </ul>
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropName} and {@code joinSelectPropNames}
     * @param joinEntityPropName the property name of the join entities to load. Must be the exact (case- and
     *         underscore-sensitive) name of a property of the DAO's entity class that is
     *         annotated with {@code @JoinedBy}
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically.
     *         Specifying only needed properties can significantly improve query
     *         performance and reduce memory usage
     * @throws IllegalArgumentException if {@code joinEntityPropName} is {@code null} or empty, or if the {@code joinEntityPropName} does not exist or is not
     *         properly annotated with {@code @JoinedBy},
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.lang.String,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    void loadJoinEntities(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException;

    /**
     * Loads multiple join entities for a single entity by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *         does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entity, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a single entity with optional parallel execution.
     * When parallel execution is enabled, join entities are loaded concurrently for better performance.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *         does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.util.Collection,boolean)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Beta
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entity, joinEntityPropNames, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a single entity using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any of the {@code joinEntityPropNames}
     *         is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.lang.Object,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Beta
    @Override
    default void loadJoinEntities(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entity, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities by property names.
     * Each property name must correspond to a field annotated with {@code @JoinedBy}.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entities, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.util.Collection,boolean)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Beta
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entities, joinEntityPropNames, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading multiple join entity types.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any of the
     *         {@code joinEntityPropNames} is {@code null}, empty, does not exist, or is not properly annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntities(java.util.Collection,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadJoinEntities</a>
     */
    @Beta
    @Override
    default void loadJoinEntities(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntities(entities, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity.
     * This method loads all properties annotated with {@code @JoinedBy} in the entity class, populating them in place.
     *
     * @param entity the entity for which to load all join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.lang.Object)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Override
    default void loadAllJoinEntities(final T entity) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entity);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity with optional parallel execution.
     * When parallel execution is enabled, all join entities are loaded concurrently for better performance.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entity the entity for which to load all join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.lang.Object,boolean)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntities(final T entity, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entity, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading all join entities.
     *
     * @param entity the entity for which to load all join entities
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.lang.Object,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntities(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entity, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities.
     * This method loads all properties annotated with {@code @JoinedBy} in the entity class for each entity,
     * populating them in place. If {@code entities} is {@code null} or empty, no associations are loaded after argument validation.
     *
     * @param entities the collection of entities for which to load all join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.util.Collection)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Override
    default void loadAllJoinEntities(final Collection<T> entities) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entities);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities with optional parallel execution.
     * When parallel execution is enabled, the join properties are loaded concurrently, one task per property name.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entities the collection of entities for which to load all join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.util.Collection,boolean)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntities(final Collection<T> entities, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entities, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities using a custom executor for parallel execution.
     * This method provides fine-grained control over the threading behavior when loading all join entities.
     *
     * @param entities the collection of entities for which to load all join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntities(java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadAllJoinEntities</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntities(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntities(entities, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities of the specified type for a single entity only if the corresponding join properties are currently {@code null}.
     * If multiple properties in the entity class are joined to the specified type, only those whose value is {@code null} are loaded.
     * This method is useful for lazy loading scenarios.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *         specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.lang.Class)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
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
     * When the DAO omits its entity class, join discovery uses the runtime class of the owner.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} or {@code joinEntityClass} is {@code null}, or if no join property of the
     *         specified type is found in the entity class,
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.lang.Class,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entity, joinEntityClass, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities of the specified type for a collection of entities only if the corresponding join properties are currently {@code null}.
     * For each join property in the entity class joined to the specified type, only entities whose value for that property is {@code null}
     * will have their join entities loaded.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param joinEntityClass the class of the join entities to load
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.lang.Class)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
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
     * When the DAO omits its entity class, join discovery uses the runtime class of the first owner.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityClass} and {@code joinSelectPropNames}
     * @param joinEntityClass the class of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code entities} is not empty and no join property of the specified type is found in the entity class,
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.lang.Class,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Class<?> joinEntityClass, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entities, joinEntityClass, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities for a single entity by property name only if the property is currently {@code null}.
     * This method is useful for lazy loading specific join properties.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is currently {@code null}
     *         and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.lang.String)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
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
     * @param entity the entity for which to load join entities
     * @param joinEntityPropName the property name of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if {@code joinEntityPropName} is {@code null} or empty,
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is currently {@code null}
     *         and is not annotated with {@code @JoinedBy},
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.lang.String,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entity, joinEntityPropName, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads join entities for a collection of entities by property name only if the property is currently {@code null}.
     * Only entities with {@code null} values for the specified property will have their join entities loaded.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after validating {@code joinEntityPropName}
     * @param joinEntityPropName the property name of the join entities to load
     * @throws IllegalArgumentException if {@code entities} contains {@code null},
     *         if {@code joinEntityPropName} is {@code null} or empty,
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or that property is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.lang.String)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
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
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after validating {@code joinEntityPropName} and {@code joinSelectPropNames}
     * @param joinEntityPropName the property name of the join entities to load
     * @param joinSelectPropNames the properties (columns) to be selected from the join entities.
     *         If {@code null} or empty, all default properties of the join entities are selected; when non-empty,
     *         required join-key properties are included automatically
     * @throws IllegalArgumentException if {@code entities} contains {@code null},
     *         if {@code joinEntityPropName} is {@code null} or empty,
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or that property is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *         or a column expression in a requested join query contains a SQL comment,
     *         or {@code joinSelectPropNames} contains a {@code null}, empty or blank property name (checked up front,
     *         also when no join entities are to be loaded),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.lang.String,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final String joinEntityPropName, final Collection<String> joinSelectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entities, joinEntityPropName, joinSelectPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a single entity by property names only if they are currently {@code null}.
     * Only properties with {@code null} values will have their join entities loaded.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *         is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entity, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if any of the {@code joinEntityPropNames} is {@code null}, empty,
     *         is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.util.Collection,boolean)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entity, joinEntityPropNames, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a single entity only if they are currently {@code null},
     * using a custom executor for parallel execution.
     * Every property name is checked before any task is submitted (to be non-empty, to be the exact name of a property of the
     * DAO's entity class, and, if the property is currently {@code null}, to be annotated with {@code @JoinedBy}), so an invalid
     * name fails without starting any load.
     *
     * @param entity the entity for which to load join entities
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null}, or if any of the
     *         {@code joinEntityPropNames} is {@code null} or empty or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is currently {@code null} and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.lang.Object,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final T entity, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entity, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities by property names only if they are currently {@code null}.
     * Only properties with {@code null} values will have their join entities loaded.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null} or empty
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.util.Collection)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entities, joinEntityPropNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if any of the {@code joinEntityPropNames} is {@code null} or empty
     *         or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.util.Collection,boolean)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entities, joinEntityPropNames, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads multiple join entities for a collection of entities only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, this method returns after checking {@code joinEntityPropNames}
     * @param joinEntityPropNames the property names of the join entities to load. If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code executor} is {@code null}, or if any of the
     *         {@code joinEntityPropNames} is {@code null} or empty or is not the exact name of a property of the DAO's entity class
     *         (names are case- and underscore-sensitive, so a variant such as {@code "ORDERS"} for {@code "orders"} is rejected,
     *         as is a property declared only by a subclass of the DAO's entity class),
     *         or names a property that is {@code null} on at least one entity and is not annotated with {@code @JoinedBy},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadJoinEntitiesIfAbsent(java.util.Collection,java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadJoinEntitiesIfAbsent(final Collection<T> entities, final Collection<String> joinEntityPropNames, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadJoinEntitiesIfAbsent(entities, joinEntityPropNames, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null}.
     * This method checks all properties annotated with {@code @JoinedBy} and loads only those that are {@code null}.
     * When the DAO omits its entity class, join discovery uses the runtime class of the owner.
     *
     * @param entity the entity for which to load join entities
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.lang.Object)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity) throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entity);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entity the entity for which to load join entities
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.lang.Object,boolean)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entity, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a single entity only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * @param entity the entity for which to load join entities
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code entity} or {@code executor} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entity), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.lang.Object,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final T entity, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entity, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null}.
     * This method checks all properties annotated with {@code @JoinedBy} and loads only those that are {@code null}.
     * When the DAO omits its entity class, join discovery uses the runtime class of the first owner.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.util.Collection)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities)
            throws IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entities);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null},
     * with optional parallel execution.
     * Inside a transaction on the DAO's data source (or when its {@code dataSource()} returns {@code null}, which disables
     * executor use), the loads run on the calling thread; in a transaction they can see uncommitted writes.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param inParallel if {@code true}, join entities will be loaded in parallel
     * @throws IllegalArgumentException if a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if parallel execution is requested and the executor rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.util.Collection,boolean)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final boolean inParallel)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entities, inParallel);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Loads all join entities for a collection of entities only if they are currently {@code null},
     * using a custom executor for parallel execution.
     *
     * @param entities the collection of entities for which to load join entities.
     *         If {@code null} or empty, no associations are loaded after argument validation
     * @param executor the executor to use for parallel loading; not used inside a transaction on the DAO's data source or when
     *         {@code dataSource()} returns {@code null}, where the joins are loaded on the calling thread
     * @throws IllegalArgumentException if {@code executor} is {@code null},
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property,
     *         or if {@code entities} contains a {@code null} element (rejected before any statement runs)
     * @throws RejectedExecutionException if {@code executor} rejects a join task
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @throws UncheckedInterruptedException if the calling thread is interrupted while waiting for the parallel join tasks to finish.
     *         The wait is not cut short: the exception is thrown once every task has finished (the joins they loaded are set on
     *         the entities), with the thread's interrupt status restored. It is also thrown if a join task itself fails with an
     *         {@code InterruptedException}, which restores the caller's interrupt status only if that task ran on the calling
     *         thread, including through a direct executor.
     *         An earlier failure or a task {@code Error} takes precedence and carries the interruption as a suppressed failure.
     * @see <a href="JoinEntityHelper.html#loadAllJoinEntitiesIfAbsent(java.util.Collection,java.util.concurrent.Executor)">Example for JoinEntityHelper.loadAllJoinEntitiesIfAbsent</a>
     */
    @Beta
    @Override
    default void loadAllJoinEntitiesIfAbsent(final Collection<T> entities, final Executor executor)
            throws IllegalArgumentException, RejectedExecutionException, UncheckedSQLException, UnsupportedOperationException, UncheckedInterruptedException {
        try {
            JoinEntityReadOps.super.loadAllJoinEntitiesIfAbsent(entities, executor);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

}
