/*
 * Copyright (C) 2026 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.jdbc;

import java.io.Serial;

/**
 * Thrown by the outermost {@link SqlTransaction#commit()} of a transaction marked rollback-only
 * ({@link SqlTransaction.Status#MARKED_ROLLBACK}), after the transaction has been rolled back: none of its work was committed,
 * and the caller must not take it for committed. It plays the role of Spring's {@code UnexpectedRollbackException}.
 * For a transaction that participates in a Spring-managed transaction, the rollback is the rollback-only mark of the Spring
 * transaction, which rolls back the work when it completes.
 *
 * <p>A transaction is marked rollback-only when a nested scope</p>
 * <ul>
 *   <li>ends without a successful commit, typically because its work threw and the code around it caught that failure and
 *       carried on;</li>
 *   <li>is never completed, so that the completion of an enclosing scope exits it; or</li>
 *   <li>cannot restore the previous isolation level on its entry or exit.</li>
 * </ul>
 *
 * <p>If the rollback itself fails, its failure is thrown instead, with the reason the commit failed attached as a suppressed
 * {@link IllegalStateException} (a participating transaction's work may then still be committed by Spring). After a successful
 * rollback, an {@link Error} of a rollback action, or a failure of the connection cleanup that is not only logged, is thrown
 * with this exception attached.</p>
 *
 * <p>{@link JdbcUtil#callInTransaction(javax.sql.DataSource, com.landawn.abacus.util.Throwables.Callable) callInTransaction},
 * {@link JdbcUtil#runInTransaction(javax.sql.DataSource, com.landawn.abacus.util.Throwables.Runnable) runInTransaction} and
 * DAO methods annotated with {@link com.landawn.abacus.jdbc.annotation.Transactional @Transactional} propagate it.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSource)) {
 *     orderDao.insert(order);
 *     try {
 *         auditDao.writeAudit(order); // a @Transactional DAO method: its failure marks the transaction rollback-only
 *     } catch (SQLException e) {
 *         logger.warn("audit failed", e);
 *     }
 *     tran.commit(); // rolls back and throws RollbackOnlyException: the order was not inserted
 * }
 * }</pre>
 *
 * @see SqlTransaction#commit()
 * @see SqlTransaction.Status#MARKED_ROLLBACK
 */
public class RollbackOnlyException extends IllegalStateException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Constructs a {@code RollbackOnlyException} with the specified detail message.
     *
     * @param message the detail message
     */
    public RollbackOnlyException(final String message) {
        super(message);
    }
}
