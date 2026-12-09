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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.u.Optional;

/**
 * Combines the read-side CRUD-by-ID operations with automatic join entity loading,
 * providing {@code get}/{@code getOrNull}/{@code batchGet} variants that automatically
 * load related entities defined with the {@code @JoinedBy} annotation.
 *
 * <p>The interface handles one-to-one, one-to-many, and many-to-many relationships by loading
 * related entities when retrieving records from the database. Batch lookups load each join property
 * for a batch of parents, avoiding one query per parent. A {@code null} or empty source-property selection
 * loads all default source properties; a restricted selection also includes the required source join keys.</p>
 *
 * <p>Join entities are populated <i>in place</i>: the loaded related entities are set directly onto the
 * corresponding {@code @JoinedBy} properties of the entity instance returned by each {@code get},
 * {@code getOrNull}, and {@code batchGet} method. When a method accepts a collection of join entity classes,
 * a {@code null} or empty collection results in no join entities being loaded, and a class listed more than once is
 * loaded once.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @jakarta.persistence.Entity
 * public class User {
 *     @jakarta.persistence.Id
 *     private Long id;
 *     private String name;
 *
 *     @com.landawn.abacus.annotation.JoinedBy("id=Order.userId")
 *     private List<Order> orders;
 *
 *     @com.landawn.abacus.annotation.JoinedBy("id=UserProfile.userId")
 *     private UserProfile profile;
 *
 *     // many-to-many through join table
 *     @com.landawn.abacus.annotation.JoinedBy({"id=UserRole.userId", "UserRole.roleId=id"})
 *     private List<Role> roles;
 * }
 *
 * public interface UserDao extends CrudDao<User, Long, UserDao>, CrudJoinEntityHelper<User, Long, UserDao> {
 *     // Inherits methods for loading joined entities
 * }
 *
 * // Usage examples:
 * UserDao userDao = JdbcUtil.createDao(UserDao.class, dataSource);
 *
 * // Get user with orders loaded
 * Optional<User> userWithOrders = userDao.get(userId, Order.class);
 *
 * // Get user with multiple join entities loaded
 * Optional<User> userWithAll = userDao.get(userId, Arrays.asList("id", "name"),
 *                                         Arrays.asList(Order.class, UserProfile.class));
 *
 * // Batch get with join entities
 * List<User> users = userDao.batchGet(userIds, Order.class);
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <ID> the ID type of the entity
 * @param <TD> the self-referencing DAO interface type, bounded by {@link DaoBase}, that owns this helper;
 *             the DAO must also implement {@link CrudReadOps} (read-only CRUD DAOs qualify)
 *
 * @see com.landawn.abacus.annotation.JoinedBy
 */
