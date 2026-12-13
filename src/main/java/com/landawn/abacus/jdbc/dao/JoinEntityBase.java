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

import java.util.concurrent.Executor;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;

/**
 * Sealed accessor root shared by the join-entity read and delete capabilities
 * ({@link JoinEntityReadOps} and {@link JoinEntityDeleteOps}). It declares only the internal accessor
 * methods ({@code targetDaoInterface()}, {@code targetEntityClass()}, {@code targetTableName()},
 * {@code executor()}) used by those interfaces.
 *
 * <p>When associating loaded rows with source entities, {@link java.math.BigDecimal} join keys
 * compare by numeric value. For example, {@code 1.0} and {@code 1.00} match. Arrays, text builders and
 * atomic scalars compare by content. Batch loads can issue additional queries to confirm aliases such
 * as {@code Y} and {@code Ü} under Swedish primary collation or timestamps that the driver
 * binds with reduced precision. Use consistent key spellings for custom
 * collations. Two distinct stored keys that compare equal under an unrecognized rule can otherwise
 * split one association across two owners.</p>
 *
 * <p>Materialized reads check required keys before loading multiple associations. Streams check
 * each batch as it arrives. A database or mapping failure can leave earlier associations populated.
 * In a transaction on the DAO's data source, parallel loaders run on the calling thread so they see
 * uncommitted changes. They also stay on that thread when transaction ownership cannot be determined.
 * If the ownership check reports an interruption of the caller, its interrupt status is restored.</p>
 *
 * <p>Parallel joins wait for started actions to finish, even if a later submission fails or the
 * executor cancels a running task. Cancellation cannot undo a completed database write. A supplied
 * executor must run or explicitly reject each task, or cancel its future. Silently discarding
 * queued work can leave the caller waiting indefinitely.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 *
 * @see JoinEntityReadOps
 * @see JoinEntityDeleteOps
 * @see JoinEntityHelper
 */
public sealed interface JoinEntityBase<T, TD extends DaoBase<T, TD>> permits JoinEntityReadOps, JoinEntityDeleteOps {
    /**
     * Retrieves the class type of the target DAO interface.
     * Internal use only.
     *
     * @return the class type of the target DAO interface
     * @deprecated Internal use only.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    Class<TD> targetDaoInterface();

    /**
     * Retrieves the class type of the target entity.
     * Internal use only.
     *
     * @return the class type of the target entity
     * @deprecated Internal use only.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    Class<T> targetEntityClass();

    /**
     * Retrieves the name of the target table.
     * Internal use only.
     *
     * @return the name of the target table
     * @deprecated Internal use only.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    String targetTableName();

    /**
     * Retrieves the executor for executing tasks in parallel.
     * Internal use only.
     *
     * @return the executor for executing parallel tasks
     * @deprecated Internal use only.
     */
    @Deprecated
    @NonDBOperation
    @Internal
    Executor executor();

}
