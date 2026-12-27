/*
 * Copyright (c) 2026, Haiyang Li.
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

/**
 * Composable Data Access Object interfaces for entity-oriented JDBC operations.
 *
 * <p>{@link com.landawn.abacus.jdbc.dao.Dao} supports queries, inserts, updates, deletes and
 * upserts by condition or match properties. {@link com.landawn.abacus.jdbc.dao.CrudDao} adds
 * ID-based operations, generated keys, refreshes and batch upserts.
 * {@link com.landawn.abacus.jdbc.dao.ReadOnlyDao} and {@link com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao}
 * expose reads. {@link com.landawn.abacus.jdbc.dao.NonUpdateDao} and
 * {@link com.landawn.abacus.jdbc.dao.NonUpdateCrudDao} also expose inserts.
 * Corresponding {@code Unchecked*} interfaces translate checked SQL failures in built-in synchronous
 * operations to {@link com.landawn.abacus.exception.UncheckedSQLException}. A custom
 * {@link com.landawn.abacus.jdbc.annotation.Query @Query} method can still declare
 * {@code throws SQLException} to propagate checked failures.</p>
 *
 * <p>The DAO contracts are composed from small sealed capability interfaces (such as
 * {@code ReadOps}, {@code InsertOps}, {@code UpdateOps}, and {@code DeleteOps}) rooted at
 * {@link com.landawn.abacus.jdbc.dao.DaoBase}, so each variant exposes exactly the operations
 * its mutation policy allows — disallowed operations are absent from the type rather than
 * failing with {@link UnsupportedOperationException} at runtime. The raw-SQL
 * {@code prepareQuery}/{@code prepareNamedQuery} overloads (and their {@code *ForLargeResult}
 * forms) are the exception: they remain
 * present on the restricted variants, so their SQL kind is checked at runtime and a disallowed
 * statement does fail with {@link UnsupportedOperationException} — after the SQL argument itself
 * has been validated, so a {@code null} or empty statement still yields
 * {@link IllegalArgumentException}. The same runtime check applies to the {@code save}, {@code batchSave},
 * {@code insert} and {@code batchInsert} overloads of the non-update variants that take a named insert SQL.
 * A DAO interface follows one mutation policy: combining a read-only variant with a non-update or full DAO,
 * or a non-update variant with a full DAO, is rejected with {@link IllegalArgumentException} when the DAO is created.</p>
 *
 * <p>{@link com.landawn.abacus.jdbc.dao.JoinEntityHelper} and
 * {@link com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper} provide operations for entity
 * associations described by join metadata; read-only, non-update, and full DAOs can instead use
 * {@link com.landawn.abacus.jdbc.dao.ReadOnlyJoinEntityHelper} and
 * {@link com.landawn.abacus.jdbc.dao.ReadOnlyCrudJoinEntityHelper} (and their
 * {@code Unchecked*} counterparts, rooted at {@link com.landawn.abacus.jdbc.dao.UncheckedDaoBase}),
 * which omit the join-entity delete operations. Applications normally define a self-typed
 * interface extending one of these DAO contracts and create its implementation with
 * {@link com.landawn.abacus.jdbc.JdbcUtil#createDao(Class, javax.sql.DataSource)}. Custom
 * SQL methods can be declared with {@link com.landawn.abacus.jdbc.annotation.Query}.</p>
 *
 * <p>Built-in reads that request join entities fetch fresh parents before populating their
 * associations. See {@link com.landawn.abacus.jdbc.JdbcUtil#openDaoCacheScope()} for the
 * cache behavior of joined reads and deletes.</p>
 *
 * @see com.landawn.abacus.jdbc.dao.DaoBase
 * @see com.landawn.abacus.jdbc.dao.Dao
 * @see com.landawn.abacus.jdbc.dao.CrudDao
 * @see com.landawn.abacus.jdbc.dao.ReadOnlyDao
 * @see com.landawn.abacus.jdbc.dao.UncheckedDao
 * @see com.landawn.abacus.jdbc.dao.JoinEntityHelper
 */
package com.landawn.abacus.jdbc.dao;
