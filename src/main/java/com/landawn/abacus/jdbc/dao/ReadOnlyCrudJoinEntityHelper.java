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
 * Read-only helper for join entity operations in CRUD DAOs.
 * This interface combines {@link ReadOnlyJoinEntityHelper} with id-based join-loading reads
 * ({@code get}, {@code getOrNull}, and {@code batchGet}) to provide read-only access to join
 * entity operations for CRUD-based DAOs.
 *
 * <p>This interface is designed for scenarios where you need to read join entity
 * relationships (such as many-to-many associations) but should not be able to
 * modify them. The {@code deleteJoinEntities}/{@code deleteAllJoinEntities} operations are
 * <b>absent from the type</b> — calling them is a compile error rather than a runtime
 * {@link UnsupportedOperationException}.</p>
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
