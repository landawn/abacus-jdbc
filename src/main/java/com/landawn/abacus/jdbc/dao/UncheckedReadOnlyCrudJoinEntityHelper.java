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
 * Adds ID-based reads with join loading to {@link UncheckedReadOnlyJoinEntityHelper}.
 * The {@code get}, {@code getOrNull} and {@code batchGet} overloads translate
 * {@link SQLException} into {@link UncheckedSQLException}.
 *
 * <p>This helper omits {@code deleteJoinEntities} and {@code deleteAllJoinEntities}.
 * Loading can still change the supplied objects in memory. The companion DAO determines
 * which other database operations are available.</p>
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
