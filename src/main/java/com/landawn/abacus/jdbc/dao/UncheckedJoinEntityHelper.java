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
 * Helper mix-in for loading and deleting join entities with unchecked exceptions.
 *
 * <p>Full unchecked join-entity capability providing both read and delete operations while
 * throwing {@link UncheckedSQLException} instead of {@link SQLException}. Read-only unchecked
 * DAOs mix in only the read side via {@link UncheckedReadOnlyJoinEntityHelper}.</p>
 *
 * <p>Many-to-many reads follow {@link JoinEntityHelper}. Repeating a junction key pair
 * does not repeat the target row. Batch reads may check ambiguous keys with
 * additional single-owner queries.</p>
 *
 * <p><b>Warning (Deprecated Parallel Deletes):</b> When invoked outside an active transaction,
 * the deprecated parallel {@code deleteJoinEntities}/{@code deleteAllJoinEntities} overloads
 * execute each property delete independently without wrapping them in a single transaction, so
 * a later failure does not roll back earlier deletes. Prefer the sequential overloads, which run
 * multi-property deletes inside a single transaction when not already in one.</p>
 *
 * <p><b>Spring Connection Acquisition Failures:</b> Under Spring-managed data sources, a
 * {@code CannotGetJdbcConnectionException} whose cause is a {@link SQLException} is translated to
 * {@link UncheckedSQLException} by unchecked join operations, except when a registered checked child
 * DAO executes a sequential join read or delete, when opening a transaction for sequential
 * multi-property or multi-entity (including single-property) deletes, or when the cause is not a
 * {@link SQLException}, in which cases the Spring exception propagates directly. Outside an active
 * transaction, unchecked {@link java.util.concurrent.Executor} and {@code inParallel = true} delete
 * overloads translate SQL-caused Spring acquisition failures regardless of which DAO runs their tasks;
 * non-{@link SQLException} causes and the in-transaction sequential fallback follow the sequential
 * rules above.</p>
 *
 * @param <T> the entity type that this helper manages
 * @param <TD> the companion {@link UncheckedDao} type that owns this helper
 * @see UncheckedReadOnlyJoinEntityHelper
 * @see UncheckedCrudJoinEntityHelper
 * @see JoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 */
@Beta
public non-sealed interface UncheckedJoinEntityHelper<T, TD extends UncheckedDao<T, TD>>
        extends UncheckedJoinEntityReadOps<T, TD>, UncheckedJoinEntityDeleteOps<T, TD>, JoinEntityHelper<T, TD> {
}
