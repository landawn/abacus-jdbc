/*
 * Copyright 2002-2019 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

/**
 * Transaction participation policies used by {@link com.landawn.abacus.jdbc.annotation.Transactional}.
 *
 * <p>Each constant describes how a DAO method should behave relative to any transaction that is
 * already active when the method is invoked: join it, require it, suspend it, or refuse it, and
 * whether a new transaction should be created when none exists.</p>
 *
 * <p>The calling thread's current transaction for the DAO's data source can be a {@link SqlTransaction}
 * or a Spring-managed transaction that owns the connection. A connection bound only for Spring synchronization
 * does not count. See {@link JdbcUtil#isInTransaction(javax.sql.DataSource)}.</p>
 *
 * <p>{@link com.landawn.abacus.jdbc.annotation.Transactional#isolationLevel()} applies to scopes opened by
 * {@link #REQUIRED}, {@link #MANDATORY} and {@link #REQUIRES_NEW}. Spring controls isolation when an existing
 * Spring-managed transaction owns the connection. With these three, {@link IsolationLevel#NONE} is rejected with
 * {@link IllegalArgumentException} at DAO creation. The other propagation modes ignore this setting.</p>
 *
 * <p>For a live query, Java or Abacus stream, {@code Seq} or {@link java.util.Iterator}, only {@link #SUPPORTS}
 * and {@link #MANDATORY} can preserve the caller's execution context after the method returns. An incompatible
 * declared return type causes {@link UnsupportedOperationException} at DAO creation. A broader declared type
 * that hides such a result can fail at invocation.</p>
 *
 * @see com.landawn.abacus.jdbc.annotation.Transactional
 * @see com.landawn.abacus.jdbc.annotation.Transactional#propagation()
 */
public enum Propagation {

    /**
     * Support a current transaction, create a new one if none exists.
     *
     * <p>This is the default and most commonly used propagation behavior; it is the value
     * returned by {@link com.landawn.abacus.jdbc.annotation.Transactional#propagation()} when
     * the element is not specified. If a transaction is already active, the method participates
     * in it (in a nested scope). If no transaction exists, a new one is created for the method execution, committed when
     * the method returns normally and rolled back when it throws. A failure (any exception or error) escaping the method
     * marks a joined transaction rollback-only: its outermost commit then rolls back.</p>
     *
     * <p>Use this for methods that need transactional behavior regardless of whether the
     * transaction is new or inherited from an outer call.</p>
     */
    REQUIRED,

    /**
     * Support a current transaction, execute non-transactionally if none exists.
     *
     * <p>This behavior is flexible - the method can work with or without a transaction.
     * If a transaction exists, the method will participate in it. If no transaction
     * exists, the method will execute without transactional behavior.</p>
     *
     * <p>Use this for methods that can benefit from transactions when available
     * but don't require them, such as read-only operations.</p>
     */
    SUPPORTS,

    /**
     * Support a current transaction, throw an exception if none exists.
     *
     * <p>This behavior requires that a transaction already be active when the method
     * is called. If no transaction exists, an {@link IllegalStateException} will be thrown.
     * The method will never create a new transaction: it runs in a nested scope of the existing one, and a failure (any
     * exception or error) escaping the method marks that transaction rollback-only.</p>
     *
     * <p>Use this for methods that must be part of a larger transactional operation
     * and should never execute outside a transaction context.</p>
     */
    MANDATORY,

    /**
     * Create a new transaction, and suspend the current transaction if one exists.
     *
     * <p>This behavior always creates a new transaction. If a transaction is already
     * active, it will be suspended until the new transaction completes. The new transaction
     * commits or rolls back independently; visibility and lock contention still depend on the
     * database isolation level and any locks held by the suspended transaction.</p>
     *
     * <p>Use this for operations that should be committed or rolled back independently
     * of the calling transaction, such as audit logging or error reporting.</p>
     */
    REQUIRES_NEW,

    /**
     * Execute non-transactionally, suspend the current transaction if one exists.
     *
     * <p>This behavior ensures that the method never executes within a transaction.
     * If a transaction is active when the method is called, it will be suspended
     * until the method completes.</p>
     *
     * <p>Use this for operations that should not be part of any transaction,
     * such as sending notifications or performing operations that should not
     * be rolled back.</p>
     */
    NOT_SUPPORTED,

    /**
     * Execute non-transactionally, throw an exception if a transaction exists.
     *
     * <p>This is the most restrictive behavior - the method will only execute
     * if no transaction is currently active. If a transaction exists, an
     * {@link IllegalStateException} will be thrown.</p>
     *
     * <p>Use this for operations that must never execute within a transaction
     * and should fail fast if called from within a transactional context.</p>
     */
    NEVER
}
