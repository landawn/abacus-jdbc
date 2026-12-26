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
 * Adds ID lookups, refresh operations and inserts that return IDs to {@link NonUpdateDao}.
 * The interface includes {@code save} and {@code batchSave} and omits updates, upserts and deletes.
 * {@code batchGet} reads several IDs at once. {@code refresh} and {@code batchRefresh} copy stored
 * values into existing Java objects without writing to the database.
 *
 * <p>The generated DAO accepts {@code SELECT} and {@code INSERT} statements in raw SQL preparation methods,
 * annotated queries and custom insert SQL. Supply an {@code INSERT} for an operation that writes rows.
 * Other statement kinds raise {@link UnsupportedOperationException} at DAO creation for annotated
 * queries or when the method receives the SQL argument. So does an {@code INSERT} that can overwrite an
 * existing row (for example with {@code ON DUPLICATE KEY UPDATE} or {@code ON CONFLICT ... DO UPDATE}) and a
 * {@code SELECT} that writes (for example {@code SELECT ... INTO new_table} or a data-modifying common table
 * expression).
 * Enforce append-only rules with database permissions and constraints.</p>
 *
 * <p>A DAO interface cannot combine this interface with {@link ReadOnlyCrudDao} or {@link CrudDao}:
 * {@link com.landawn.abacus.jdbc.JdbcUtil#createDao(Class, javax.sql.DataSource) JdbcUtil.createDao} rejects it with
 * {@link IllegalArgumentException}. Only non-update and read-only DAOs support result caching with
 * {@link com.landawn.abacus.jdbc.annotation.CacheResult @CacheResult}.</p>
 *
 * <p>This {@link Beta} interface may change in a future release.</p>
 *
 * <pre>{@code
 * public interface AuditLogDao extends NonUpdateCrudDao<AuditLog, Long, AuditLogDao> {
 * }
 *
 * static List<AuditLog> record(DataSource dataSource, List<AuditLog> events) throws SQLException {
 *     AuditLogDao logs = JdbcUtil.createDao(AuditLogDao.class, dataSource);
 *     List<Long> ids = logs.batchInsert(events);
 *     return logs.batchGet(ids);
 * }
 * }</pre>
 *
 * @param <T> the mapped entity type
 * @param <ID> the entity identifier type
 * @param <TD> the concrete DAO interface extending this interface
 * @see NonUpdateDao
 * @see ReadOnlyCrudDao
 * @see com.landawn.abacus.query.Filters
 */
@Beta
public non-sealed interface NonUpdateCrudDao<T, ID, TD extends NonUpdateCrudDao<T, ID, TD>>
        extends NonUpdateDao<T, TD>, CrudReadOps<T, ID, TD>, CrudInsertOps<T, ID, TD> {

}
