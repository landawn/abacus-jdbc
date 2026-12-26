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
 * Provides condition-based queries and SELECT statement preparation.
 * The interface omits insert, update, upsert and delete methods, including batch writes.
 * For ID lookups and batch refreshes, use {@link UncheckedReadOnlyCrudDao}.
 *
 * <p>Methods that declare {@link SQLException} in the checked API expose SQL failures as
 * {@link UncheckedSQLException} here. See each method for connection acquisition and callback failures.</p>
 *
 * <p>The generated DAO accepts only {@code SELECT} statements in the raw SQL preparation methods and
 * in annotated queries.
 * Other statement kinds raise {@link UnsupportedOperationException} at DAO creation for annotated
 * queries or when the method receives the SQL argument. So does a {@code SELECT} that writes (for example
 * {@code SELECT ... INTO new_table} or a data-modifying common table expression).
 * Enforce read-only access with database permissions and a suitable transaction policy.</p>
 *
 * <p>A DAO interface cannot combine this interface with {@link UncheckedNonUpdateDao} or {@link UncheckedDao}:
 * {@link com.landawn.abacus.jdbc.JdbcUtil#createDao(Class, javax.sql.DataSource) JdbcUtil.createDao} rejects it with
 * {@link IllegalArgumentException}. Only read-only and non-update DAOs support result caching with
 * {@link com.landawn.abacus.jdbc.annotation.CacheResult @CacheResult}.</p>
 *
 * <p>This {@link Beta} interface may change in a future release.</p>
 *
 * <pre>{@code
 * public interface CustomerViewDao extends UncheckedReadOnlyDao<Customer, CustomerViewDao> {
 * }
 *
 * static List<Customer> activeCustomers(DataSource dataSource) {
 *     CustomerViewDao customers = JdbcUtil.createDao(CustomerViewDao.class, dataSource);
 *     return customers.list(Filters.eq("status", "ACTIVE"));
 * }
 *
 * // A prepared query also lets the caller specify the projection and order.
 * static List<Customer> customerNames(CustomerViewDao customers, String status) throws SQLException {
 *     String sql = "SELECT id, name FROM customers WHERE status = ? ORDER BY name";
 *     try (PreparedQuery query = customers.prepareQuery(sql)) {
 *         return query.setString(1, status).list(Customer.class);
 *     }
 * }
 * }</pre>
 *
 * @param <T> the mapped entity type
 * @param <TD> the concrete DAO interface extending this interface
 * @see ReadOnlyDao
 * @see UncheckedReadOnlyCrudDao
 * @see com.landawn.abacus.query.Filters
 */
@Beta
public non-sealed interface UncheckedReadOnlyDao<T, TD extends UncheckedReadOnlyDao<T, TD>> extends UncheckedReadOps<T, TD>, ReadOnlyDao<T, TD> {

}
