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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * A specialized interface that combines read-only operations with join entity support for CRUD DAOs with unchecked exceptions.
 * This interface provides functionality to read entities along with their related entities through joins,
 * but does not expose the delete operations on the joined entities.
 *
 * <p>This interface is particularly useful in scenarios where you need to fetch entities with their
 * relationships (like one-to-many or many-to-many) but want to ensure that the related entities
 * cannot be deleted through this DAO. It maintains data integrity by not exposing join-entity delete
 * operations while avoiding checked exception handling.</p>
 *
 * <p>Read/load operations (including {@code get}, {@code getOrNull}, and {@code batchGet} with join
 * loading) throw {@link UncheckedSQLException} instead of the checked {@link SQLException}. The
 * {@code deleteJoinEntities}/{@code deleteAllJoinEntities} operations are <b>absent from the type</b>
 * — calling them is a compile error rather than a runtime {@link UnsupportedOperationException}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserReadOnlyDao extends UncheckedReadOnlyCrudDao<User, Long, UserReadOnlyDao>,
 *          UncheckedReadOnlyCrudJoinEntityHelper<User, Long, UserReadOnlyDao> {
 * }
 *
 * static List<User> usersWithOrders(DataSource dataSource, List<Long> ids) {
 *     UserReadOnlyDao dao = JdbcUtil.createDao(UserReadOnlyDao.class, dataSource);
 *     return dao.batchGet(ids, Order.class);
 * }
 *
 * static User userWithAllJoins(UserReadOnlyDao dao, long id) {
 *     return dao.getOrNull(id, true);
 * }
 *
 * static void loadOrders(UserReadOnlyDao dao, User user) {
 *     // The same DAO can load a relationship on an existing user.
 *     dao.loadJoinEntities(user, "orders");
 * }
 * }</pre>
 *
 * <p>This interface extends {@link UncheckedReadOnlyJoinEntityHelper} and
 * {@link ReadOnlyCrudJoinEntityHelper}, inheriting read operations with unchecked exception
 * translation; modification operations are absent from the type (a compile error if called).</p>
 *
 * @param <T> the entity type that this helper manages
 * @param <ID> the ID type of the entity
 * @param <TD> the DAO type that hosts this helper, bound to {@link UncheckedDaoBase}
 *             (must also implement {@code UncheckedReadOnlyCrudDao}, {@code UncheckedNonUpdateCrudDao}, or {@code UncheckedCrudDao})
 * @see UncheckedReadOnlyJoinEntityHelper
 * @see ReadOnlyCrudJoinEntityHelper
 * @see UncheckedCrudJoinEntityHelper
 * @see UncheckedDaoBase
 * @see UncheckedReadOnlyCrudDao
 * @see UncheckedNonUpdateCrudDao
 * @see UncheckedCrudDao
 */
@Beta
public non-sealed interface UncheckedReadOnlyCrudJoinEntityHelper<T, ID, TD extends UncheckedDaoBase<T, TD>>
        extends UncheckedReadOnlyJoinEntityHelper<T, TD>, ReadOnlyCrudJoinEntityHelper<T, ID, TD>, UncheckedCrudJoinEntityReadOps<T, ID, TD> {
}
