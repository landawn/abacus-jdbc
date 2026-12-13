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

/**
 * Helper mix-in for loading and deleting join entities (related entities mapped with
 * {@code @JoinedBy}) on a {@link Dao}'s entity type.
 *
 * <p>This is the full join-entity capability providing both read and delete operations.
 * Read-only DAOs mix in only the read side via {@link ReadOnlyJoinEntityHelper}.</p>
 *
 * <p>Many-to-many reads count each owner and target key pair in the junction table once.
 * Distinct target rows remain separate even when their selected properties are identical.
 * Batch reads may check ambiguous keys with additional single-owner queries.</p>
 *
 * <p><b>Warning (Deprecated Parallel Deletes):</b> When invoked outside an active transaction,
 * the deprecated parallel {@code deleteJoinEntities}/{@code deleteAllJoinEntities} overloads
 * execute each property delete independently without wrapping them in a single transaction, so
 * a later failure does not roll back earlier deletes. Prefer the sequential overloads, which run
 * multi-property deletes inside a single transaction when not already in one.</p>
 *
 * @param <T> the entity type that this helper manages
 * @param <TD> the companion {@link Dao} type that owns this helper
 *
 * @see ReadOnlyJoinEntityHelper
 * @see CrudJoinEntityHelper
 * @see UncheckedJoinEntityHelper
 * @see com.landawn.abacus.annotation.JoinedBy
 * @see com.landawn.abacus.query.Filters
 */
public non-sealed interface JoinEntityHelper<T, TD extends Dao<T, TD>> extends JoinEntityReadOps<T, TD>, JoinEntityDeleteOps<T, TD> {
}
