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

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.IsolationLevel;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.N;

/**
 * Extends {@link Dao} with primary key lookups, generated-key inserts, updates and deletes by ID,
 * refresh, and batch upserts. Synchronous statement failures propagate as {@link SQLException}.
 * See {@link UncheckedCrudDao} for unchecked methods, {@link ReadOnlyCrudDao} for built-in reads,
 * or {@link NonUpdateCrudDao} for reads and inserts.
 *
 * <p>{@code insert} and {@code batchInsert} return the inserted keys and write generated IDs back to
 * the entities. {@code save} and {@code batchSave} skip key retrieval. On rollback, the DAO attempts to
 * restore the original IDs of entities that still hold the values written by the insert. The rollback
 * snapshot copies acyclic arrays, dates, calendars, string builders and buffers, and atomic integer,
 * long and boolean values. Other ID components must be immutable. With Spring,
 * enable transaction synchronization and register a {@link com.landawn.abacus.jdbc.SpringTransactionTracker}
 * with each manager so restoration follows the transaction owning the data source. Without tracking,
 * a direct insert can see only the innermost transaction's synchronization. Without synchronization,
 * rollback of the enclosing Spring transaction leaves the IDs of successful inserts in place.
 * With multiple managers, use {@code PROPAGATION_NESTED} for savepoints or create a manual savepoint
 * while its own manager controls synchronization.</p>
 *
 * <p>Built-in batch writes capture the rows in encounter order before data source routing.
 * Reordering or replacing entries in the input collection cannot redirect the write or change
 * which entity receives a generated ID. The snapshot is shallow. Keep the entities and their
 * key components stable during the operation. The batch size limits the rows sent per JDBC
 * batch, while the snapshot holds references for the whole operation.</p>
 *
 * <p>When the INSERT binds a single ID property and the driver returns the same value, the DAO
 * can leave the original ID in place. Arrays are compared by content. When the statement omits
 * the ID, assignment of a generated key needs no comparison with an unassigned property.
 * Choosing the default INSERT, generating an application ID or recording rollback state can
 * still require reading the original ID.</p>
 *
 * <p><b>ID semantics.</b> The entity class must declare one or more ID properties. A single ID
 * property maps directly to the {@code <ID>} type (for example {@code Long} or {@code String}). An inherited
 * generic ID is checked against the type resolved for the concrete entity. A composite key can use an
 * {@link EntityId} or a bean or record with matching properties. Insert and save
 * operations check the fields directly to choose the columns to write, so an ID constructor can require
 * non-null generated values. By-ID lookups match every declared ID property. An {@code EntityId} that lacks
 * one of them, or holds {@code null} for one, matches no row (keys it carries beyond the id properties are ignored).</p>
 *
 * <p>If the driver returns a single column for a composite ID under an unknown label such as
 * {@code GENERATED_KEY}, the DAO assigns it only when exactly one ID property is declared as
 * database-generated with {@code @ReadOnlyId}, {@code @Id} plus {@code @ReadOnly}, or JPA
 * {@code @GeneratedValue}. Otherwise it logs a warning and leaves the ID unchanged. For other
 * driver layouts, register a {@link JdbcUtil#setIdExtractorForDao(Class, com.landawn.abacus.jdbc.Jdbc.RowMapper)
 * custom ID extractor} before creating the DAO.</p>
 *
 * <p><b>{@code null} key values:</b> the by-id methods and the upsert methods treat a {@code null} key
 * value differently, because they ask different questions.</p>
 * <ul>
 *   <li>The by-id methods ({@code get}, {@code exists}, {@code deleteById}, {@code batchDeleteByIds}, {@code batchGet},
 *       {@code count(ids)}, {@code refresh}, {@code batchRefresh}) look a row up by its identity, binding each id value into
 *       {@code key = ?}. A {@code NULL} never equals anything in SQL, so a composite id with a {@code null} component
 *       matches no row; {@code batchGet} and {@code count(ids)} skip such an id instead of querying for it, so they agree
 *       with {@code get}. A {@code null} single-property id is rejected by {@code get}, {@code exists},
 *       {@code deleteById} and {@code refresh}, while {@code batchGet} and {@code count(ids)} match a {@code null}
 *       element with {@code IS NULL}. {@code batchDeleteByIds} binds a {@code null} single-property id, or a
 *       {@code null} component of a composite id, as {@code key = NULL}, deleting no row for it (a {@code null} composite
 *       id is rejected), and {@code batchRefresh} leaves an entity whose id is {@code null}, or has a {@code null}
 *       component, unrefreshed. {@code update}, {@code batchUpdate}, {@code delete} and {@code batchDelete} likewise change
 *       no row for an entity with a {@code null} id property.</li>
 *   <li>The upsert methods ({@code upsert(entity)}, {@code upsert(entity, matchPropNames)}, {@code batchUpsert})
 *       ask whether a row with the entity's values already exists, so a {@code null} value is matched with
 *       {@code IS NULL}. This keeps an upsert repeatable: if a {@code null} matched nothing, every upsert of
 *       such an entity would insert again, and since most databases allow several {@code NULL}s in a unique
 *       column, nothing would stop the duplicate rows. It also lets a match property such as a nullable
 *       {@code tenantId} use {@code NULL} as a real value.</li>
 * </ul>
 * <p>For {@code NOT NULL} key columns, such as primary-key components, the two rules behave the same: no row
 * matches. They differ only for nullable key columns, where a row whose key holds {@code NULL} can be found
 * and updated by an upsert but cannot be addressed by the by-id methods (apart from a {@code null} element of
 * {@code batchGet} or {@code count(ids)} for a single-property id).</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 * }
 *
 * static User insertAndRead(DataSource dataSource, User user) throws SQLException {
 *     UserDao dao = JdbcUtil.createDao(UserDao.class, dataSource);
 *     Long id = dao.insert(user);
 *     return dao.get(id).orElseThrow();
 * }
 * }</pre>
 *
 * @param <T> the entity type managed by this DAO
 * @param <ID> the ID type of the entity (e.g. {@code Long}, {@code String}, {@code EntityId})
 * @param <TD> the concrete DAO type itself (self-referencing generic for fluent method chaining)
 *
 * @see JdbcUtil#prepareQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#prepareNamedQuery(javax.sql.DataSource, String)
 * @see JdbcUtil#beginTransaction(javax.sql.DataSource, IsolationLevel)
 * @see Dao
 * @see com.landawn.abacus.annotation.JoinedBy
 * @see com.landawn.abacus.query.Filters
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
public non-sealed interface CrudDao<T, ID, TD extends CrudDao<T, ID, TD>>
        extends Dao<T, TD>, CrudReadOps<T, ID, TD>, CrudInsertOps<T, ID, TD>, CrudUpdateOps<T, ID, TD>, CrudDeleteOps<T, ID, TD> {
    /**
     * Inserts {@code entity} if no row matches all its ID properties. Otherwise, updates the matched row
     * with the non-null values of the entity's non-ID properties.
     *
     * <p>A {@code null} id property is matched with {@code IS NULL}, unlike in the by-id lookups (see
     * <i>{@code null} key values</i> in the {@linkplain CrudDao class documentation}).</p>
     *
     * <p>Inside a transaction, the lookup and the write run in one transaction scope, as {@link #upsert(Object, Condition)}
     * describes, also for entities with JDBC handles.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setId(userId);
     * user.setName("John Doe");
     * user.setEmail("john@example.com");
     * User savedUser = userDao.upsert(user);   // Insert if new, update if exists
     * }</pre>
     *
     * @param entity the entity to insert or update (must not be {@code null})
     * @return the saved entity (the input entity if it was newly inserted; otherwise the merged existing entity that was updated)
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or an existing row is updated and {@code entity}
     *                                  has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws DuplicateResultException if more than one record matches the entity's ID properties or is affected by the update
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in (see
     *         {@link #upsert(Object, Condition)})
     * @throws UnsupportedOperationException if no existing row is found,
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, the entity's ID is not set
     *         and {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     */
    default T upsert(final T entity) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException, DuplicateResultException,
            UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        // The DAO's entity class, not entity.getClass(): a property only a subclass declares is not a column of the DAO's table
        // (the class of the entity only for a DAO that reports none, a DAO double).
        @SuppressWarnings("deprecation")
        final Class<T> targetClass = targetEntityClass();
        final Class<?> cls = targetClass != null ? targetClass : entity.getClass();
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.

        return upsert(entity, idPropNameList);
    }

    /**
     * Inserts {@code entity} if no row matches the specified properties. An update keeps the stored ID and
     * match values and copies non-null values from the remaining properties.
     * Repeated names and column aliases for the same property produce a single match predicate.
     *
     * <p>A {@code null} match value is matched with {@code IS NULL}, so an existing row holding {@code NULL} in that
     * column is found and updated; the by-id lookups never match a {@code null} id component (see
     * <i>{@code null} key values</i> in the {@linkplain CrudDao class documentation}).
     * {@link #batchUpsert(Collection, Collection)} follows the same matching rules.</p>
     *
     * <p>Inside a transaction, the lookup and the write run in one transaction scope, as {@link #upsert(Object, Condition)}
     * describes.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("john@example.com", "John Doe");
     * User saved = userDao.upsert(user, Arrays.asList("email"));
     * }</pre>
     *
     * @param entity the entity to insert or update (must not be {@code null})
     * @param matchPropNames a nonempty collection of mapped property or column names that uniquely identify the record
     * @return the saved entity (the input entity if it was newly inserted; otherwise the merged existing entity that was updated)
     * @throws IllegalArgumentException if {@code entity} is {@code null} or {@code matchPropNames} is {@code null} or empty,
     *                                  or if a match name fails to resolve to a mapped column of the DAO's entity class
     *                                  (including excluded fields, joins, nested paths and properties declared only in a subclass),
     *                                  or an existing row is updated and {@code entity} has a non-ID property the loaded
     *                                  entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws DuplicateResultException if more than one record matches the specified {@code matchPropNames} or is affected by the update
     * @throws IllegalStateException if the call runs inside a Spring-managed transaction it cannot participate in (see
     *         {@link #upsert(Object, Condition)})
     * @throws UnsupportedOperationException if no existing row is found,
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, the entity's ID is not set
     *         and {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     * @see #upsert(Object, Condition)
     */
    @Override
    default T upsert(final T entity, final Collection<String> matchPropNames) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException,
            SQLException, DuplicateResultException, UnsupportedOperationException {
        return Dao.super.upsert(entity, matchPropNames);
    }

    /**
     * Inserts {@code entity} if no row matches the condition. Otherwise, copies its non-null, non-ID properties into the row
     * (loaded via {@link #findOnlyOne(Condition)}) and updates it. A {@code null} property of {@code entity}
     * keeps the existing value, so an upsert cannot clear a column to {@code NULL}. A mapped, updatable primitive
     * property is never {@code null}, so its value, including a default such as {@code 0}, replaces the stored one.
     * ID properties are never assigned by this update. A complete ID addresses the loaded row using its declared
     * database types; if an ID component is {@code null}, the update reuses {@code cond}, since nullable IDs need not be unique.
     *
     * <p>Except for the ID columns, the update also writes back the loaded values that {@code entity} leaves
     * unchanged. If one of them is a JDBC handle, such as a {@link java.sql.Blob}, call this method in a transaction,
     * since a driver can invalidate the handle once the lookup returns its connection. The caller releases the handles
     * held by the returned entity. This method releases those of the loaded record that it does not hold, also when it
     * fails. If the write has succeeded, a handle that cannot be released is only logged.</p>
     *
     * <p>Within a transaction on this data source, a nested or participating scope covers both the lookup
     * and the write. A failure in either step marks the transaction rollback-only. Outside a transaction
     * the statements run independently, including on externally managed connections, as they do on a DAO whose
     * {@code dataSource()} returns {@code null} (a custom or delegating implementation). Two concurrent calls
     * can both see no match. Enforce uniqueness in the database using the same comparison rules as the
     * lookup. A unique constraint that permits multiple {@code NULL} values can still allow duplicates
     * for a predicate that matches {@code IS NULL}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("john@example.com", "John Doe");
     * // Upsert based on email instead of ID
     * User saved = userDao.upsert(user, Filters.eq("email", user.getEmail()));
     * }</pre>
     *
     * @param entity the entity to insert or update (must not be {@code null})
     * @param cond the condition used to look up an existing record (must not be {@code null})
     * @return the saved entity: the inserted {@code entity} when no existing record was found,
     *         or the loaded database entity (with non-{@code null} non-ID properties copied from {@code entity}) when an existing record was updated
     * @throws IllegalArgumentException if {@code entity} or {@code cond} is {@code null}, or an existing row is updated
     *                                  and {@code entity} has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws DuplicateResultException if more than one record matches the specified condition or is affected by the update
     * @throws IllegalStateException if the DAO cannot participate in a Spring transaction, for example due to
     *         a missing {@link com.landawn.abacus.jdbc.SpringTransactionTracker}. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     * @throws UnsupportedOperationException if no existing row is found,
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, the entity's ID is not set
     *         and {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     * @see Filters
     */
    @Override
    default T upsert(final T entity, final Condition cond) throws IllegalArgumentException, IllegalStateException, UncheckedSQLException, SQLException,
            DuplicateResultException, UnsupportedOperationException {
        return Dao.super.upsert(entity, cond);
    }

    /**
     * Performs batch upsert of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Each entity will be inserted if new or updated if it already exists, matching by ID fields.
     *
     * <p>Use distinct match keys for new rows. Multiple rows or an existing transaction place all lookups and writes
     * in one scope. See {@link #batchUpsert(Collection, Collection, int)} for matching and rollback rules.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadUsersFromImport();
     * List<User> savedUsers = userDao.batchUpsert(users);
     * }</pre>
     *
     * @param entities the collection of entities to upsert
     * @return a list of saved entities (both inserted and updated), in the same iteration order as
     *         {@code entities}; an empty list if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element, or an existing row is updated
     *                                  and an entity has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws IllegalStateException if the batch lookup finds duplicate rows for one key, or the DAO
     *         cannot participate in a Spring transaction. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     *         Also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null},
     *         so the shared transaction cannot be opened (rejected before any statement runs).
     * @throws DuplicateResultException if a follow-up lookup or a match-column update affects multiple rows,
     *         or a by-ID batch reports more affected rows than updates
     * @throws UnsupportedOperationException if an entity is inserted while
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, its ID is not set and
     *         {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     */
    default List<T> batchUpsert(final Collection<? extends T> entities) throws IllegalArgumentException, UncheckedSQLException, SQLException,
            IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        return batchUpsert(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Performs batch upsert of multiple entities with a specified batch size,
     * matching existing records by ID fields.
     *
     * <p>Use distinct match keys for new rows. Multiple rows or an existing transaction place all lookups and writes
     * in one scope. See {@link #batchUpsert(Collection, Collection, int)} for matching and rollback rules.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> importedUsers = loadUsersFromFile();   // 30000 users
     * // Upsert in batches of 2000
     * List<User> savedUsers = userDao.batchUpsert(importedUsers, 2000);
     * System.out.println(savedUsers.size() + " users saved");
     * }</pre>
     *
     * @param entities the collection of entities to upsert
     * @param batchSize maximum number of match keys per lookup and of entities per JDBC batch
     * @return a list of saved entities (both inserted and updated), in the same iteration order as
     *         {@code entities}; an empty list if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element, or if {@code batchSize} is not positive,
     *                                  or an existing row is updated and an entity has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws IllegalStateException if the batch lookup finds duplicate rows for one key, or the DAO
     *         cannot participate in a Spring transaction. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     *         Also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null},
     *         so the shared transaction cannot be opened (rejected before any statement runs).
     * @throws DuplicateResultException if a follow-up lookup or a match-column update affects multiple rows,
     *         or a by-ID batch reports more affected rows than updates
     * @throws UnsupportedOperationException if an entity is inserted while
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, its ID is not set and
     *         {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     */
    default List<T> batchUpsert(final Collection<? extends T> entities, final int batchSize) throws IllegalArgumentException, UncheckedSQLException,
            SQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        // Snapshot a non-list once (validating non-null in the same pass) so validation and delegation
        // see the same order without copying or scanning twice. Delegate a List as received.
        // A proxy may already have captured it before routing or calling an overridden targetEntityClass().
        final Collection<? extends T> input;
        final T first;
        if (N.isEmpty(entities)) {
            input = entities;
            first = null;
        } else if (entities instanceof List) {
            input = entities;
            first = DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
        } else {
            final BatchUpsert.ValidatedBatchList<T> snapshot = BatchUpsert.ValidatedBatchList.copyAndValidate(entities);
            input = snapshot;
            first = snapshot.isEmpty() ? null : snapshot.getFirst();
        }

        N.checkArgPositive(batchSize, cs.batchSize);

        if (first == null) {
            return new ArrayList<>();
        }

        // The DAO's entity class, not first.getClass(): a property only a subclass declares is not a column of the DAO's table
        // (the class of the first entity only for a DAO that reports none, a DAO double).
        @SuppressWarnings("deprecation")
        final Class<T> targetClass = targetEntityClass();
        final Class<?> cls = targetClass != null ? targetClass : first.getClass();
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.

        return batchUpsert(input, idPropNameList, batchSize);
    }

    /**
     * Performs batch upsert based on the specified unique properties for matching.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * <p>Use distinct match keys for new rows. Multiple rows or an existing transaction place all lookups and writes
     * in one scope. See {@link #batchUpsert(Collection, Collection, int)} for matching and rollback rules.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = loadUsers();
     * // Upsert based on email uniqueness
     * List<User> saved = userDao.batchUpsert(users, Arrays.asList("email"));
     * }</pre>
     *
     * @param entities the collection of entities to upsert
     * @param matchPropNames nonempty collection of mapped property or column names that uniquely identify each row.
     *            Equivalent names are resolved once. An update keeps the stored match values.
     * @return a list of saved entities (both inserted and updated), in the same iteration order as
     *         {@code entities}; an empty list if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  if {@code matchPropNames} is {@code null} or empty, or if a name in {@code matchPropNames}
     *                                  is {@code null}, blank or unmapped (checked against the DAO's
     *                                  entity class also when {@code entities} is {@code null} or empty),
     *                                  or an existing row is updated and an entity has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws IllegalStateException if the batch lookup finds duplicate rows for one key, or the DAO
     *         cannot participate in a Spring transaction. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     *         Also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null},
     *         so the shared transaction cannot be opened (rejected before any statement runs).
     * @throws DuplicateResultException if a follow-up lookup or a match-column update affects multiple rows,
     *         or a by-ID batch reports more affected rows than updates
     * @throws UnsupportedOperationException if an entity is inserted while
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, its ID is not set and
     *         {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     */
    default List<T> batchUpsert(final Collection<? extends T> entities, final Collection<String> matchPropNames) throws IllegalArgumentException,
            UncheckedSQLException, SQLException, IllegalStateException, DuplicateResultException, UnsupportedOperationException {
        return batchUpsert(entities, matchPropNames, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Inserts new entities and updates rows identified by the given properties. Each input retains its
     * position in the returned list. The DAO records the input order, match columns and match values before the first query.
     * Subsequent changes to the input collection cannot reorder the writes. The snapshot contains
     * references to the entities, so do not mutate the entities or their key components during the call.
     *
     * <p>A null component matches {@code IS NULL}. Arrays, text builders and atomic scalar values compare by content. Equal keys share one
     * lookup even across batch boundaries. The DAO uses additional queries to confirm matches when the
     * database ignores differences in case, accents, spaces, dashes, decimal scale, time zone or
     * the sign of zero, or when the driver rounds or truncates fractional seconds.
     * Examples include {@code æ} and {@code ae} in English primary-strength
     * comparisons, {@code Y} and {@code Ü} in Swedish primary-strength comparisons,
     * {@code aa} and {@code å} in Danish or Norwegian primary-strength comparisons,
     * {@code O} and {@code Ø} under MySQL's {@code utf8mb4_0900_ai_ci} collation,
     * and equivalent {@code OffsetTime} values in a {@code TIME WITH TIME ZONE} column.
     * Enum names can also compare equal on a case-insensitive column. The lookup uses
     * the property's configured binding even if the enum overrides {@code toString()}.
     * For {@code TIMESTAMP} without a time zone, this includes two instants in a repeated local hour
     * when the driver converts using the JVM default time zone.</p>
     *
     * <p>Each update keeps the loaded match values and ID, copying non-null values
     * from the other properties (a mapped, updatable primitive value is never {@code null}, so it is copied).
     * A nullable ID need not be unique. When a row has a null ID component, the UPDATE uses the
     * match values captured from the first input that selected that row and excludes match and ID columns
     * from the assignments. It skips the update if no writable columns remain. If a batch lookup cannot establish that such
     * a match is unique, the DAO verifies it individually before writing. Enforce uniqueness on complete
     * IDs and on the match columns. The DAO rejects a reported update total larger than the number of
     * distinct by-ID updates, but drivers can omit counts or report {@code SUCCESS_NO_INFO}.</p>
     *
     * <p>Inputs matching one existing row merge into the same object in input order. The DAO writes
     * the final state of that object once. Use distinct keys for new rows under the database's comparison
     * rules because two inputs with the same new key both attempt insertion.
     * When a batch contains existing rows, the DAO rechecks unresolved text and temporal keys in groups.
     * A group with no matches takes one extra query. A group with matches can require more
     * queries to identify the rows. Match columns must uniquely identify a stored row under
     * the database's comparison rules.</p>
     *
     * <p>Except for the ID columns, a by-ID update also writes back the loaded values that the inputs leave unchanged. If one
     * of them is a JDBC handle, such as a {@link java.sql.Blob}, call this method in a transaction. The caller releases the
     * handles held by the returned entities. This method releases those of the loaded rows that they do not hold, also when
     * it fails. If the write has succeeded, a handle that cannot be released is only logged.</p>
     *
     * <p>For multiple inputs or within an existing transaction, one scope covers all lookups and writes.
     * A failure marks an enclosing transaction rollback-only. For a single input outside a transaction, the
     * lookup and write run independently. The write can still open its own scope under the rules of
     * {@link #batchInsert(Collection, int)}. If a custom DAO returns {@code null} from {@code dataSource()},
     * an upsert of multiple inputs throws {@link IllegalStateException} before any statement runs.
     * With auto-commit enabled, an excessive update count can
     * be detected only after the database has committed the update. Generated IDs follow the rollback rules of {@link CrudDao},
     * including the owning Spring transaction when tracking and synchronization are enabled.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> largeUserList = importUsers();   // 25000 users from external system
     * // Upsert based on email uniqueness in batches of 2000
     * List<User> saved = userDao.batchUpsert(largeUserList, Arrays.asList("email"), 2000);
     * }</pre>
     *
     * @param entities the collection of entities to upsert
     * @param matchPropNames nonempty collection of mapped property or column names that uniquely identify each row.
     *            Equivalent names are resolved once. An update keeps the stored match values.
     * @param batchSize maximum number of match keys per lookup and of entities per JDBC batch
     * @return a list of saved entities (both inserted and updated), in the same iteration order as
     *         {@code entities}; an empty list if {@code entities} is {@code null} or empty
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  if {@code matchPropNames} is {@code null}/empty, if {@code batchSize} is not positive,
     *                                  or if a name in {@code matchPropNames} is {@code null}, blank or unmapped
     *                                  (checked against the DAO's entity class also when {@code entities} is {@code null} or empty),
     *                                  or an existing row is updated and an entity has a non-ID property the loaded entity does not
     * @throws UncheckedSQLException if direct connection acquisition or transaction management fails with a SQL error.
     *         Spring acquisition failures propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if looking up an existing row or executing the required INSERT or UPDATE statement fails
     * @throws IllegalStateException if the batch lookup finds duplicate rows for one key, or the DAO
     *         cannot participate in a Spring transaction. See {@link JdbcUtil#beginTransaction(javax.sql.DataSource)}.
     *         Also if {@code entities} holds more than one entity while the DAO's {@code dataSource()} returns {@code null},
     *         so the shared transaction cannot be opened (rejected before any statement runs).
     * @throws DuplicateResultException if a follow-up lookup or a match-column update affects multiple rows,
     *         or a by-ID batch reports more affected rows than updates
     * @throws UnsupportedOperationException if an entity is inserted while
     *         {@link com.landawn.abacus.jdbc.annotation.DaoConfig#callGenerateIdForInsertIfIdNotSet()} is enabled, its ID is not set and
     *         {@link #generateId()} has not been overridden; or if an existing row is updated and the loaded class is an immutable bean
     */
    default List<T> batchUpsert(final Collection<? extends T> entities, final Collection<String> matchPropNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, IllegalStateException, DuplicateResultException,
            UnsupportedOperationException {
        return BatchUpsert.execute(this, entities, matchPropNames, batchSize);
    }
}
