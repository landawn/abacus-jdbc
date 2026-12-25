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

import com.landawn.abacus.annotation.Beta;

/**
 * Adds ID-based reads with join loading to {@link ReadOnlyJoinEntityHelper}. Use {@code get},
 * {@code getOrNull} or {@code batchGet} to fetch owners and populate their associations.
 *
 * <p>This helper omits {@code deleteJoinEntities} and {@code deleteAllJoinEntities}.
 * Loading can still change the supplied objects in memory. The companion DAO determines
 * which other database operations are available.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserReadOnlyDao extends ReadOnlyCrudDao<User, Long, UserReadOnlyDao>,
 *          ReadOnlyCrudJoinEntityHelper<User, Long, UserReadOnlyDao> {
 * }
 *
 * static List<User> usersWithOrders(DataSource dataSource, List<Long> ids) throws SQLException {
 *     UserReadOnlyDao dao = JdbcUtil.createDao(UserReadOnlyDao.class, dataSource);
 *     return dao.batchGet(ids, Order.class);
 * }
 *
 * static User userWithAllJoins(UserReadOnlyDao dao, long id) throws SQLException {
 *     return dao.getOrNull(id, true);
 * }
 *
 * static void loadOrders(UserReadOnlyDao dao, User user) throws SQLException {
 *     // The same DAO can load a relationship on an existing user.
 *     dao.loadJoinEntities(user, "orders");
 * }
 * }</pre>
 *
 * @param <T> the entity type that this helper manages
 * @param <ID> the ID type of the entity
 * @param <TD> the companion {@link DaoBase} self-type that owns this helper
 *             (must also implement {@code ReadOnlyCrudDao}, {@code NonUpdateCrudDao}, or {@code CrudDao})
 *
 * @see ReadOnlyJoinEntityHelper
 * @see CrudJoinEntityHelper
 * @see UncheckedReadOnlyCrudJoinEntityHelper
 * @see ReadOnlyCrudDao
 * @see NonUpdateCrudDao
 * @see CrudDao
 */
@Beta
public non-sealed interface ReadOnlyCrudJoinEntityHelper<T, ID, TD extends DaoBase<T, TD>>
        extends ReadOnlyJoinEntityHelper<T, TD>, CrudJoinEntityReadOps<T, ID, TD> {

}
