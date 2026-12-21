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
 * Read-only helper for join entity operations in DAOs.
 *
 * <p>This interface mixes in only the read side of join-entity support; it does <b>not</b>
 * expose join-entity delete operations, so the {@code deleteJoinEntities} and
 * {@code deleteAllJoinEntities} families are simply absent from the type. Attempting to
 * call them fails at <b>compile time</b> rather than throwing
 * {@link UnsupportedOperationException} at runtime.</p>
 *
 * <p><b>Supported Join Entity Read Operations:</b></p>
 * <ul>
 *   <li>{@code findFirst(Collection, Class/Collection/boolean, Condition)} and {@code findOnlyOne(...)} - Find a single entity and load join entities</li>
 *   <li>{@code list(Collection, Class/Collection/boolean, Condition)} and {@code stream(...)} - Query multiple entities and load join entities</li>
 *   <li>{@code loadJoinEntities(entity, Class/String/Collection)} - Load associated entities for an entity</li>
 *   <li>{@code loadAllJoinEntities(entity)} - Load all defined join entities for an entity</li>
 *   <li>{@code loadJoinEntities(Collection, Class/String/Collection)} and {@code loadAllJoinEntities(Collection)} - Batch load join entities for multiple entities</li>
 *   <li>{@code loadJoinEntitiesIfAbsent(...)} and {@code loadAllJoinEntitiesIfAbsent(...)} - Lazy load join entities only when {@code null}</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface UserReadOnlyDao extends ReadOnlyDao<User, UserReadOnlyDao>,
 *          ReadOnlyJoinEntityHelper<User, UserReadOnlyDao> {
 * }
 *
 * static User userWithOrders(DataSource dataSource, long userId) throws SQLException {
 *     UserReadOnlyDao dao = JdbcUtil.createDao(UserReadOnlyDao.class, dataSource);
 *     User user = dao.findFirst(Filters.eq("id", userId)).orElseThrow();
 *     dao.loadJoinEntities(user, Order.class);
 *     return user;
 * }
 *
 * static void loadAll(UserReadOnlyDao dao, User user) throws SQLException {
 *     dao.loadAllJoinEntities(user);
 * }
 * }</pre>
 *
 * @param <T> the entity type that this helper manages
 * @param <TD> the companion {@link DaoBase} self-type that owns this helper
 *             (such as {@link ReadOnlyDao}, {@link NonUpdateDao}, or {@link Dao})
 *
 * @see JoinEntityHelper
 * @see ReadOnlyCrudJoinEntityHelper
 * @see UncheckedReadOnlyJoinEntityHelper
 * @see ReadOnlyDao
 * @see NonUpdateDao
 * @see Dao
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@Beta
public non-sealed interface ReadOnlyJoinEntityHelper<T, TD extends DaoBase<T, TD>> extends JoinEntityReadOps<T, TD> {
}
