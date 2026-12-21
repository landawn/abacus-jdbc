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
 * ({@link JoinEntityHelper}, {@link ReadOnlyJoinEntityHelper}, and their CRUD and unchecked
 * variants). It declares only the internal accessor methods ({@code targetDaoInterface()},
 * {@code targetEntityClass()}, {@code targetTableName()}, {@code executor()}) used by join
 * entity operations.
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
 * uncommitted changes. They run one at a time and stop at the first failure. They also stay on that
 * thread when transaction ownership cannot be determined, or when the DAO's {@code dataSource()} returns {@code null}.
 * If the ownership check reports an interruption of the caller, its interrupt status is restored.</p>
 *
 * <p><b>Streams and Connection Holding:</b> Join-loading {@code stream(...)} methods are lazily
 * evaluated and keep the parent query cursor's connection open while per-batch join queries execute.
 * Outside a transaction, ensure the connection pool can supply at least two concurrent connections
 * (and additional capacity when multiple parent streams run concurrently); inside a transaction,
 * the JDBC driver must support issuing nested join queries on the same connection while the outer
 * {@code ResultSet} is open. Always close the returned stream (for example, via {@code try-with-resources}).</p>
 *
 * <p><b>Parallel Loading Thread Safety:</b> Do not mutate the target entity instances or the input
 * collection concurrently while parallel join loads are in flight. Parallel joins wait for started
 * actions to finish, even if a later submission fails or the executor cancels a running task.
 * Cancellation cannot undo a completed database write. A supplied executor must run or explicitly
 * reject each task, or cancel its future. Silently discarding queued work can leave the caller
 * waiting indefinitely.</p>
 *
 * <p><b>Spring Connection Acquisition Failures:</b> Under Spring-managed data sources, connection
 * acquisition failures may throw Spring's {@code CannotGetJdbcConnectionException}. Checked
 * sequential join operations propagate it directly (except when a registered unchecked child DAO
 * executes a sequential join read or delete on a checked parent, in which case an
 * {@link java.sql.SQLException}-caused acquisition failure is translated to
 * {@link com.landawn.abacus.exception.UncheckedSQLException}), whereas checked {@link Executor} and
 * {@code inParallel = true} overloads unwrap an {@link java.sql.SQLException}-caused
 * {@code CannotGetJdbcConnectionException} into its {@link java.sql.SQLException} cause (while
 * propagating one with a non-{@code SQLException} cause unconverted); however, {@link Executor} and
 * {@code inParallel = true} deletes inside an active transaction, when transaction ownership cannot be
 * determined, or when {@code dataSource()} returns {@code null} take the sequential calling-thread
 * fallback without using the executor and follow the sequential rules. Unchecked join read/delete operations translate
 * {@link java.sql.SQLException}-caused acquisition failures into
 * {@link com.landawn.abacus.exception.UncheckedSQLException}, except when a registered checked child
 * DAO executes a sequential join read or delete, when opening a transaction for sequential
 * multi-property or multi-entity (including single-property) deletes, or when the cause is not an
 * {@link java.sql.SQLException} (in all of which cases {@code CannotGetJdbcConnectionException}
 * propagates directly, including for unchecked {@link Executor} and {@code inParallel = true} deletes
 * taking the sequential calling-thread fallback).</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 *
 * @see JoinEntityHelper
 * @see ReadOnlyJoinEntityHelper
 * @see CrudJoinEntityHelper
 * @see UncheckedJoinEntityHelper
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