sealed interface CrudJoinEntityReadOps<T, ID, TD extends DaoBase<T, TD>> extends JoinEntityReadOps<T, TD>
        permits CrudJoinEntityHelper, ReadOnlyCrudJoinEntityHelper, UncheckedCrudJoinEntityReadOps {

    /**
     * Retrieves an entity by its ID and loads the specified type of join entities.
     * Only the join properties of the specified class will be loaded; if multiple properties in the entity
     * class are joined to that type, all of them are loaded. The loaded related entities are populated in
     * place on the returned entity instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // User has @JoinedBy orders, profile, and roles
     * // This will only load orders
     * Optional<User> user = userDao.get(userId, Order.class);
     * user.ifPresent(u -> {
     *     assert u.getOrders() != null;   // Orders are loaded
     *     assert u.getProfile() == null;  // Profile is not loaded
     *     assert u.getRoles() == null;    // Roles are not loaded
     * });
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param joinEntityClass the class of the join entities to load
     * @return an Optional containing the entity with join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type, or, when a matching record is found,
     *                                  if no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default Optional<T> get(final ID id, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, joinEntityClass));
    }

    /**
     * Retrieves an entity by its ID and optionally loads all join entities.
     * When {@code includeAllJoinEntities} is {@code true}, all fields annotated with {@code @JoinedBy} are
     * populated in place on the returned entity; when {@code false}, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load user with all related entities
     * Optional<User> user = userDao.get(userId, true);
     * user.ifPresent(u -> {
     *     // All @JoinedBy fields are populated
     *     System.out.println("Orders: " + u.getOrders().size());
     *     System.out.println("Profile: " + u.getProfile());
     *     System.out.println("Roles: " + u.getRoles().size());
     * });
     *
     * // Load user without join entities
     * Optional<User> userOnly = userDao.get(userId, false);
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return an Optional containing the entity with join entities loaded as specified, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default Optional<T> get(final ID id, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, includeAllJoinEntities));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads the specified type of join entities.
     * This method allows for optimized queries by selecting only needed columns from the main entity.
     * The loaded related entities are populated in place on the returned entity instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load only id, name, and email from user, plus all orders
     * Optional<User> user = userDao.get(userId,
     *                                  Arrays.asList("id", "name", "email"),
     *                                  Order.class);
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @return an Optional containing the entity with selected properties and join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or, when a matching record is found, if no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, joinEntityClass));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads multiple types of join entities.
     * This method provides fine-grained control over what data is loaded from the database.
     * The loaded related entities are populated in place on the returned entity instance; if
     * {@code joinEntityClasses} is {@code null} or empty, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load user with minimal fields and specific relations
     * Optional<User> user = userDao.get(userId,
     *     Arrays.asList("id", "name", "status"),
     *     Arrays.asList(Order.class, UserProfile.class));
     * // Orders and UserProfile are loaded, but Roles are not
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load
     * @return an Optional containing the entity with selected properties and specified join entities loaded, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null}, or if {@code joinEntityClasses} contains a {@code null} element,
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or, when a matching record is found, if no join property is found for one of the specified types
     *                                  in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *                                  map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, joinEntityClasses));
    }

    /**
     * Retrieves an entity by its ID with only selected properties and optionally loads all join entities.
     * Combines property selection with the option to load all relationships. When
     * {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on the
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load user with only essential fields but all relationships
     * Optional<User> user = userDao.get(userId,
     *     Arrays.asList("id", "name", "email", "status"),
     *     true);   // Load all @JoinedBy fields
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *                        are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return an Optional containing the entity with selected properties and join entities as specified, or empty if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default Optional<T> get(final ID id, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return Optional.ofNullable(getOrNull(id, sourceSelectPropNames, includeAllJoinEntities));
    }

    /**
     * Retrieves an entity by its ID and loads the specified type of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Class)}. The loaded related entities are
     * populated in place on the returned entity instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.getOrNull(userId, Order.class);
     * if (user != null) {
     *     // Process user with orders loaded
     *     user.getOrders().forEach(order -> processOrder(order));
     * }
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param joinEntityClass the class of the join entities to load
     * @return the entity with specified join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type, or, when a matching record is found,
     *                                  if no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default T getOrNull(final ID id, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(id, cs.id);
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);

        final T result = DaoUtil.getCrudReadOps(this).getOrNull(id);

        if (result != null) {
            loadJoinEntities(result, joinEntityClass);
        }

        return result;
    }

    /**
     * Retrieves an entity by its ID and optionally loads all join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, boolean)}. When {@code includeAllJoinEntities}
     * is {@code true}, the loaded entities are populated in place on the returned entity; when {@code false},
     * no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.getOrNull(userId, true);
     * if (user != null) {
     *     // All @JoinedBy fields are populated
     *     performCompleteUserAnalysis(user);
     * }
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return the entity with join entities loaded as specified, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default T getOrNull(final ID id, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(id, cs.id);

        final T result = DaoUtil.getCrudReadOps(this).getOrNull(id);

        if (result != null && includeAllJoinEntities) {
            loadAllJoinEntities(result);
        }

        return result;
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads the specified type of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, Class)}. The loaded related
     * entities are populated in place on the returned entity instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get user with specific fields and orders
     * User user = userDao.getOrNull(userId, Arrays.asList("id", "name", "email"), Order.class);
     * if (user != null) {
     *     displayUserWithOrders(user);
     * }
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load
     * @return the entity with selected properties and join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} or {@code joinEntityClass} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or, when a matching record is found, if no join property of the specified type is found in the entity class,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(id, cs.id);
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final T result = DaoUtil.getCrudReadOps(this).getOrNull(id, DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass));

        if (result != null) {
            loadJoinEntities(result, joinEntityClass);
        }

        return result;
    }

    /**
     * Retrieves an entity by its ID with only selected properties and loads multiple types of join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, Collection)}. The loaded related
     * entities are populated in place on the returned entity; if {@code joinEntityClasses} is {@code null} or
     * empty, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get user with selected properties and multiple relations
     * User user = userDao.getOrNull(userId,
     *                         Arrays.asList("id", "name", "status"),
     *                         Arrays.asList(Order.class, UserProfile.class));
     * if (user != null) {
     *     processUserWithOrdersAndProfile(user);
     * }
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load
     * @return the entity with selected properties and specified join entities loaded, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null}, or if {@code joinEntityClasses} contains a {@code null} element,
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or, when a matching record is found, if no join property is found for one of the specified types
     *                                  in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *                                  map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(id, cs.id);
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctJoinEntityClasses = JoinEntityReadOps.distinctJoinEntityClasses(joinEntityClasses);
        final T result = DaoUtil.getCrudReadOps(this).getOrNull(id, DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctJoinEntityClasses));

        if (result != null && N.notEmpty(distinctJoinEntityClasses)) {
            for (final Class<?> joinEntityClass : distinctJoinEntityClasses) {
                loadJoinEntities(result, joinEntityClass);
            }
        }

        return result;
    }

    /**
     * Retrieves an entity by its ID with only selected properties and optionally loads all join entities, returning {@code null} if not found.
     * This is the null-returning variant of {@link #get(Object, Collection, boolean)}. When
     * {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on the
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get user with minimal fields and all relations
     * User user = userDao.getOrNull(userId,
     *                         Arrays.asList("id", "name", "email"),
     *                         true);   // Load all @JoinedBy fields
     * if (user != null) {
     *     performFullUserAnalysis(user);
     * }
     * }</pre>
     *
     * @param id the entity ID to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from the main entity, excluding join entity properties.
     *                        If {@code null} or empty, all default (non-join) properties of the main entity are selected;
     *                        otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *                        are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return the entity with selected properties and join entities as specified, or {@code null} if not found
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or {@code sourceSelectPropNames} contains a {@code null}, empty or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or {@code includeAllJoinEntities} is {@code true} and metadata needed to augment an explicit source selection is invalid (also when no entity matches),
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default T getOrNull(final ID id, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(id, cs.id);
        // Up front, as batchGet does, naming this argument: such a name was rejected only by the main select, with its own message.
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final T result = DaoUtil.getCrudReadOps(this)
                .getOrNull(id, includeAllJoinEntities ? DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames) : sourceSelectPropNames);

        if (result != null && includeAllJoinEntities) {
            loadAllJoinEntities(result);
        }

        return result;
    }

    /**
     * Retrieves multiple entities by their IDs and loads the specified type of join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on
     * each returned entity.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L);
     * List<User> users = userDao.batchGet(userIds, Order.class);
     * // Each user has their orders loaded
     * users.forEach(user -> {
     *     System.out.println(user.getName() + " has " + user.getOrders().size() + " orders");
     * });
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param joinEntityClass the class of the join entities to load for each entity
     * @return a list of entities with the specified join entities loaded (order is not guaranteed to match the input IDs; duplicate ids,
     *         and ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation,
     *         are treated as one)
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or, when matching records are found, if no join property of the specified type is found in the
     *                                  entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *                                  map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, null, joinEntityClass, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs and optionally loads all join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. When {@code includeAllJoinEntities} is {@code true}, the
     * loaded entities are populated in place on each returned entity; when {@code false}, no join entities
     * are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = getUserIdsToProcess();
     * // Get all users with all their relationships loaded
     * List<User> users = userDao.batchGet(userIds, true);
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return a list of entities with join entities loaded as specified (order is not guaranteed to match the input IDs; duplicate ids,
     *         and ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation,
     *         are treated as one)
     * @throws IllegalArgumentException if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, null, includeAllJoinEntities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads the specified join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on
     * each returned entity.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get users with only essential fields and their orders
     * List<User> users = userDao.batchGet(userIds,
     *                                     Arrays.asList("id", "name", "email"),
     *                                     Order.class);
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load for each entity
     * @return a list of entities with selected properties and join entities loaded (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null},
     *                                  or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or, when matching records are found, if no join property of the specified type is found in the
     *                                  entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *                                  map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, joinEntityClass, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads multiple types of join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. The loaded related entities are populated in place on each
     * returned entity; if {@code joinEntityClasses} is {@code null} or empty, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get users with orders and profiles loaded
     * List<User> users = userDao.batchGet(userIds,
     *                                     null,  // Select all user properties
     *                                     Arrays.asList(Order.class, UserProfile.class));
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load for each entity
     * @return a list of entities with selected properties and specified join entities loaded (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element,
     *                                  or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or, when matching records are found, if no join property is found for one of the specified types
     *                                  in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for
     *                                  a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, joinEntityClasses, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and optionally loads all join entities.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) for processing. When {@code includeAllJoinEntities} is {@code true}, the
     * loaded entities are populated in place on each returned entity; when {@code false}, no join entities
     * are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get users with selected properties and all relations
     * List<User> users = userDao.batchGet(userIds,
     *                                     Arrays.asList("id", "name", "email"),
     *                                     true);   // Load all relationships
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *                       are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @return a list of entities with selected properties and join entities as specified (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchGet(ids, sourceSelectPropNames, includeAllJoinEntities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads the specified join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * The loaded related entities are populated in place on each returned entity.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process large number of users in batches of 100
     * List<User> users = userDao.batchGet(thousandsOfUserIds,
     *                                     Arrays.asList("id", "name", "status"),
     *                                     Order.class,
     *                                     100);  // batch size
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, any required source join key properties are included automatically
     * @param joinEntityClass the class of the join entities to load for each entity
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     * @return a list of entities with selected properties and join entities loaded (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code joinEntityClass} is {@code null}, or {@code batchSize} is not positive,
     *                                  or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or, when matching records are found, if no join property of the specified type is found in the
     *                                  entity class, or a join being loaded has a disallowed null/default key or multiple rows for a
     *                                  map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Class<?> joinEntityClass,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(joinEntityClass, cs.joinEntityClass);
        N.checkArgPositive(batchSize, cs.batchSize);
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);
        // WHY: resolved before the empty-ids return, which runs no SQL: it rejects invalid join metadata (IAE), and argument
        // validation precedes any early return (as before the empty-ids return was added).
        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, joinEntityClass);

        if (N.isEmpty(ids)) {
            return new ArrayList<>();
        }

        final List<T> result = DaoUtil.getCrudReadOps(this).batchGet(ids, selectPropNames, batchSize);

        if (N.notEmpty(result)) {
            if (result.size() <= batchSize) {
                loadJoinEntities(result, joinEntityClass);
            } else {
                N.runByBatch(result, batchSize, batchEntities -> loadJoinEntities(batchEntities, joinEntityClass));
            }
        }

        return result;
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and loads multiple types of join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * The loaded related entities are populated in place on each returned entity; if {@code joinEntityClasses}
     * is {@code null} or empty, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load users with multiple relationships in batches
     * List<User> users = userDao.batchGet(userIds,
     *                                     null,  // all properties
     *                                     Arrays.asList(Order.class, UserProfile.class, Role.class),
     *                                     50);   // batch size
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, any required source join key properties are included automatically
     * @param joinEntityClasses the collection of join entity classes to load for each entity
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     * @return a list of entities with selected properties and specified join entities loaded (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code joinEntityClasses} contains a {@code null} element,
     *                                  or if {@code batchSize} is not positive,
     *                                  or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or, when matching records are found, if no join property is found for one of the specified types
     *                                  in the entity class, or a join being loaded has a disallowed null/default key or multiple rows for
     *                                  a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final Collection<Class<?>> joinEntityClasses,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkElementNotNull(joinEntityClasses, cs.joinEntityClasses);
        N.checkArgPositive(batchSize, cs.batchSize);
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);

        final Collection<Class<?>> distinctJoinEntityClasses = JoinEntityReadOps.distinctJoinEntityClasses(joinEntityClasses);
        // WHY: resolved before the empty-ids return, which runs no SQL: it rejects invalid join metadata (IAE), and argument
        // validation precedes any early return (as before the empty-ids return was added).
        final Collection<String> selectPropNames = DaoUtil.includeSourceJoinPropNames(this, sourceSelectPropNames, distinctJoinEntityClasses);

        if (N.isEmpty(ids)) {
            return new ArrayList<>();
        }

        final List<T> result = DaoUtil.getCrudReadOps(this).batchGet(ids, selectPropNames, batchSize);

        if (N.notEmpty(result) && N.notEmpty(distinctJoinEntityClasses)) {
            if (result.size() <= batchSize) {
                for (final Class<?> joinEntityClass : distinctJoinEntityClasses) {
                    loadJoinEntities(result, joinEntityClass);
                }
            } else {
                N.runByBatch(result, batchSize, batchEntities -> {
                    for (final Class<?> joinEntityClass : distinctJoinEntityClasses) {
                        loadJoinEntities(batchEntities, joinEntityClass);
                    }
                });
            }
        }

        return result;
    }

    /**
     * Retrieves multiple entities by their IDs with selected properties and optionally loads all join entities.
     * Processes the retrieval in batches of the specified size to handle large ID collections efficiently.
     * When {@code includeAllJoinEntities} is {@code true}, the loaded entities are populated in place on each
     * returned entity; when {@code false}, no join entities are loaded.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get all users with complete data in optimized batches
     * List<User> users = userDao.batchGet(userIds,
     *                                     Arrays.asList("id", "name", "email", "status"),
     *                                     true,    // load all relationships
     *                                     200);    // batch size
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param sourceSelectPropNames the properties (columns) to be selected from each entity, excluding join entity properties.
     *                       If {@code null} or empty, all default (non-join) properties of the entities are selected;
     *                       otherwise, when {@code includeAllJoinEntities} is {@code true}, any required source join key properties
     *                       are included automatically
     * @param includeAllJoinEntities if {@code true}, all join entities will be loaded;
     *                                  if {@code false}, no join entities are loaded
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     * @return a list of entities with selected properties and join entities as specified (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code batchSize} is not positive,
     *                                  or if {@code sourceSelectPropNames} contains a {@code null}, empty, or blank property name
     *                                  (also for empty {@code ids}),
     *                                  or, when {@code sourceSelectPropNames} is not empty and join entities are to be loaded, if a join
     *                                  annotation of the entity class is invalid (also for empty {@code ids}),
     *                                  or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type,
     *                                  or a join being loaded has a disallowed null/default key or multiple rows for a map-valued property
     * @throws UncheckedSQLException if acquiring a required database connection fails outside Spring or through an unchecked DAO that translates SQL causes;
     *         untranslated Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a join property being loaded is read-only
     */
    @Beta
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> sourceSelectPropNames, final boolean includeAllJoinEntities,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgPositive(batchSize, cs.batchSize);
        DaoUtil.checkSelectPropNames(sourceSelectPropNames, cs.sourceSelectPropNames);
        // WHY: resolved before the empty-ids return, which runs no SQL: it rejects invalid join metadata (IAE), and argument
        // validation precedes any early return (as before the empty-ids return was added).
        final Collection<String> selectPropNames = includeAllJoinEntities ? DaoUtil.includeAllSourceJoinPropNames(this, sourceSelectPropNames)
                : sourceSelectPropNames;

        if (N.isEmpty(ids)) {
            return new ArrayList<>();
        }

        final List<T> result = DaoUtil.getCrudReadOps(this).batchGet(ids, selectPropNames, batchSize);

        if (includeAllJoinEntities && N.notEmpty(result)) {
            if (result.size() <= batchSize) {
                loadAllJoinEntities(result);
            } else {
                N.runByBatch(result, batchSize, this::loadAllJoinEntities);
            }
        }

        return result;
    }
}
