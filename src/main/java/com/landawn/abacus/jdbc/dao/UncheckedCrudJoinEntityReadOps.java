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
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.util.u.Optional;

/**
 * Unchecked-exception variant that combines read-side CRUD-by-ID operations with join entity loading,
 * throwing {@link UncheckedSQLException} instead of {@link SQLException}.
 * It extends {@link UncheckedJoinEntityReadOps} and {@link CrudJoinEntityReadOps}, redeclaring
 * the read/load methods to narrow the declared exception from {@code SQLException} to {@code UncheckedSQLException}.
 *
 * <p>This interface enables efficient loading of related entities when retrieving data by ID,
 * making it ideal for entities with complex relationships that need to be fetched together.
 * A {@code null} or empty source-property selection loads all default source properties; a restricted selection
 * also includes the required source join keys.</p>
 *
 * <p>Join entities are populated <i>in place</i>: the loaded related entities are set directly onto the
 * corresponding {@code @JoinedBy} properties of the entity instance returned by each {@code get},
 * {@code getOrNull}, and {@code batchGet} method. When a method accepts a collection of join entity classes,
 * a {@code null} or empty collection results in no join entities being loaded, and a class listed more than once is
 * loaded once. Reads capture the selected classes and columns before querying the parent. Joined
 * batch reads also retain the requested IDs across routing callbacks. These snapshots are shallow.
 * Keep mutable ID values stable throughout the call. All requested keys are checked before
 * loading the first batch of associations.</p>
 *
 * <p>Joined reads transfer JDBC handles from built-in parent and child mappers when the result is delivered.
 * If loading a join fails, handles in rows that could not be delivered are released. Custom mappers and
 * type handlers remain responsible for the resources they supply.</p>
 *
 * <p>When joins are requested, the helper bypasses result caches for the parent lookup and the
 * assembled result. This keeps the in-place changes isolated from a cached parent and lets the
 * next call see changes in the related tables. See {@link JdbcUtil#openDaoCacheScope()}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends UncheckedCrudDao<User, Long, UserDao>,
 *         UncheckedCrudJoinEntityHelper<User, Long, UserDao> {
 * }
 *
 * static User loadUser(UserDao dao, long id) {
 *     // Project the user's name and load both requested relationships.
 *     return dao.get(id, List.of("id", "name"), List.of(Order.class, UserProfile.class)).orElseThrow();
 * }
 *
 * static List<User> loadOrders(UserDao dao, List<Long> ids) {
 *     return dao.batchGet(ids, Order.class);
 * }
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <ID> the ID type of the entity
 * @param <TD> the self-referencing DAO interface type, bounded by {@link UncheckedDaoBase}, that owns this helper;
 *             the DAO must also implement {@link UncheckedCrudReadOps} (read-only CRUD DAOs qualify)
 * @see UncheckedJoinEntityHelper
 * @see UncheckedCrudDao
 * @see CrudJoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@SuppressWarnings("RedundantThrows")
sealed interface UncheckedCrudJoinEntityReadOps<T, ID, TD extends UncheckedDaoBase<T, TD>> extends UncheckedJoinEntityReadOps<T, TD>,
        CrudJoinEntityReadOps<T, ID, TD> permits UncheckedCrudJoinEntityHelper, UncheckedReadOnlyCrudJoinEntityHelper {

    /**
     * Retrieves an entity by its ID and loads the specified type of join entities.
     * Only the join properties of the specified class will be loaded; if multiple properties in the entity
     * class are joined to that type, all of them are loaded. The loaded related entities are populated in
     * place on the returned entity instance.
     *
     * @param id the entity ID to retrieve
     * @param joinEntityClass the class of the join entities to load
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *         or selected result columns cannot be mapped to the entity type, or, when a matching record is found,
     *         if no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#get(java.lang.Object,java.lang.Class)">Example for CrudJoinEntityHelper.get</a>
     */
    @Beta
    @Override
    default Optional<T> get(final ID id, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, joinEntityClass));
    }

    /**
     * Retrieves an entity by its ID and optionally loads all join entities.
     * When {@code includeAllJoinEntities} is {@code true}, all fields annotated with {@code @JoinedBy} are
     * populated in place on the returned entity; when {@code false}, no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return an Optional containing the entity with join entities loaded as specified, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or selected result columns cannot be mapped to the entity type,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#get(java.lang.Object,boolean)">Example for CrudJoinEntityHelper.get</a>
     */
    @Beta
    @Override
    default Optional<T> get(final ID id, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, includeAllJoinEntities));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads the specified type of join entities.
     * This method allows for optimized queries by selecting only needed columns from the main entity.
     * The loaded related entities are populated in place on the returned entity instance.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @return an Optional containing the entity with selected properties and join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or, when a matching record is found, if no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#get(java.lang.Object,java.util.Collection,java.lang.Class)">Example for CrudJoinEntityHelper.get</a>
     */
    @Beta
    @Override
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, joinEntityClass));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads multiple types of join entities.
     * This method provides fine-grained control over what data is loaded from the database.
     * The loaded related entities are populated in place on the returned entity instance; if
     * {@code joinEntityClasses} is {@code null} or empty, no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load
     * @return an Optional containing the entity with selected properties and specified join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null}, or if {@code joinEntityClasses} contains a {@code null} element,
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or, when a matching record is found, if no join property is found for one of the specified types
     *         in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *         map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#get(java.lang.Object,java.util.Collection,java.util.Collection)">Example for CrudJoinEntityHelper.get</a>
     */
    @Beta
    @Override
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, joinEntityClasses));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and optionally loads all join entities.
     * Combines property selection with the option to load all relationships. When
     * {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on the
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *         are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return an Optional containing the entity with selected properties and join entities as specified, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#get(java.lang.Object,java.util.Collection,boolean)">Example for CrudJoinEntityHelper.get</a>
     */
    @Beta
    @Override
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, includeAllJoinEntities));
    }

    /**
     * Retrieves an entity by its ID and loads the specified type of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Class)}. The loaded related entities are
     * populated in place on the returned entity instance.
     *
     * @param id the entity ID to retrieve
     * @param joinEntityClass the class of the join entities to load
     * @return the entity with specified join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *         or selected result columns cannot be mapped to the entity type, or, when a matching record is found,
     *         if no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#getOrNull(java.lang.Object,java.lang.Class)">Example for CrudJoinEntityHelper.getOrNull</a>
     */
    @Beta
    @Override
    default T getOrNull(final ID id, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.getOrNull(id, joinEntityClass);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves an entity by its ID and optionally loads all join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, boolean)}. When {@code includeAllJoinEntities}
     * is {@code true}, the loaded entities are populated in place on the returned entity; when {@code false},
     * no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return the entity with join entities loaded as specified, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or selected result columns cannot be mapped to the entity type,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#getOrNull(java.lang.Object,boolean)">Example for CrudJoinEntityHelper.getOrNull</a>
     */
    @Beta
    @Override
    default T getOrNull(final ID id, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.getOrNull(id, includeAllJoinEntities);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads the specified type of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, Class)}. The loaded related
     * entities are populated in place on the returned entity instance.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @return the entity with selected properties and join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or, when a matching record is found, if no join property of the specified type is found in the entity class,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#getOrNull(java.lang.Object,java.util.Collection,java.lang.Class)">Example for CrudJoinEntityHelper.getOrNull</a>
     */
    @Beta
    @Override
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.getOrNull(id, sourceSelectPropNames, joinEntityClass);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads multiple types of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, Collection)}. The loaded related
     * entities are populated in place on the returned entity; if {@code joinEntityClasses} is {@code null} or
     * empty, no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load
     * @return the entity with selected properties and specified join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null}, or if {@code joinEntityClasses} contains a {@code null} element,
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or, when a matching record is found, if no join property is found for one of the specified types
     *         in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *         map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#getOrNull(java.lang.Object,java.util.Collection,java.util.Collection)">Example for CrudJoinEntityHelper.getOrNull</a>
     */
    @Beta
    @Override
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.getOrNull(id, sourceSelectPropNames, joinEntityClasses);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves an entity by its ID with only selected properties and optionally loads all join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, boolean)}. When
     * {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on the
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *         otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *         are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return the entity with selected properties and join entities as specified, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *         or selected result columns cannot be mapped to the entity type,
     *         or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#getOrNull(java.lang.Object,java.util.Collection,boolean)">Example for CrudJoinEntityHelper.getOrNull</a>
     */
    @Beta
    @Override
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.getOrNull(id, sourceSelectPropNames, includeAllJoinEntities);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves multiple entities by their IDs and loads the specified type of join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on
     * each returned entity.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param joinEntityClass the class of the join entities to load for each entity
     * @return matching entities with the specified join entities loaded. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or, when matching records are found, if no join property of the specified type is found in the
     *         entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *         map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.lang.Class)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, null, joinEntityClass, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs and optionally loads all join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. When {@code includeAllJoinEntities} is {@code true}, the
     * loaded entities are populated in place on each returned entity; when {@code false}, no join entities
     * are loaded.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return matching entities with join entities loaded as specified. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,boolean)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, null, includeAllJoinEntities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads the specified join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on
     * each returned entity.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load for each entity
     * @return matching entities with selected properties and join entities loaded. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *         or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or, when matching records are found, if no join property of the specified type is found in the
     *         entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *         map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,java.lang.Class)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, joinEntityClass, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads multiple types of join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on each
     * returned entity; if {@code joinEntityClasses} is {@code null} or empty, no join entities are loaded.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load for each entity
     * @return matching entities with selected properties and specified join entities loaded. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element,
     *         or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or, when matching records are found, if no join property is found for one of the specified types
     *         in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for
     *         a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,java.util.Collection)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, joinEntityClasses, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and optionally loads all join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. When {@code includeAllJoinEntities} is {@code true}, the
     * loaded entities are populated in place on each returned entity; when {@code false}, no join entities
     * are loaded.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *         are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @return matching entities with selected properties and join entities as specified. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,boolean)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, includeAllJoinEntities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads the specified join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * The loaded related entities are populated in place on each returned entity.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load for each entity
     * @param batchSize maximum number of distinct, matchable IDs per parent query and maximum number
     *         of returned parents passed to a join loader at once
     * @return matching entities with selected properties and join entities loaded. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null}, or {@code batchSize} is not positive,
     *         or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or, when matching records are found, if no join property of the specified type is found in the
     *         entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *         map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,java.lang.Class,int)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.batchGet(ids, sourceSelectPropNames, joinEntityClass, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads multiple types of join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * The loaded related entities are populated in place on each returned entity; if {@code joinEntityClasses}
     * is {@code null} or empty, no join entities are loaded.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load for each entity
     * @param batchSize maximum number of distinct, matchable IDs per parent query and maximum number
     *         of returned parents passed to a join loader at once
     * @return matching entities with selected properties and specified join entities loaded. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element,
     *         or if {@code batchSize} is not positive,
     *         or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or, when matching records are found, if no join property is found for one of the specified types
     *         in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for
     *         a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,java.util.Collection,int)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.batchGet(ids, sourceSelectPropNames, joinEntityClasses, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and optionally loads all join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * When {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on each
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * @param ids the collection of IDs to retrieve; if {@code null} or empty, an empty list is returned after argument validation
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *         If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *         otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *         are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *         if {@code false}, no join entities are loaded
     * @param batchSize maximum number of distinct, matchable IDs per parent query and maximum number
     *         of returned parents passed to a join loader at once
     * @return matching entities with selected properties and join entities as specified. The order may differ from the input order.
     *         Duplicate input IDs are treated as one. When different IDs select the same row in separate batches,
     *         the row is returned once if all ID properties are selected and their mapping can be verified.
     *         Otherwise it can appear once per matching batch.
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *         or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *         (also for empty {@code ids}),
     *         or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *         annotation of the entity class is invalid (also for empty {@code ids}),
     *         or if a single-column ID is not a scalar, composite IDs mix representations,
     *         or the IDs otherwise violate the
     *         <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">ID rules for batchGet</a>,
     *         or selected result columns cannot be mapped to the entity type,
     *         or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if a JDBC operation fails or a connection failure has a translated SQL cause
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     * @see <a href="CrudJoinEntityHelper.html#batchGet(java.util.Collection,java.util.Collection,boolean,int)">Example for CrudJoinEntityHelper.batchGet</a>
     */
    @Beta
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudJoinEntityReadOps.super.batchGet(ids, sourceSelectPropNames, includeAllJoinEntities, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }
}
