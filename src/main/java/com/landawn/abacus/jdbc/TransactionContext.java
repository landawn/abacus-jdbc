/*
 * Copyright (C) 2015 HaiYang Li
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

import static com.landawn.abacus.jdbc.JdbcFailures.addSuppressed;
import static com.landawn.abacus.jdbc.JdbcFailures.logCapturingError;
import static com.landawn.abacus.jdbc.JdbcFailures.mergePreservingVmError;
import static com.landawn.abacus.jdbc.JdbcUtil.logCleanupFailure;
import static com.landawn.abacus.jdbc.JdbcUtil.logSafely;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.SqlTransaction.CreatedBy;
import com.landawn.abacus.jdbc.SqlTransaction.Status;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * The state one database transaction shares among its nested scopes: the connection, the status, the rollback-only mark,
 * the rollback actions and the stack of open scopes. Every {@link JdbcUtil#beginTransaction(javax.sql.DataSource)} call
 * on the same thread and data source returns a new {@link SqlTransaction} handle (a scope) over one context; only the
 * outermost scope of a transaction of its own commits or rolls back the connection (a transaction participating in a
 * Spring-managed transaction leaves the connection and its outcome to Spring).
 *
 * <p>Each scope records whether it has completed, so a scope's paired cleanup call ({@code rollbackIfNotCommitted()} or
 * {@code close()}) after its {@code commit()} is recognised by the scope itself. A scope that completes while scopes opened
 * inside it are still open exits them first: they were never completed, so the transaction is marked rollback-only, and a
 * {@code commit()} of the completing scope throws ({@link RollbackOnlyException} once the outermost scope has rolled back,
 * {@link IllegalStateException} for a nested one), as does a later {@code commit()} of an exited scope, of a scope that
 * ended without a commit (rolled back, or its commit failed), or of one that committed ({@code commit()} may be called only
 * once per scope). An outermost {@code commit()} of a transaction marked
 * rollback-only rolls back and throws {@link RollbackOnlyException}; until then, the transaction still accepts new scopes,
 * whose work is rolled back with it. A rollback that
 * fails (for a participating transaction: the rollback-only mark of the Spring-managed transaction, also one that does not
 * reach every transaction deciding the outcome) throws its own failure instead, and so does a connection cleanup that fails
 * after the rollback; such a {@code commit()} attaches the reason it failed, worded after the rollback's outcome.</p>
 *
 * <p>Not thread-safe: a context is used only on the thread that created it (enforced by {@link #assertOwnerThread()}).
 * {@link #status()} may be read from any thread, and so may {@link #assertDeferredQueryCanRun()} be called, which reads the
 * volatile status and the completion of the Spring transaction participated in only: a lazy stream that a query prepared in
 * the transaction returned may run on a parallel stream's worker threads. {@link #toString()} reads nothing that changes,
 * so the contexts of other threads may be logged.</p>
 */
@SuppressWarnings("resource")
final class TransactionContext {

    /**
     * Logger for transaction lifecycle events; logs under {@link SqlTransaction}'s name, as before the split.
     */
    private static final Logger logger = LoggerFactory.getLogger(SqlTransaction.class);

    /**
     * Process-local sequence number appended to the timestamp of {@link #_timedId}.
     */
    private static final AtomicLong transactionIdSequence = new AtomicLong();

    private final Thread _ownerThread;
    private final CreatedBy _creator;

    /**
     * Diagnostic ID combining the data source identity hash, owner thread, creator, timestamp and a process-local sequence.
     * Never used for transaction lookup because identity hash codes can collide.
     */
    private final String _timedId; //NOSONAR

    private final javax.sql.DataSource _ds; //NOSONAR

    private final Connection _conn; //NOSONAR

    private final boolean _closeConnection; //NOSONAR

    /**
     * Whether this transaction participates in the Spring-managed transaction that owns the connection: it then never
     * changes, commits or rolls back the connection, and a rollback marks the Spring transaction rollback-only instead.
     */
    private final boolean _springParticipating; //NOSONAR

    /**
     * Whether the connection was acquired through Spring's {@code DataSourceUtils} (Spring participation was enabled on the
     * thread when the transaction began): it is then released to Spring, whatever the thread's setting is when the
     * transaction completes.
     */
    private final boolean _acquiredThroughSpring; //NOSONAR

    // Spring also binds a connection when it only synchronizes its lifetime, e.g. SUPPORTS.
    // Retain its original holder only until cleanup, even if Spring temporarily suspends it.
    private JdbcUtil.SpringBinding _localSpringBinding;

    /**
     * For a participating transaction, the resource Spring bound to the data source for the transaction it participates in
     * (its connection holder): while Spring binds another one, or none, the transaction is hidden from
     * {@link #getTransaction(javax.sql.DataSource, CreatedBy)}. Held strongly for the transaction's lifetime. WHY not weakly
     * once its scopes have ended, as was tried: the DAO caches don't wait for the holder's garbage collection (it proves no
     * settlement, see {@code SpringTransactionOwners}), so holding it weakly only added a "collected means completed" case to
     * the checks of a {@code SqlTransaction} the application keeps, and of the queries prepared in it.
     */
    private final Object _springResource; //NOSONAR

    /**
     * For a participating transaction, the Spring transaction it participates in as its transaction manager reports it to a
     * {@link SpringTransactionTracker} (see {@link #hasParticipatedTransactionCompleted()}); {@code null} only for a
     * non-participating transaction. Tracking must be registered before the Spring transaction begins.
     */
    private final SpringTransactionOwners.Owner _springOwner; //NOSONAR

    /**
     * The participating transaction registered under the same key that this one hides (see {@link #putTransaction}), registered
     * again when this one's outermost scope exits, or, if this one completed while a {@code callOutsideTransaction} had the chain
     * suspended, when that method registers the chain's open transactions again (see {@link #compactOpenChain}); {@code null}
     * if none.
     */
    private TransactionContext _shadowed; //NOSONAR

    /**
     * Actions to run (newest first) if the outermost scope ends without a successful commit; {@code null} until the first
     * registration. In a participating transaction they are registered with Spring's transaction synchronization instead,
     * when it is active.
     */
    private RollbackActionLog _rollbackActions; //NOSONAR

    /**
     * Actions to run once the outermost scope has committed (or its commit failed, see {@link #addCommitAction}), in
     * registration order; {@code null} until the first registration. Discarded if the transaction rolls back otherwise. Not
     * used by a participating transaction (see
     * {@link JdbcUtil#runAfterCommit(javax.sql.DataSource, Object, Runnable)}).
     */
    private Map<Object, Runnable> _commitActions; //NOSONAR

    private final boolean _originalAutoCommit; //NOSONAR

    private final int _originalIsolationLevel; //NOSONAR

    private volatile Status _status = Status.ACTIVE; //NOSONAR

    // Set while physical _conn.commit() or _conn.rollback() is in flight so concurrent status() reads
    // never transiently observe FAILED_COMMIT/FAILED_ROLLBACK during a healthy operation, while
    // assertDeferredQueryCanRun() still rejects queries prepared on the completing connection.
    private volatile boolean _completing;

    /**
     * The open scopes, innermost first. Empty once the outermost scope has completed.
     */
    private final Deque<SqlTransaction> _openScopes = new ArrayDeque<>(3); // most transactions need just the outer scope

    // Only the owner thread changes this stack. Its driver and logging callbacks can re-enter
    // while the physical isolation level and the top scope disagree, even committing the outer
    // transaction before a nested rollback can mark it rollback-only.
    private boolean _changingScopes;

    /**
     * The isolation level the connection currently runs at for the innermost open scope ({@link IsolationLevel#DEFAULT}:
     * the connection's original level).
     */
    private IsolationLevel _isolationLevel; //NOSONAR

    /**
     * Constructs a context backed by {@code conn}, optionally participating in the Spring-managed transaction that owns it.
     * A non-participating context captures the connection's auto-commit mode and isolation level, disables auto-commit and
     * applies {@code isolationLevel} (unless it is {@link IsolationLevel#DEFAULT} or already in effect); a participating one
     * leaves the connection untouched. No scope is open yet: {@link #enterScope(IsolationLevel)} opens the first.
     *
     * @param ds the data source the connection came from; must not be {@code null} when {@code closeConnection} or
     *        {@code springParticipating} is {@code true}
     * @param conn the JDBC connection that backs this transaction, must not be {@code null}; acquired by
     *        {@link JdbcUtil#getConnection(javax.sql.DataSource)} on the current thread just before, as it is released the way
     *        that method acquires connections now
     * @param isolationLevel the isolation level of the outermost scope, must not be {@code null} or {@link IsolationLevel#NONE}
     * @param creator the originator type, must not be {@code null}
     * @param closeConnection if {@code true}, the connection is released back to {@code ds} when the transaction completes
     * @param springParticipating whether the transaction participates in the Spring-managed transaction owning {@code conn}
     * @throws IllegalArgumentException if an argument is invalid
     * @throws SQLException if reading or modifying the connection's auto-commit / isolation level fails; the settings this
     *         constructor attempted to change are restored on a best-effort basis first
     */
    TransactionContext(final javax.sql.DataSource ds, final Connection conn, final IsolationLevel isolationLevel, final CreatedBy creator,
            final boolean closeConnection, final boolean springParticipating) throws IllegalArgumentException, SQLException {
        this(ds, conn, isolationLevel, creator, closeConnection, springParticipating, null);
    }

    @SuppressWarnings("deprecation")
    TransactionContext(final javax.sql.DataSource ds, final Connection conn, final IsolationLevel isolationLevel, final CreatedBy creator,
            final boolean closeConnection, final boolean springParticipating, final JdbcUtil.SpringBinding localBinding)
            throws IllegalArgumentException, SQLException {
        N.checkArgument(ds != null || !closeConnection, "'ds' must not be null when 'closeConnection' is true");
        N.checkArgument(ds != null || !springParticipating, "'ds' must not be null when 'springParticipating' is true");
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotNull(isolationLevel, cs.isolationLevel);
        N.checkArgument(isolationLevel != IsolationLevel.NONE,
                "'isolationLevel' must not be NONE because Connection.TRANSACTION_NONE is not a usable transaction isolation level");
        N.checkArgNotNull(creator, cs.creator);

        _ownerThread = Thread.currentThread();
        _creator = creator;
        _timedId = System.identityHashCode(ds) + "_" + _ownerThread.threadId() + "_" + creator.ordinal() + "_" + System.currentTimeMillis() + "_"
                + transactionIdSequence.incrementAndGet();
        _ds = ds;
        _conn = conn;
        _closeConnection = closeConnection;
        _springParticipating = springParticipating;
        _localSpringBinding = localBinding;
        _acquiredThroughSpring = springParticipating || localBinding != null || JdbcUtil.isSpringTransactionalUsed(ds);
        _springResource = springParticipating ? JdbcUtil.boundSpringResource(ds) : null;
        _springOwner = springParticipating ? SpringTransactionOwners.require(_springResource) : null;

        if (springParticipating) {
            // Spring owns the connection's state: it set auto-commit and isolation for its transaction and restores them when
            // the transaction completes. Changing them here would alter Spring's transaction, so they are neither read nor set.
            _isolationLevel = IsolationLevel.DEFAULT;
            _originalAutoCommit = false;
            _originalIsolationLevel = Connection.TRANSACTION_NONE;

            if (_springOwner.synchronization() == null) {
                // WHY: under SYNCHRONIZATION_NEVER, a participating SqlTransaction opened after
                // PROPAGATION_NESTED began (or inside another manager's savepoint() callback before afterBegin)
                // was not registered when the boundary was created; seed its rollback log with fresh per-log
                // marks for each active scope and pending reservation in exact chronological order.
                final List<Object> activeNestedEntries = _springOwner.activeUnsynchronizedNestedEntries();
                if (!activeNestedEntries.isEmpty()) {
                    _rollbackActions = new RollbackActionLog();
                    for (final Object entry : activeNestedEntries) {
                        if (entry instanceof final RollbackActionLog.SavepointReservation reservation) {
                            _rollbackActions.mark(reservation);
                        } else {
                            _rollbackActions.mark(entry);
                        }
                    }
                }
            }

            logSafely(() -> logger.info("Started transaction(id={}) participating in the Spring-managed transaction", _timedId));
            return;
        }

        _isolationLevel = isolationLevel;
        _originalAutoCommit = conn.getAutoCommit();
        _originalIsolationLevel = conn.getTransactionIsolation();
        if (localBinding != null) {
            localBinding.captureTargets();
        }

        // Only settings this constructor attempted to change are restored on failure.
        boolean autoCommitAttempted = false;
        boolean isolationAttempted = false;

        try {
            if (_originalAutoCommit) {
                autoCommitAttempted = true;
                conn.setAutoCommit(false);
            }

            // Avoid a redundant driver call: some drivers reject even reapplying the same isolation level.
            if (isolationLevel != IsolationLevel.DEFAULT && isolationLevel.intValue() != _originalIsolationLevel) {
                isolationAttempted = true;
                conn.setTransactionIsolation(isolationLevel.intValue());
            }

            // WHY inside try: an appender Error (non-LinkageError) must still restore autoCommit/isolation
            // before beginTransaction releases the connection.
            logSafely(() -> {
                logger.info("Started transaction(id={}, isolationLevel={}, closeConnection={})", _timedId, _isolationLevel, _closeConnection);
                logger.debug("Original connection state for transaction(id={}): autoCommit={}, isolationLevel={}", _timedId, _originalAutoCommit,
                        _originalIsolationLevel);
            });
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            Throwable failure = e;
            if (autoCommitAttempted) {
                try {
                    conn.setAutoCommit(_originalAutoCommit);
                } catch (final Throwable restoreException) { //NOSONAR - still restore the isolation level
                    failure = mergePreservingVmError(failure, restoreException);
                }
            }

            if (isolationAttempted) {
                try {
                    restoreConnectionIsolation(_originalIsolationLevel);
                } catch (final Throwable restoreException) { //NOSONAR
                    failure = mergePreservingVmError(failure, restoreException);
                }
            }

            throw JdbcFailures.rethrow(failure);
        }
    }

    /**
     * Logs {@code failure} as a warning. An appender failure is attached to {@code primaryFailure}, except a
     * {@link VirtualMachineError}, which is returned with {@code primaryFailure} suppressed: suppressed under it, an
     * {@code OutOfMemoryError} of the appender was reported as an ordinary failure.
     *
     * @return the failure to propagate: {@code primaryFailure}, or an appender {@code VirtualMachineError}
     */
    private Throwable warnWithPrimaryFailure(final Throwable failure, final String template, final Throwable primaryFailure) {
        try {
            logSafely(() -> logger.warn(failure, template, _timedId));
        } catch (final Throwable logError) { //NOSONAR - appender Error must not replace primaryFailure or skip cleanup
            if (primaryFailure != null || logError instanceof VirtualMachineError) {
                return mergePreservingVmError(primaryFailure, logError);
            }
        }

        return primaryFailure;
    }

    /**
     * Returns the identifier used in transaction diagnostics, including its creation time.
     *
     * @return the transaction's diagnostic identifier
     */
    String id() {
        return _timedId;
    }

    /**
     * Verifies that the current thread owns this transaction context.
     *
     * @throws IllegalStateException if called from another thread
     */
    void assertOwnerThread() throws IllegalStateException {
        if (_ownerThread != Thread.currentThread()) {
            throw new IllegalStateException("Transaction(id=" + _timedId + ") is bound to thread '" + _ownerThread.getName()
                    + "' and cannot be used from thread '" + Thread.currentThread().getName() + "'");
        }
    }

    /**
     * Returns the shared connection after checking thread ownership, without checking completion.
     *
     * @return the transaction's connection reference, which must only be used while its transaction is open
     * @throws IllegalStateException if called from another thread
     */
    Connection connection() throws IllegalStateException {
        assertOwnerThread();

        return _conn;
    }

    /**
     * Returns the isolation level the connection runs at for the innermost open scope.
     *
     * @return the current isolation level; {@link IsolationLevel#DEFAULT} for a participating transaction
     */
    IsolationLevel isolationLevel() {
        return _isolationLevel;
    }

    /**
     * Returns the physical transaction or Spring-participation state tracked by this context.
     *
     * @return the current transaction status
     */
    Status status() {
        return _status;
    }

    /**
     * Returns whether this context participates in a transaction whose completion belongs to Spring.
     *
     * @return {@code true} for a Spring-participating context
     */
    boolean isSpringParticipating() {
        return _springParticipating;
    }

    /**
     * Returns the number of rollback actions this transaction has recorded itself (not those registered with Spring's
     * transaction synchronization).
     *
     * @return the number of recorded rollback actions
     */
    int rollbackActionCount() {
        return _rollbackActions == null ? 0 : _rollbackActions.size();
    }

    /**
     * Checks that a query prepared on this transaction's connection (from its data source) may still run: while the
     * transaction is open, or, for a transaction participating in a Spring-managed one (whose connection Spring keeps until
     * its own transaction completes), while that Spring transaction runs. Once completed, the connection has been released,
     * to a pool that may hand it to another thread. Only the completion is checked, not the thread:
     * {@code AbstractQuery.assertNotClosed()} checks the owner thread first ({@link #assertOwnerThread()}), while the deferred
     * execution of a query's lazy result (a {@code Stream} the owner thread created) may run on a parallel stream's worker
     * thread, while the owner thread waits for its result; refusing the worker thread failed such streams, which ran fine
     * before. Any thread passes, so such a stream must not be handed to another thread that consumes it while the owner thread
     * goes on using the connection.
     *
     * @throws IllegalStateException if a transaction of its own has completed, or, for a transaction participating in a
     *         Spring-managed transaction, that Spring transaction is known to have completed or to run its completion
     *         callbacks (see {@link #hasParticipatedTransactionCompleted()}); the scope's own completion does not stop a query
     *         from running on Spring's connection
     */
    void assertDeferredQueryCanRun() throws IllegalStateException {
        if (_springParticipating) {
            // WHY: a query prepared in a participating transaction ran after the Spring transaction had completed, on the
            // connection Spring had released by then (or, in its completion callbacks, in a transaction of the connection that
            // Spring's cleanup committed whatever its outcome). Not read from the thread's binding: any thread checks here.
            if (hasParticipatedTransactionCompleted()) {
                throw new IllegalStateException(
                        "Transaction(id=" + _timedId + "): a query prepared in it can't run any more because " + springCompletionReason());
            }

            return;
        }

        // The status and completing flag, not the open scopes: both are volatile and read on another thread here.
        if (_completing) {
            throw new IllegalStateException("Transaction(id=" + _timedId + ") is completing (status: " + _status
                    + "): a query prepared in it can't run any more while the connection is being committed or rolled back");
        }
        if (_status != Status.ACTIVE && _status != Status.MARKED_ROLLBACK) {
            throw new IllegalStateException("Transaction(id=" + _timedId + ") has completed (status: " + _status + "): a query prepared in it can't run"
                    + " any more, as the connection it was prepared on has been released");
        }
    }

    /**
     * Returns the number of open scopes.
     *
     * @return the nesting depth; {@code 0} once the outermost scope has completed
     */
    int depth() {
        return _openScopes.size();
    }

    /**
     * Opens a scope: the first one is the outermost scope, later ones are nested in the innermost open scope. A nested scope
     * requesting an isolation level other than the effective one applies it to the connection until the scope exits;
     * {@link IsolationLevel#DEFAULT} inherits the effective level, and a participating transaction ignores the request.
     *
     * @param isolationLevel the isolation level requested for the scope, must not be {@code null} or {@link IsolationLevel#NONE}
     * @return the new scope
     * @throws IllegalStateException if called from a thread other than the owner thread, while another scope change of this
     *         transaction (opening, committing or ending a scope) is in progress, for example from a driver or logging callback
     *         it runs, or if the transaction is neither {@link Status#ACTIVE} nor {@link Status#MARKED_ROLLBACK} (it has completed)
     * @throws IllegalArgumentException if {@code isolationLevel} is {@code null} or {@link IsolationLevel#NONE}
     * @throws UncheckedSQLException if the connection rejects the requested isolation level; the enclosing scope's level is
     *         restored on a best-effort basis and no scope is opened. If restoration also fails, the transaction
     *         becomes rollback-only and its pending rollback actions run.
     */
    SqlTransaction enterScope(final IsolationLevel isolationLevel) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        return enterScope(isolationLevel, null);
    }

    /**
     * Opens a scope as {@link #enterScope(IsolationLevel)} does, running {@code beforePushLog} (a diagnostic, such as the
     * "reusing" debug log) once the scope is created but before it is pushed: if it throws, no scope is opened and a changed
     * isolation level is restored.
     *
     * @param isolationLevel the isolation level requested for the scope, must not be {@code null} or {@link IsolationLevel#NONE}
     * @param beforePushLog the diagnostic to run before the scope is pushed, or {@code null}
     * @return the new scope
     * @throws IllegalStateException see {@link #enterScope(IsolationLevel)}
     * @throws IllegalArgumentException if {@code isolationLevel} is {@code null} or {@link IsolationLevel#NONE}
     * @throws UncheckedSQLException see {@link #enterScope(IsolationLevel)}
     */
    SqlTransaction enterScope(final IsolationLevel isolationLevel, final Runnable beforePushLog)
            throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertOwnerThread();
        final boolean wasActive = _status == Status.ACTIVE;
        Throwable entryFailure = null;
        beginScopeChange();
        try {
            return pushScope(isolationLevel, beforePushLog);
        } catch (final Throwable e) { //NOSONAR - defer rollback actions until _changingScopes is cleared
            entryFailure = e;
        } finally {
            _changingScopes = false;
        }

        // WHY after clearing _changingScopes: rollback actions (e.g. entity ID setters) may legitimately open
        // a nested scope or close an enclosing scope; running them under _changingScopes == true failed with
        // "cannot change scopes during another scope change".
        if (wasActive && _status == Status.MARKED_ROLLBACK) {
            final ExitResult actionResult = runRollbackActionsUnlessParticipating(entryFailure);
            entryFailure = mergePreservingVmError(entryFailure, actionResult.failure());
            entryFailure = mergePreservingVmError(entryFailure, actionResult.logFailure());
        }
        throw JdbcFailures.rethrow(entryFailure);
    }

    private void beginScopeChange() {
        if (_changingScopes) {
            throw new IllegalStateException("Transaction(id=" + _timedId + ") cannot change scopes during another scope change");
        }
        _changingScopes = true;
    }

    @SuppressWarnings("deprecation")
    private SqlTransaction pushScope(final IsolationLevel isolationLevel, final Runnable beforePushLog) {
        // A transaction marked rollback-only accepts new scopes, as a Spring transaction does: their work is rolled back with it,
        // and its outermost commit() throws RollbackOnlyException. Refused, a REQUIRED DAO method or callInTransaction run after
        // a caught failure threw IllegalStateException before it ran, while plain statements kept running in the transaction.
        if (_status != Status.ACTIVE && _status != Status.MARKED_ROLLBACK) {
            throw new IllegalStateException("Transaction(id=" + _timedId + ") is already: " + _status);
        }

        N.checkArgNotNull(isolationLevel, cs.isolationLevel);
        N.checkArgument(isolationLevel != IsolationLevel.NONE,
                "'isolationLevel' must not be NONE because Connection.TRANSACTION_NONE is not a usable transaction isolation level");

        final boolean nested = !_openScopes.isEmpty();
        // DEFAULT means "do not change the connection": in a nested scope it inherits the effective level.
        final IsolationLevel effectiveIsolationLevel = _springParticipating ? IsolationLevel.DEFAULT
                : nested && isolationLevel == IsolationLevel.DEFAULT ? _isolationLevel : isolationLevel;

        // Compare the physical levels: the constructor already applied the outermost scope's level, and some drivers reject
        // setTransactionIsolation once transaction work has started, even for the current value.
        final boolean isolationChanged = effectiveIsolationLevel != IsolationLevel.DEFAULT
                && toConnectionIsolationLevel(effectiveIsolationLevel) != toConnectionIsolationLevel(_isolationLevel);
        if (isolationChanged) {
            try {
                _conn.setTransactionIsolation(effectiveIsolationLevel.intValue());
            } catch (final SQLException e) {
                final UncheckedSQLException failure = new UncheckedSQLException(e);
                throw JdbcFailures.rethrow(restoreIsolationLevel(_isolationLevel, failure, e));
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                throw JdbcFailures.rethrow(restoreIsolationLevel(_isolationLevel, e, e));
            }
        }

        final SqlTransaction scope = new SqlTransaction(this, !nested, effectiveIsolationLevel);

        // WHY before pushing onto _openScopes: an appender Error (non-LinkageError) from either scope-entry
        // or reuse logging must never leave an unreachable scope leaked on _openScopes or leave a changed
        // isolation level un-restored.
        try {
            logSafely(() -> logger.debug("Entered transaction scope(id={}, isolationLevel={}, depth={})", _timedId, effectiveIsolationLevel,
                    _openScopes.size() + 1));
            if (beforePushLog != null) {
                beforePushLog.run();
            }
        } catch (final Throwable e) { //NOSONAR
            if (isolationChanged) {
                throw JdbcFailures.rethrow(restoreIsolationLevel(_isolationLevel, e, e));
            }
            throw e;
        }

        _openScopes.push(scope);
        _isolationLevel = effectiveIsolationLevel;

        return scope;
    }

    /**
     * Attempts to set the connection back to {@code isolationLevel} after a failed change (the driver may have applied the
     * change before reporting the failure). If that fails too, an {@link Status#ACTIVE} transaction is marked rollback-only
     * and its pending rollback actions run (unless it participates in a Spring-managed transaction). Ordinary restoration
     * and rollback action failures are attached to {@code failure}.
     *
     * @param isolationLevel the scope level to restore ({@link IsolationLevel#DEFAULT}: the connection's original level)
     * @param failure the failure to propagate
     * @param original the exception the failed change threw (the cause of {@code failure}, or {@code failure} itself), not
     *        attached again if the restore rethrows it
     * @return the failure to propagate, with a {@link VirtualMachineError} taking precedence over ordinary failures
     */
    private Throwable restoreIsolationLevel(final IsolationLevel isolationLevel, final Throwable failure, final Throwable original) {
        try {
            restoreConnectionIsolation(toConnectionIsolationLevel(isolationLevel));
        } catch (final Throwable restoreException) { //NOSONAR - mark rollback-only; callers run pending rollback actions after clearing _changingScopes
            // A driver may apply a change before throwing. If the compensating change also fails,
            // the connection can no longer be trusted to provide the isolation the caller requested.
            // A driver can rethrow the same SQLException, already present as the cause of failure.
            if (_status == Status.ACTIVE) {
                _status = Status.MARKED_ROLLBACK;
            }
            return restoreException == original ? failure : mergePreservingVmError(failure, restoreException);
        }

        return failure;
    }

    /**
     * Exits {@code scope}, which must be the innermost open scope. Exiting the outermost scope unregisters the transaction
     * from the thread; exiting a nested scope restores the enclosing scope's isolation level on the connection when it
     * differs.
     *
     * @param scope the innermost open scope
     * @param forceExit if {@code true}, the scope is exited even when the enclosing scope's isolation level cannot be
     *        restored, and the transaction is marked {@link Status#MARKED_ROLLBACK}: an {@link SQLException} is logged, while
     *        any other failure (also a checked exception the driver does not declare) is propagated once the exit has been
     *        recorded; if {@code false}, such a failure leaves the scope open (for a retry) and propagates
     * @return any appender failure captured while logging the nested scope exit, or {@code null}
     * @throws IllegalStateException if {@code scope} is not the innermost open scope
     * @throws UncheckedSQLException if {@code forceExit} is {@code false} and the connection rejects restoring the enclosing
     *         scope's isolation level
     */
    private Throwable exitScope(final SqlTransaction scope, final boolean forceExit) throws IllegalStateException, UncheckedSQLException {
        if (_openScopes.peek() != scope) {
            throw new IllegalStateException("Transaction(id=" + _timedId + "): the scope to exit is not the innermost open scope");
        }

        _openScopes.pop();

        if (_openScopes.isEmpty()) {
            // A participating transaction this one hid (see putTransaction) is registered again, unless it has completed meanwhile.
            // While a callOutsideTransaction (of any handle under the key, or JdbcUtil's) has suspended the chain, nothing found here
            // holds this one: it stays in the suspended chain, whose open transactions that method registers again (compactOpenChain).
            final TransactionContext head = _creator.current(_ds);
            if (head != null) {
                _creator.replace(_ds, head.unlink(this));
            }

            return null;
        }

        final SqlTransaction enclosing = _openScopes.peek();
        final IsolationLevel preIsolationLevel = _isolationLevel;

        _isolationLevel = enclosing.isolationLevel();

        Throwable forcedExitFailure = null;
        Throwable logFailure = null;

        // Restore only when the effective level actually changes: some drivers reject even reapplying the current value.
        if (toConnectionIsolationLevel(_isolationLevel) != toConnectionIsolationLevel(preIsolationLevel)) {
            try {
                restoreConnectionIsolation(toConnectionIsolationLevel(_isolationLevel));
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                if (forceExit) {
                    // The cleanup path: exit anyway (a retry would keep failing, e.g. on PostgreSQL). The enclosing scope can no
                    // longer run at its own isolation level, so the transaction must not commit.
                    if (_status == Status.ACTIVE) {
                        _status = Status.MARKED_ROLLBACK;
                    }

                    if (!(e instanceof SQLException)) {
                        forcedExitFailure = e;
                    }

                    // WHY kept separate from forcedExitFailure: an appender Error on an SQLException warning must not
                    // masquerade as a semantic exit failure and demote a later rollback failure or RollbackOnlyException.
                    // WHY attach SQLException to warnLogError: if logging itself fails, the swallowed SQLException would
                    // otherwise be silently lost; non-SQLException failures already propagate via forcedExitFailure, so
                    // attaching them here would create a suppression cycle when logFailure is suppressed on forcedExitFailure.
                    final Throwable warnLogError = logCapturingError(() -> logger.warn(e,
                            "Failed to restore isolation level for transaction(id={}) to {}; exited scope and marked for rollback", _timedId, _isolationLevel));
                    if (warnLogError != null) {
                        if (e instanceof SQLException) {
                            addSuppressed(warnLogError, e);
                        }
                        logFailure = mergePreservingVmError(logFailure, warnLogError);
                    }
                } else {
                    // Undo the exit so it can be retried by the scope's cleanup call.
                    final IsolationLevel failedTargetIsolationLevel = _isolationLevel;
                    _openScopes.push(scope);
                    _isolationLevel = preIsolationLevel;

                    final Throwable failure = e instanceof SQLException sqlException ? new UncheckedSQLException(sqlException) : e;

                    // The driver may have changed the physical isolation before reporting the failure.
                    final Throwable propagating = restoreIsolationLevel(preIsolationLevel, failure, e);

                    JdbcFailures.logBeforeThrowing(
                            () -> logger.warn(e, "Failed to restore isolation level for transaction(id={}) to {}", _timedId, failedTargetIsolationLevel),
                            propagating);

                    throw JdbcFailures.rethrow(propagating);
                }
            }
        }

        // WHY returned instead of thrown on normal exit: the scope is already popped and isolation restored, so an appender
        // Error must let the caller finish state transitions (markCommitted / springCommitFailure / leaked-scope handling)
        // before propagating or suppressing the log failure.
        logFailure = logCapturingError(
                () -> logger.debug("Left nested transaction scope(id={}, isolationLevel={}, depth={})", _timedId, _isolationLevel, _openScopes.size()),
                logFailure);

        if (forcedExitFailure != null) {
            throw JdbcFailures.rethrow(mergePreservingVmError(forcedExitFailure, logFailure));
        }

        return logFailure;
    }

    private record ExitResult(Throwable failure, Throwable logFailure) {
        static final ExitResult NONE = new ExitResult(null, null);
    }

    private boolean hasLeakedScopesAbove(final SqlTransaction scope) {
        if (_openScopes.peek() == scope) {
            return false;
        }

        // Reject a handle from another context before any cleanup can mark that handle completed.
        if (!_openScopes.contains(scope)) {
            throw new IllegalStateException("Transaction(id=" + _timedId + "): the scope is not open");
        }
        return true;
    }

    /**
     * Exits, innermost first, the scopes opened inside {@code scope} that are still open: they were never completed, so their
     * work cannot be committed. The transaction is marked rollback-only. Every leaked scope is exited even if
     * restoring an isolation level fails. The caller exits its own scope and handles rollback actions.
     *
     * @param scope an open scope
     * @return an {@link ExitResult} separating failures while exiting a scope from failures while logging the leak
     */
    private ExitResult exitLeakedScopesAbove(final SqlTransaction scope) {
        Throwable failure = null;
        Throwable logFailure = null;

        while (_openScopes.peek() != scope) {
            final SqlTransaction leaked = _openScopes.peek();

            // Its own commit() must not report its work as committed later: see commit(SqlTransaction).
            leaked.markExitedByEnclosingScope();

            if (_status == Status.ACTIVE) {
                _status = Status.MARKED_ROLLBACK;
            }

            try {
                logFailure = mergePreservingVmError(logFailure, exitScope(leaked, true));
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                failure = mergePreservingVmError(failure, e);
            }

            // WHY after exitScope and tracked in logFailure: an appender Error must neither leave leaked scopes on
            // _openScopes nor demote a semantic rollback/leak failure.
            logFailure = logCapturingError(
                    () -> logger.warn("A nested scope of transaction(id={}) was never completed; the transaction is marked for rollback", _timedId),
                    logFailure);
        }

        // ID setters can call close() or beginTransaction(). Leave them to the caller after it has
        // exited its own scope, otherwise reentrant cleanup can roll back the connection twice.
        return new ExitResult(failure, logFailure);
    }

    /**
     * Returns the failure of a {@code commit()} that found scopes opened inside the committing scope still open, according to
     * the transaction's status: a {@link RollbackOnlyException} once the outermost scope has rolled the transaction back (or
     * marked the Spring-managed transaction it participates in rollback-only), and an {@link IllegalStateException} while the
     * transaction is only marked for rollback (the committing scope is a nested one) or after the outermost scope failed to
     * roll it back.
     *
     * @return the failure to throw, or to attach to the failure thrown instead
     */
    private IllegalStateException leakedScopeException() {
        final String message = "Transaction(id=" + _timedId + ") cannot be committed: a scope opened inside the committing scope was never completed"
                + " (a commit() or rollbackIfNotCommitted()/close() call is missing, e.g. no finally block); the transaction " + rollbackOutcome();

        return _status == Status.ROLLED_BACK ? new RollbackOnlyException(message) : new IllegalStateException(message);
    }

    /**
     * Describes what has become of a transaction whose work can't be committed, according to its status: rolled back by the
     * outermost scope (for a participating transaction: to be rolled back by the Spring-managed transaction, which the
     * outermost scope marked rollback-only), not rolled back because that rollback (or mark) failed, not committed by the
     * outermost scope (for a participating transaction: the Spring-managed transaction had completed before it, see
     * {@link Status#FAILED_COMMIT}), or marked for rollback while the outermost scope is still open.
     *
     * @return the description, to follow "the transaction " in a message
     */
    private String rollbackOutcome() {
        if (_completing && (_status == Status.ACTIVE || _status == Status.MARKED_ROLLBACK)) {
            return "is completing";
        }

        if (_status == Status.ROLLED_BACK) {
            // A participating transaction's rollback only marks the Spring transaction, which rolls back when it completes.
            return _springParticipating ? "will be rolled back by the Spring-managed transaction it participates in, which has been marked rollback-only"
                    : "has been rolled back";
        }

        if (_status == Status.FAILED_COMMIT) {
            // WHY: a commit() after the outermost one had failed this way said that the transaction "is marked for rollback".
            return _springParticipating
                    ? "could not be committed: the Spring-managed transaction it participates in had completed before its commit, and decided the"
                            + " outcome of its work"
                    : "could not be committed";
        }

        if (_status == Status.ACTIVE && _springParticipating) {
            return "participates in a Spring-managed transaction that has already completed";
        }
        return _status == Status.FAILED_ROLLBACK ? "could not be rolled back" : "is marked for rollback";
    }

    /**
     * Returns the failure of an outermost {@code commit()} that rolled back a transaction a nested scope marked rollback-only,
     * according to the outcome of that rollback: a {@link RollbackOnlyException} once the transaction has been rolled back (for
     * a participating transaction: once the Spring-managed transaction has been marked rollback-only, which then rolls back the
     * work), and an {@link IllegalStateException} if it could not be.
     *
     * @return the failure to throw, or to attach to the failure of the rollback (or of the cleanup after it) thrown instead
     */
    private IllegalStateException rollbackOnlyException() {
        final String reason = "a nested operation marked it rollback-only (a scope did not commit or its isolation could not be restored)";

        if (_status != Status.ROLLED_BACK) {
            return new IllegalStateException("Transaction(id=" + _timedId + ") cannot be committed: " + reason + "; the transaction could not be rolled back");
        }

        // The rollback of a participating transaction marks the Spring transaction, which rolls back when it completes: saying
        // that the transaction "has been rolled back" claimed more than had happened.
        return _springParticipating
                ? new RollbackOnlyException("Transaction(id=" + _timedId + ") cannot be committed: " + reason + "; the transaction " + rollbackOutcome())
                : new RollbackOnlyException("Transaction(id=" + _timedId + ") has been rolled back instead of committed: " + reason);
    }

    /**
     * Commits {@code scope}: see {@link SqlTransaction#commit()}.
     *
     * @param scope the scope to commit
     */
    void commit(final SqlTransaction scope) throws IllegalStateException, UncheckedSQLException {
        assertOwnerThread();

        if (scope.isCompleted()) {
            if (scope.isExitedByEnclosingScope()) {
                // An enclosing scope completed first and exited this one: its work can't be committed, so returning normally would
                // report it as committed. The outcome is worded after the status: it used to follow whether scopes were still open,
                // which reported a transaction whose rollback (or Spring mark) had failed as rolled back.
                throw new IllegalStateException("Transaction(id=" + _timedId + ") scope cannot be committed: an enclosing scope completed while it was"
                        + " still open and exited it; the transaction " + rollbackOutcome());
            }

            if (scope.isOutermost() ? _status == Status.COMMITTED : scope.isCommitted()) {
                // As in Spring: a repeated commit() was ignored, which hid the bug of calling it twice, and for a nested scope
                // returned normally even after the transaction had rolled back the scope's work.
                throw new IllegalStateException("Transaction(id=" + _timedId + ") scope has already been committed (status: " + _status
                        + "): commit() may be called only once per scope");
            }

            // The scope ended without a commit: it was rolled back (rollback(), rollbackIfNotCommitted() or close()), or its commit
            // failed (RollbackOnlyException, a failed database commit). Returning normally reported its work as committed.
            throw new IllegalStateException("Transaction(id=" + _timedId + ") scope cannot be committed: it has already ended without a commit (it was"
                    + " rolled back, or its commit failed); the transaction " + rollbackOutcome());
        }

        finishScope(scope, true);
    }

    private void finishScope(final SqlTransaction scope, final boolean commit) {
        // exitScope unlinks the last handle before JDBC commits or rolls back. A callback could then
        // begin a separate transaction on Spring's still-bound connection and reverse that outcome.
        // Hide just this holder through driver calls, completion actions and connection reset.
        final javax.sql.DataSource key = scope.isOutermost() && _localSpringBinding != null ? _localSpringBinding.suspend() : null;
        try {
            if (commit) {
                commitOpenScope(scope);
            } else {
                endWithoutCommit(scope);
            }
        } finally {
            if (key != null) {
                JdbcUtil.resumeSpringTransactional(key);
            }
        }
    }

    private void commitOpenScope(final SqlTransaction scope) {
        final boolean wasActive = _status == Status.ACTIVE;
        // Scopes opened inside this one and still open were never completed: their work can't be committed.
        boolean leaked = false;
        boolean enteredExit = false;
        // Throws, leaving the scope open for its cleanup call to retry, if a nested exit cannot restore the isolation level.
        ExitResult leakedExit = ExitResult.NONE;
        Throwable exitLogFailure = null;
        Throwable exitFailure = null;
        beginScopeChange();
        try {
            // Check leaked scopes after beginScopeChange() so a re-entrant commit() on the scope being exited
            // reports "cannot change scopes during another scope change", matching endWithoutCommit().
            leaked = hasLeakedScopesAbove(scope);
            enteredExit = true;
            if (leaked) {
                leakedExit = exitLeakedScopesAbove(scope);
            }
            exitLogFailure = exitScope(scope, false);
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            exitFailure = e;
            if (enteredExit && _openScopes.peek() != scope) {
                // Scope was already popped; mark it completed so close()/rollbackIfNotCommitted() remains a safe no-op
                // instead of failing on a missing scope.
                scope.markCompleted();
            }
        } finally {
            _changingScopes = false;
        }

        if (exitFailure != null) {
            if (!enteredExit) {
                throw JdbcFailures.rethrow(exitFailure);
            }

            // A VirtualMachineError among the collected failures propagates instead of exitFailure, with exitFailure suppressed.
            Throwable propagating = mergePreservingVmError(exitFailure, leakedExit.failure());

            // If exitScope threw after popping the outermost scope (e.g., an Error inside unlink/replace), roll back
            // and release the connection so scope.markCompleted() cannot turn caller cleanup into a connection leak.
            if (scope.isOutermost() && _openScopes.isEmpty()) {
                try {
                    propagating = mergePreservingVmError(propagating, executeRollback());
                } catch (final Throwable rollbackEx) { //NOSONAR - preserve exitFailure alongside rollback failure
                    propagating = mergePreservingVmError(propagating, rollbackEx);
                }
                if (leaked) {
                    exitFailure.addSuppressed(leakedScopeException());
                }
            } else if (leaked || (wasActive && _status == Status.MARKED_ROLLBACK)) {
                if (leaked) { // say why the transaction is now rollback-only, too
                    exitFailure.addSuppressed(leakedScopeException());
                }
                // Run rollback actions after clearing _changingScopes so callbacks (e.g., ID setters) can open/close scopes.
                // Covers both leaked scopes and a nested exit whose compensating isolation restore failed.
                final ExitResult actionResult = runRollbackActionsUnlessParticipating(propagating);
                propagating = mergePreservingVmError(propagating, actionResult.failure());
                propagating = mergePreservingVmError(propagating, actionResult.logFailure());
            }
            propagating = mergePreservingVmError(propagating, leakedExit.logFailure());

            throw JdbcFailures.rethrow(propagating);
        }

        Throwable logFailure = mergePreservingVmError(leakedExit.logFailure(), exitLogFailure);
        scope.markCompleted();

        if (leaked) {
            // A driver failure while exiting a leaked scope takes precedence.
            Throwable failure = leakedExit.failure();

            if (scope.isOutermost()) {
                try {
                    // WHY merge returned logFailure instead of treating it as a rollback failure: an appender Error on
                    // a clean rollback must remain suppressed under RollbackOnlyException / leakedScopeException().
                    logFailure = mergePreservingVmError(logFailure, executeRollback());
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    // A failed rollback (or Spring mark) propagates its own failure, as for a transaction marked rollback-only
                    // below. It used to be attached, an Error too, to a RollbackOnlyException, which reports the transaction as
                    // rolled back although its status is FAILED_ROLLBACK (Spring may still commit a participating one's work).
                    failure = mergePreservingVmError(failure, e);
                }
            } else {
                final ExitResult actionResult = runRollbackActionsUnlessParticipating(failure);
                failure = mergePreservingVmError(failure, actionResult.failure());
                logFailure = mergePreservingVmError(logFailure, actionResult.logFailure());
            }

            // Says why the commit failed; created after the rollback, so its type and message follow the outcome.
            final IllegalStateException leakFailure = leakedScopeException();

            if (failure == null) {
                failure = leakFailure;
            } else {
                failure.addSuppressed(leakFailure);
            }

            throw JdbcFailures.rethrow(mergePreservingVmError(failure, logFailure));
        }

        if (!scope.isOutermost()) {
            // The enclosing scope still owns cleanup, but this scope cannot claim success after Spring
            // decided its outcome. It has already exited, so close() remains safe in a finally block.
            if (_springParticipating && hasParticipatedTransactionCompleted()) {
                throw JdbcFailures.rethrow(mergePreservingVmError(springCommitFailure(), logFailure));
            }

            scope.markCommitted();

            if (logFailure != null) {
                throw JdbcFailures.rethrow(logFailure);
            }

            return;
        }

        if (_status == Status.MARKED_ROLLBACK) {
            logFailure = logCapturingError(() -> logger.warn("Transaction(id={}) will be rolled back because it is marked for rollback only", _timedId),
                    logFailure);

            try {
                // WHY merge returned logFailure: an appender Error on a clean rollback must remain suppressed under
                // RollbackOnlyException instead of replacing it.
                logFailure = mergePreservingVmError(logFailure, executeRollback());
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                // A failed rollback (or Spring mark) propagates its own failure, and so does a cleanup that fails after the rollback.
                // Why the commit failed is attached, worded after the recorded outcome, as for a leaked scope above: it used to be
                // missing, and a cleanup failure did not say that the transaction had been rolled back.
                e.addSuppressed(rollbackOnlyException());
                throw JdbcFailures.rethrow(mergePreservingVmError(e, logFailure));
            }

            // Otherwise the caller must learn that nothing was committed.
            throw JdbcFailures.rethrow(mergePreservingVmError(rollbackOnlyException(), logFailure));
        }

        // No check that the status is ACTIVE here: while a scope is open, the transaction is ACTIVE or MARKED_ROLLBACK (every
        // completion exits the scopes before it changes the status), and the check, made after this scope had been exited,
        // would have left the connection unreleased.

        if (_springParticipating) {
            if (hasParticipatedTransactionCompleted()) {
                // WHY: a scope left open past the Spring transaction it participates in (no commit() before that transaction
                // completed, or before its completion callbacks, where Spring still binds its connection) reported COMMITTED,
                // while Spring had decided the outcome of its work without it, and may have rolled it back. Its rollback fails
                // here as well (see executeRollback); its commit must not claim success.
                _status = Status.FAILED_COMMIT;
                final Throwable failure = discardLocalRollbackActions("the Spring-managed transaction it participates in has completed", springCommitFailure());

                complete(failure);
                throw JdbcFailures.rethrow(failure);
            }

            // The work stays in the Spring-managed transaction, which commits (or rolls back) the connection when it completes.
            _status = Status.COMMITTED;

            // Recorded here only when Spring's transaction synchronization was not active: its outcome can't be observed.
            logFailure = discardLocalRollbackActions(
                    "Spring transaction synchronization is not active, so they can't run if the Spring-managed transaction is rolled back", logFailure);
            logFailure = logCapturingError(
                    () -> logger.info("Completed transaction(id={}); the Spring-managed transaction it participates in decides its outcome", _timedId),
                    logFailure);

            // WHY pass null as primaryFailure to complete(): a connection cleanup failure must stay primary over an appender Error.
            logFailure = complete(null, logFailure);

            if (logFailure != null) {
                throw JdbcFailures.rethrow(logFailure);
            }

            return;
        }

        boolean committed = false;
        Throwable commitFailure = null;
        _completing = true;

        try {
            _conn.commit();

            // Write final _status before clearing _completing so readers never see (!_completing && ACTIVE).
            committed = true;
            _status = Status.COMMITTED;
            _completing = false;
        } catch (final SQLException e) {
            _status = Status.FAILED_COMMIT;
            _completing = false;
            final UncheckedSQLException failure = new UncheckedSQLException("Failed to commit transaction(id=" + _timedId + ")", e);
            commitFailure = warnWithPrimaryFailure(e, "Failed to commit transaction(id={}). Automatically rolling back", failure);
            throw JdbcFailures.rethrow(commitFailure);
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            _status = Status.FAILED_COMMIT;
            _completing = false;
            commitFailure = warnWithPrimaryFailure(e, "Failed to commit transaction(id={}). Automatically rolling back", e);
            throw JdbcFailures.rethrow(commitFailure);
        } finally {
            if (!committed) {
                _status = Status.FAILED_COMMIT;
                _completing = false;
            }
            if (committed) {
                _rollbackActions = null;
                Throwable postCommitLogFailure = logCapturingError(() -> logger.info("Transaction(id={}) has been committed successfully", _timedId));

                // Run before the connection cleanup, whose failure must not keep them from running: the work is committed.
                final ExitResult commitActionResult = runCommitActions();
                final Throwable commitActionError = commitActionResult.failure();
                postCommitLogFailure = mergePreservingVmError(postCommitLogFailure, commitActionResult.logFailure());

                final Throwable semanticFailure = commitActionError == null ? null : mergePreservingVmError(commitActionError, postCommitLogFailure);

                // WHY pass only semantic commitActionError (never postCommitLogFailure) to complete(): a connection
                // cleanup failure must stay primary over an appender Error, with postCommitLogFailure suppressed.
                postCommitLogFailure = complete(semanticFailure, semanticFailure == null ? postCommitLogFailure : null);

                final Throwable postCommitFailure = semanticFailure != null ? semanticFailure : postCommitLogFailure;
                if (postCommitFailure != null) {
                    throw JdbcFailures.rethrow(postCommitFailure);
                }
            } else {
                // The rollback discards the commit actions, though the failed commit may have committed: the database committed, and
                // only its acknowledgement was lost (the rollback then undoes nothing). They run all the same (see
                // JdbcUtil.runAfterCommit: cache invalidations, safe to run once too often); dropped, they left caches holding
                // entries the commit had made stale. The rollback actions run with the rollback, as a failed commit usually rolled
                // back (a constraint checked at commit, a serialization failure): the generated IDs are put back also in the rare
                // case of a lost acknowledgement, whose rows exist (see SqlTransaction, scenario 15).
                final Map<Object, Runnable> uncertainCommitActions = _commitActions;
                // The commit failure is propagating. A VirtualMachineError of the rollback, an action or an appender used to be
                // suppressed under it; it propagates instead, with the commit failure suppressed.
                Throwable propagating = commitFailure;

                try {
                    final Throwable rollbackLogFailure = executeRollback();
                    if (commitFailure != null) {
                        propagating = mergePreservingVmError(propagating, rollbackLogFailure);
                    }
                } catch (final Throwable rollbackEx) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    if (commitFailure != null) {
                        propagating = mergePreservingVmError(propagating, rollbackEx);
                    }

                    final String rollbackWarning = _status == Status.ROLLED_BACK
                            ? "Rollback succeeded after failed commit of transaction(id={}), but rollback cleanup/action failed. Error attached to commit failure."
                            : "Failed to roll back transaction(id={}) after failed commit. Rollback error attached to commit failure.";
                    propagating = warnWithPrimaryFailure(rollbackEx, rollbackWarning, propagating);
                } finally {
                    _commitActions = uncertainCommitActions;
                    final ExitResult commitActionResult = runCommitActions();

                    if (commitFailure != null) {
                        propagating = mergePreservingVmError(propagating, commitActionResult.failure());
                        propagating = mergePreservingVmError(propagating, commitActionResult.logFailure());
                    }
                }

                if (propagating != commitFailure) {
                    throw JdbcFailures.rethrow(propagating);
                }
            }
        }
    }

    /**
     * Rolls back {@code scope}: see {@link SqlTransaction#rollback()}.
     *
     * @param scope the scope to roll back
     */
    void rollback(final SqlTransaction scope) throws IllegalStateException, UncheckedSQLException {
        assertOwnerThread();

        if (scope.isCompleted()) {
            // As in Spring, and as commit(): a repeated rollback() was ignored, which hid the bug of completing a scope twice (and
            // a rollback() after a commit() returned normally, as if it had undone the scope's work). The cleanup calls,
            // rollbackIfNotCommitted() and close(), stay no-ops on a completed scope.
            throw new IllegalStateException("Transaction(id=" + _timedId + ") scope has already completed (status: " + _status
                    + "): rollback() may be called only on a scope that has not completed; use rollbackIfNotCommitted() or close() to clean up");
        }

        // WHY the same path as rollbackIfNotCommitted(): a nested rollback() whose exit could not restore the enclosing
        // isolation level threw and left the scope open, the transaction ACTIVE after an explicit rollback, while a nested
        // scope that rolls back dooms the transaction anyway, so keeping it open for a retry bought nothing.
        finishScope(scope, false);
    }

    /**
     * Ends {@code scope} unless it has completed: see {@link SqlTransaction#rollbackIfNotCommitted()}.
     *
     * @param scope the scope to end
     */
    void rollbackIfNotCommitted(final SqlTransaction scope) throws IllegalStateException, UncheckedSQLException {
        assertOwnerThread();

        if (scope.isCompleted()) {
            return;
        }

        // A scope that has not completed is open, so the transaction is ACTIVE or MARKED_ROLLBACK: a check for a completed
        // transaction here, which marked the scope completed and returned, could only have left it open and registered.
        finishScope(scope, false);
    }

    /**
     * Ends the open {@code scope} without a commit. The scope is always exited: if the enclosing scope's isolation level cannot
     * be restored on the connection, the transaction is marked rollback-only all the same; an {@link SQLException} from the
     * connection is logged, while any other failure (also a checked exception the driver does not declare) is propagated
     * after the scope has been exited (and, for the outermost scope, rolled back). Scopes opened inside it that are still open are exited first. A nested
     * scope marks the transaction rollback-only; the outermost scope rolls it back.
     *
     * @param scope the open scope to end
     */
    private void endWithoutCommit(final SqlTransaction scope) throws UncheckedSQLException {
        // The cleanup path must always make progress: every scope is exited, even when an isolation level cannot be restored.
        Throwable failure;
        Throwable logFailure;
        beginScopeChange();
        try {
            final ExitResult leakedExit = hasLeakedScopesAbove(scope) ? exitLeakedScopesAbove(scope) : ExitResult.NONE;
            failure = leakedExit.failure();
            logFailure = leakedExit.logFailure();
            try {
                logFailure = mergePreservingVmError(logFailure, exitScope(scope, true));
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                failure = mergePreservingVmError(failure, e);
            }
        } finally {
            _changingScopes = false;
        }

        scope.markCompleted();

        if (!scope.isOutermost()) {
            _status = Status.MARKED_ROLLBACK;
            logFailure = logCapturingError(
                    () -> logger.warn("Marked nested transaction(id={}) for rollback; remaining scopes={}", _timedId, _openScopes.size()), logFailure);
            // A rollback-only transaction can only end rolled back: undo the in-memory changes tied to its work right away (unless
            // it participates in a Spring-managed transaction, which decides the outcome).
            final ExitResult actionResult = runRollbackActionsUnlessParticipating(failure);
            final Throwable primary = mergePreservingVmError(failure, actionResult.failure());
            logFailure = mergePreservingVmError(logFailure, actionResult.logFailure());

            if (primary != null) {
                throw JdbcFailures.rethrow(mergePreservingVmError(primary, logFailure));
            }

            if (logFailure != null) {
                throw JdbcFailures.rethrow(logFailure);
            }

            return;
        }

        if (failure == null) {
            try {
                // WHY merge returned logFailure: preserves chronological order when an exit/leak log Error precedes
                // an appender Error during a clean executeRollback().
                logFailure = mergePreservingVmError(logFailure, executeRollback());
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                throw JdbcFailures.rethrow(mergePreservingVmError(e, logFailure));
            }

            if (logFailure != null) {
                throw JdbcFailures.rethrow(logFailure);
            }

            return;
        }

        try {
            logFailure = mergePreservingVmError(logFailure, executeRollback());
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            failure = mergePreservingVmError(failure, e);
        }

        throw JdbcFailures.rethrow(mergePreservingVmError(failure, logFailure));
    }

    /**
     * Executes the rollback of the outermost scope and cleans up the connection. A participating transaction marks the Spring
     * transaction it participates in rollback-only instead of rolling back the connection; a mark that fails, does not reach
     * every transaction deciding the outcome ({@link JdbcUtil#markSpringTransactionRollbackOnly}), or can't change it any more
     * (the completion of the Spring transaction has started, see {@link #hasParticipatedTransactionCompleted()}), leaves the
     * status {@link Status#FAILED_ROLLBACK} and propagates. An {@link Error} thrown by a rollback action after a successful rollback
     * (or mark), also one Spring's transaction synchronization runs once the mark is set, propagates once the connection has
     * been cleaned up. Any appender failure escaping diagnostic logging on an otherwise clean rollback is returned rather than
     * thrown so callers (such as an outermost {@code commit()} on a rollback-only or leaked scope) keep their semantic exception
     * primary.
     *
     * @return any appender logging failure captured on a clean rollback, or {@code null}
     * @throws UncheckedSQLException if the JDBC connection rejects the rollback
     */
    private Throwable executeRollback() throws UncheckedSQLException {
        final Status previousStatus = _status;
        _commitActions = null;

        if (_springParticipating) {
            // Rolling back the connection would discard the Spring transaction's work done before this scope, and Spring would
            // then commit whatever follows. Mark the Spring transaction rollback-only instead: it rolls back when it completes.
            Throwable logFailure = logCapturingError(
                    () -> logger.warn("Marking the Spring-managed transaction rollback-only for transaction(id={}, status={})", _timedId, previousStatus));

            Throwable markFailure = null;
            Throwable actionError = null;

            try {
                if (_springOwner.isDeciding()) {
                    // WHY: the rollback of a scope left open into the completion callbacks of the Spring transaction (where Spring
                    // still binds its connection) marked it, which had no effect any more, and reported ROLLED_BACK, also after
                    // Spring had committed the work. Once the callbacks have run, a completed transaction's holder is no longer
                    // bound (or no longer transaction-active), which the marks below find.
                    throw new IllegalStateException("Cannot mark the Spring-managed transaction that transaction(id=" + _timedId
                            + ") participates in rollback-only because " + springCompletionReason() + "; the mark may no longer change the outcome");
                }

                if (isParticipatedResourceBound()) {
                    // WHY the result: the Error of a rollback action that Spring's synchronization ran once the mark was set was only
                    // logged, while one from an action recorded here propagates.
                    actionError = JdbcUtil.markSpringTransactionRollbackOnly(_ds);
                } else {
                    // The transaction participated in, not the one Spring binds now: completed while Spring runs another transaction
                    // on the data source (REQUIRES_NEW), this marked that one instead, and the one participated in could commit.
                    actionError = JdbcUtil.markUnboundSpringTransactionRollbackOnly(_ds, _springResource);
                }
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                markFailure = e;
                throw e;
            } finally {
                // The mark failure is propagating. An appender VirtualMachineError replaces it below, with it suppressed.
                final Throwable thrownMarkFailure = markFailure;
                if (markFailure == null) {
                    _status = Status.ROLLED_BACK;
                    // Also the actions of nested scopes that rolled back before (see runRollbackActionsUnlessParticipating).
                    final ExitResult actionResult = runRollbackActions(null);
                    actionError = mergePreservingVmError(actionError, actionResult.failure());
                    logFailure = mergePreservingVmError(logFailure, actionResult.logFailure());
                } else {
                    // The mark failed, or did not reach every transaction that decides the work's outcome (no connection holder bound
                    // any more, a JPA owner that refused it): Spring may still commit the work. A mark that reached no JPA owner used
                    // to count as done: ROLLED_BACK, no exception, and a commit() claiming a rollback, while Spring committed the work.
                    _status = Status.FAILED_ROLLBACK;
                    markFailure = warnWithPrimaryFailure(markFailure,
                            "Failed to mark the Spring-managed transaction rollback-only for transaction(id={}); it may still"
                                    + " commit the work, so the in-memory changes tied to this transaction are left to its outcome",
                            markFailure);

                    // Actions recorded here (synchronization not active) can't follow that outcome: discarded. They used to run after
                    // a mark that reached no JPA owner, undoing the changes of work that Spring then committed.
                    markFailure = discardLocalRollbackActions(
                            "Spring transaction synchronization is not active, so they can't follow the Spring-managed transaction's outcome", markFailure);

                    markFailure = mergePreservingVmError(markFailure, logFailure);
                }

                final Throwable semanticFailure;
                if (markFailure != null) {
                    semanticFailure = markFailure;
                } else if (actionError != null) {
                    actionError = mergePreservingVmError(actionError, logFailure);
                    semanticFailure = actionError;
                } else {
                    semanticFailure = null;
                }

                // WHY pass only semanticFailure (never logFailure) to complete(): a connection cleanup failure on an
                // otherwise clean rollback must stay primary over an appender Error, with logFailure suppressed.
                logFailure = complete(semanticFailure, semanticFailure == null ? logFailure : null);

                if (markFailure != thrownMarkFailure) {
                    throw JdbcFailures.rethrow(markFailure);
                }
            }

            if (actionError != null) {
                throw JdbcFailures.rethrow(actionError);
            }

            // WHY return logFailure instead of throwing: callers such as commit() on a rollback-only or leaked scope
            // must keep RollbackOnlyException / leakedScopeException() primary with logFailure suppressed.
            return logFailure;
        }

        boolean rolledBack = false;
        Throwable rollbackFailure = null;
        Throwable actionError = null;
        Throwable logFailure = null;
        _completing = true;

        try {
            _conn.rollback();

            // Write final _status before clearing _completing so readers never see (!_completing && ACTIVE/MARKED_ROLLBACK).
            rolledBack = true;
            _status = Status.ROLLED_BACK;
            _completing = false;
        } catch (final SQLException e) {
            _status = Status.FAILED_ROLLBACK;
            _completing = false;
            final UncheckedSQLException sqlFailure = new UncheckedSQLException("Failed to roll back transaction(id=" + _timedId + ")", e);
            rollbackFailure = warnWithPrimaryFailure(e, "Failed to roll back transaction(id={})", sqlFailure);
            throw JdbcFailures.rethrow(rollbackFailure);
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            _status = Status.FAILED_ROLLBACK;
            _completing = false;
            rollbackFailure = warnWithPrimaryFailure(e, "Failed to roll back transaction(id={})", e);
            throw JdbcFailures.rethrow(rollbackFailure);
        } finally {
            if (!rolledBack) {
                _status = Status.FAILED_ROLLBACK;
                _completing = false;
            }
            // A fatal action or logging failure can replace an ordinary rollback failure after cleanup.
            final Throwable thrownRollbackFailure = rollbackFailure;
            Throwable localLogFailure = rolledBack ? logCapturingError(() -> logger.info("Transaction(id={}) has been rolled back successfully", _timedId))
                    : null;

            // Also after a failed ROLLBACK: the work was never committed, so in-memory changes tied to it are undone either way.
            final ExitResult actionResult = runRollbackActions(rollbackFailure);
            actionError = actionResult.failure();
            localLogFailure = mergePreservingVmError(localLogFailure, actionResult.logFailure());
            final Throwable semanticFailure;
            if (rollbackFailure != null) {
                rollbackFailure = mergePreservingVmError(rollbackFailure, actionError);
                rollbackFailure = mergePreservingVmError(rollbackFailure, localLogFailure);
                semanticFailure = rollbackFailure;
            } else if (actionError != null) {
                actionError = mergePreservingVmError(actionError, localLogFailure);
                semanticFailure = actionError;
            } else {
                semanticFailure = null;
            }

            // WHY pass only semanticFailure (never logFailure) to complete(): a connection cleanup failure on an
            // otherwise clean rollback must stay primary over an appender Error, with logFailure suppressed.
            logFailure = complete(semanticFailure, semanticFailure == null ? localLogFailure : null);

            if (rollbackFailure != thrownRollbackFailure) {
                throw JdbcFailures.rethrow(rollbackFailure);
            }
        }

        if (actionError != null) {
            throw JdbcFailures.rethrow(actionError);
        }

        // WHY return logFailure instead of throwing: callers such as commit() on a rollback-only or leaked scope
        // must keep RollbackOnlyException / leakedScopeException() primary with logFailure suppressed.
        return logFailure;
    }

    // A suspended participant can sit below a different transaction on the same data source, so match the owner
    // by identity. When createIfAbsent is true (placing a PROPAGATION_NESTED savepoint mark), eagerly create the
    // log even if no outer writes have occurred yet so the first insert inside the nested scope sits after the mark.
    void collectParticipantLogs(final SpringTransactionOwners.Owner owner, final boolean createIfAbsent, final List<RollbackActionLog> logs) {
        for (TransactionContext current = this; current != null; current = current._shadowed) {
            if (current._springOwner == owner) {
                // Skip allocating a fresh log for an already-completed participant that may still sit in a suspended chain.
                if (current._rollbackActions == null && createIfAbsent && current.depth() > 0) {
                    current._rollbackActions = new RollbackActionLog();
                }
                if (current._rollbackActions != null) {
                    logs.add(current._rollbackActions);
                }
            }
        }
    }

    /**
     * Registers an action to run if this transaction does not end with a successful commit: when the transaction is marked
     * rollback-only (a nested scope rolls back, or is exited by its enclosing scope because it was never completed: the
     * transaction can then only end rolled back), or when the outermost scope rolls back. Each action runs at most once,
     * newest first. In a participating transaction, the action is registered with Spring's transaction synchronization when
     * it is active; otherwise it is stored locally on this context and runs when the outermost scope successfully marks
     * the Spring-managed transaction rollback-only, or when a tracked {@code PROPAGATION_NESTED} savepoint rolls back
     * cleanly while this participating context remains open. Local actions are discarded if marking rollback-only fails or
     * when the outermost scope commits (after which Spring alone decides the outer outcome).
     *
     * @param action the action to run; ignored if {@code null}
     * @throws IllegalStateException if called from a thread other than the transaction's owner thread
     */
    void addRollbackAction(final Runnable action) throws IllegalStateException {
        assertOwnerThread();

        if (action == null) {
            return;
        }

        if (_springParticipating && JdbcUtil.registerSpringRollbackAction(_ds, action)) {
            return;
        }

        if (_rollbackActions == null) {
            _rollbackActions = new RollbackActionLog();
        }

        _rollbackActions.add(action);
    }

    /**
     * Registers an action to run once this transaction's outermost scope has committed, before the connection cleanup, or
     * after its commit failed (the database may have committed: see {@link JdbcUtil#runAfterCommit(javax.sql.DataSource,
     * Object, Runnable)}); it is discarded if the transaction rolls back without attempting a commit. A failing action is
     * handled without stopping the others. Exceptions are logged. An {@link Error} propagates after cleanup or
     * is attached to the commit failure. A {@link VirtualMachineError} takes precedence over ordinary failures.
     *
     * @param key identifies the action: an action whose key equals that of one registered before is not registered (it does
     *        the same); {@code null} to register it in any case
     * @param action the action to run, must not be {@code null} (not checked)
     * @throws IllegalStateException if called from a thread other than the transaction's owner thread
     */
    void addCommitAction(final Object key, final Runnable action) throws IllegalStateException {
        assertOwnerThread();

        if (_commitActions == null) {
            _commitActions = new LinkedHashMap<>(4);
        }

        _commitActions.putIfAbsent(key == null ? new Object() : key, action);
    }

    /**
     * Runs (and discards) the registered commit actions, in registration order; see {@link #addCommitAction(Object, Runnable)}.
     * A failing action does not stop the others: an exception (also a checked one an action throws without declaring it) is
     * logged, while an {@link Error} is returned in {@link ExitResult#failure()}, not logged, for the caller to throw. Any
     * appender failure escaping the logger is returned separately in {@link ExitResult#logFailure()} (with the unlogged
     * non-{@link Error} action exception attached as suppressed) so an ordinary logging error cannot replace an
     * action or connection cleanup failure.
     *
     * @return the first action {@link Error}, giving precedence to a {@link VirtualMachineError}, and any logging failure
     */
    private ExitResult runCommitActions() {
        final Map<Object, Runnable> actions = _commitActions;
        _commitActions = null;

        if (actions == null) {
            return ExitResult.NONE;
        }

        Error firstError = null;
        Throwable logFailure = null;

        for (final Runnable action : actions.values()) {
            try {
                action.run();
            } catch (final Error e) {
                // Thrown by the caller: logged as well, it was reported twice.
                firstError = mergePreservingVmError(firstError, e);
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception, which skipped the remaining actions
                // A commit action may wrap the interrupt before this best-effort callback logs it.
                JdbcFailures.restoreInterruptIfInterrupted(e);
                // WHY separated from firstError: an appender Error on a logged non-Error action failure must not
                // demote a subsequent real action Error or a connection cleanup failure in complete().
                final Throwable logError = logCapturingError(() -> logger.warn(e, "Failed to run an action after the commit of transaction(id={})", _timedId));
                if (logError != null) {
                    // Preserve the unlogged action failure on the appender failure so it is not silently lost.
                    addSuppressed(logError, e);
                    logFailure = mergePreservingVmError(logFailure, logError);
                }
            }
        }

        return firstError == null && logFailure == null ? ExitResult.NONE : new ExitResult(firstError, logFailure);
    }

    /**
     * Runs and discards rollback actions newest first. A failure is logged and the remaining actions still run.
     * With a primary failure, ordinary action failures are attached to it. Otherwise only errors propagate
     * after cleanup. A {@link VirtualMachineError} takes precedence over ordinary failures in either case.
     *
     * @param primaryFailure the failure already propagating, or {@code null}
     * @return the action error to propagate, if any, separately from logging failures
     */
    private ExitResult runRollbackActions(final Throwable primaryFailure) {
        final RollbackActionLog actions = _rollbackActions;
        _rollbackActions = null;

        if (actions == null) {
            return ExitResult.NONE;
        }

        final Error[] firstError = { null };
        final Throwable[] logFailure = { null };

        final Consumer<Throwable> onFailure = e -> {
            // A fatal callback must reach the caller even when JDBC rollback already failed. Keep it
            // separate until the caller merges the failures to avoid a suppression cycle.
            if (primaryFailure != null && !(e instanceof VirtualMachineError)) {
                addSuppressed(primaryFailure, e);
            } else if (e instanceof final Error error && error != primaryFailure) {
                firstError[0] = mergePreservingVmError(firstError[0], error);
            }

            // WHY kept in logFailure separate from firstError: an appender Error on a logged rollback action failure
            // must not demote an action or driver failure unless the appender throws a VirtualMachineError.
            final Throwable logError = logCapturingError(() -> logger.warn(e, "Failed to run a rollback action of transaction(id={})", _timedId));
            if (logError != null) {
                if (primaryFailure == null && !(e instanceof Error)) {
                    // Preserve the unlogged non-Error action failure on the appender failure so it is not silently lost.
                    addSuppressed(logError, e);
                }
                logFailure[0] = mergePreservingVmError(logFailure[0], logError);
            }
        };

        if (_springParticipating && actions.markCount() != 0) {
            // Spring may clear rollback-only after reverting just the held savepoint.
            // A later reservation cancellation must report errors to its own caller. Holding on to
            // onFailure would retain this context and write errors into an already returned result.
            actions.runNewestFirstSinceNewestMark(null, onFailure, TransactionContext::reportDeferredRollbackFailure);
        } else {
            actions.runNewestFirst(onFailure);
        }

        return firstError[0] == null && logFailure[0] == null ? ExitResult.NONE : new ExitResult(firstError[0], logFailure[0]);
    }

    private static void reportDeferredRollbackFailure(final Throwable failure) {
        // WHY only a VirtualMachineError is thrown, unlike the other rollback paths: this runs when a savepoint reservation is
        // cancelled, on the stack of another transaction's savepoint or nested begin, long after this participant's rollback
        // returned. An ordinary Error of this participant's ID setter must not fail that unrelated work; it is logged.
        if (failure instanceof final VirtualMachineError fatal) {
            throw fatal;
        }

        logSafely(() -> logger.warn(failure, "Failed to run a deferred rollback action of a Spring participant"));
    }

    /**
     * Runs the rollback actions once a nested scope has marked the transaction rollback-only, unless the transaction
     * participates in a Spring-managed transaction. A participating transaction leaves them to its outermost scope, whose
     * rollback marks the Spring transaction rollback-only and runs them only once that mark is set: until then Spring decides
     * the outcome, and if the mark fails it may still commit the work. They used to run here, before the mark was even
     * attempted, so a failed mark left entities without the IDs of rows Spring committed.
     *
     * @param primaryFailure the failure already propagating, or {@code null}
     * @return the action and logging failures (see {@link #runRollbackActions(Throwable)}), or
     *         {@link ExitResult#NONE} for a participating transaction
     */
    private ExitResult runRollbackActionsUnlessParticipating(final Throwable primaryFailure) {
        return _springParticipating ? ExitResult.NONE : runRollbackActions(primaryFailure);
    }

    /**
     * Attempts the connection cleanup, attaching its failure to {@code primaryFailure} if there is one, or else throwing it.
     * A {@link VirtualMachineError} during cleanup or logging is thrown even with a {@code primaryFailure}, which
     * is then attached to it as suppressed, unless {@code primaryFailure} is a {@code VirtualMachineError} itself.
     *
     * @param primaryFailure an already propagating failure, or {@code null}
     */
    void complete(final Throwable primaryFailure) {
        final Throwable logFailure = complete(primaryFailure, null);
        if (logFailure != null) {
            throw JdbcFailures.rethrow(logFailure);
        }
    }

    /**
     * Keeps diagnostic errors separate until the caller has determined the transaction outcome.
     *
     * @param primaryFailure an existing transaction or action failure, or {@code null}
     * @param logFailure earlier logging errors not already attached to the primary failure, or {@code null}
     * @return the first remaining logging error with later ones suppressed (a {@link VirtualMachineError} among them first),
     *         or {@code null} when already handled. A {@code VirtualMachineError} during cleanup or logging
     *         propagates in preference to an ordinary {@code primaryFailure}
     */
    private Throwable complete(final Throwable primaryFailure, final Throwable logFailure) {
        ExitResult cleanup;
        try {
            cleanup = resetAndCloseConnection(primaryFailure);
        } catch (final Throwable failure) { //NOSONAR - also an undeclared checked exception from a driver or Spring
            cleanup = new ExitResult(failure, null);
        } finally {
            _localSpringBinding = null;
        }

        final Throwable diagnostics = mergeCleanupFailures(primaryFailure, logFailure, cleanup.logFailure());
        if (primaryFailure == null) {
            if (cleanup.failure() != null) {
                throw JdbcFailures.rethrow(mergePreservingVmError(cleanup.failure(), diagnostics));
            }
            return diagnostics;
        }

        // Preserve the ordinary cleanup failure on the original failure if a fatal diagnostic takes precedence.
        if (diagnostics instanceof VirtualMachineError && !(primaryFailure instanceof VirtualMachineError)
                && !(cleanup.failure() instanceof VirtualMachineError)) {
            if (cleanup.failure() != null) {
                addSuppressed(primaryFailure, cleanup.failure());
            }
            throw JdbcFailures.rethrow(mergePreservingVmError(primaryFailure, diagnostics));
        }

        JdbcFailures.propagateCleanupFailure(primaryFailure, mergePreservingVmError(cleanup.failure(), diagnostics));
        return null;
    }

    // An action, driver and logger can reuse the same Error. Exclude the primary at every merge,
    // including a second cleanup diagnostic, before attaching the collected failures back to it.
    private static Throwable mergeCleanupFailures(final Throwable primary, final Throwable first, final Throwable next) {
        return mergePreservingVmError(first == primary ? null : first, next == primary ? null : next);
    }

    /**
     * Discards the rollback actions this transaction recorded itself, logging that they won't run, and why.
     *
     * @param reason why they can't run, to follow "Discarded n rollback action(s) of transaction(id=...): "
     * @param primaryFailure the failure already propagating, or {@code null}
     * @return {@code primaryFailure} (with any appender error suppressed), or the appender error if {@code primaryFailure} was {@code null}
     */
    private Throwable discardLocalRollbackActions(final String reason, final Throwable primaryFailure) {
        final RollbackActionLog actions = _rollbackActions;
        _rollbackActions = null;

        if (actions != null && actions.size() > 0) {
            return logCapturingError(() -> logger.warn("Discarded {} rollback action(s) of transaction(id={}): {}", actions.size(), _timedId, reason),
                    primaryFailure);
        }

        return primaryFailure;
    }

    /**
     * Restores the connection's original auto-commit mode and isolation level and releases it if this transaction owns it, the
     * way it was acquired. After a failed rollback, state restoration is skipped to avoid implicitly committing pending work,
     * and an owned connection is aborted before it is released (released also if the abort fails), and taken from Spring if
     * Spring bound it to the thread for synchronization (see {@link JdbcUtil#detachAbortedSpringConnection}). Every step of
     * cleanup is attempted. The first cleanup failure is returned with later failures suppressed, except that
     * a {@link VirtualMachineError} takes precedence over ordinary failures. Errors from logging
     * recoverable reset, abort or close failures are returned separately for {@link #complete(Throwable, Throwable)}.
     * A participating transaction's connection is left to Spring while Spring binds another resource to the data source, or none (see
     * {@link JdbcUtil#releaseUnboundParticipatingConnection}). Completion also performs this cleanup when
     * {@link JdbcUtil#beginTransaction} fails to open the first scope.
     *
     * @param primaryFailure the propagating failure to exclude from suppressed chains
     * @return the cleanup failure and any logging error separately, so the caller can preserve their precedence
     */
    private ExitResult resetAndCloseConnection(final Throwable primaryFailure) {
        if (_springParticipating) {
            // Nothing was changed on the connection, and Spring's transaction completion resets and releases it.
            if (isParticipatedResourceBound()) {
                final Throwable diagnostic = releaseConnection();
                return diagnostic == null ? ExitResult.NONE : new ExitResult(null, diagnostic);
            } else {
                // Spring binds another resource to the data source, or none: released through DataSourceUtils, the connection
                // (not that resource's) was closed, while the transaction participated in still used it after Spring resumed it.
                JdbcUtil.releaseUnboundParticipatingConnection(_ds, _springResource);
            }

            return ExitResult.NONE;
        }

        Throwable cleanupFailure = null;
        Throwable logFailure = null;
        if (_status == Status.FAILED_ROLLBACK) {
            if (_closeConnection) {
                // The connection may still hold the transaction's work. Released as it is, it went back to the pool with that
                // work pending, and a pool that restores auto-commit on its connections committed it (setAutoCommit(true) commits
                // the current transaction). Aborted, it is discarded instead.
                // WHY every step is attempted, the first failure propagating with the later ones attached, as below: in a
                // try/finally chain, a failing release skipped the detach from Spring, and replaced an Error of the abort.
                try {
                    logFailure = abortConnection();
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    cleanupFailure = e;
                }

                // Also if the abort throws an Error: the connection was never closed, and kept the work and its locks.
                try {
                    logFailure = mergeCleanupFailures(primaryFailure, logFailure, releaseConnection());
                } catch (final Throwable e) { //NOSONAR - see above
                    cleanupFailure = mergeCleanupFailures(primaryFailure, cleanupFailure, e);
                }

                if (_acquiredThroughSpring) {
                    // Spring keeps a connection it bound to the thread for synchronization (a SUPPORTS scope, or a Spring
                    // transaction on another data source) for the rest of its scope: later work there got the aborted
                    // connection and failed on it. Taken from Spring (and closed), it is replaced by a new one for that work.
                    try {
                        if (_localSpringBinding == null) {
                            JdbcUtil.detachAbortedSpringConnection(_conn, _ds);
                        } else {
                            JdbcUtil.detachAbortedSpringConnection(_conn, _ds, _localSpringBinding);
                        }
                    } catch (final Throwable e) { //NOSONAR - see above
                        cleanupFailure = mergeCleanupFailures(primaryFailure, cleanupFailure, e);
                    }
                }
            }

            return cleanupFailure == null && logFailure == null ? ExitResult.NONE : new ExitResult(cleanupFailure, logFailure);
        }

        // Restore both original settings even if the constructor left them unchanged: callers can modify the exposed connection.
        // Throwable: a driver or wrapper can throw a checked exception it does not declare (Kotlin, a sneaky throw); escaping at
        // once, it skipped the isolation reset and the release, which leaked the connection.
        try {
            _conn.setAutoCommit(_originalAutoCommit);
        } catch (final SQLException e) {
            logFailure = logCleanupFailure(e, () -> logger.warn(e, "Failed to reset autoCommit for transaction(id={}) to {}", _timedId, _originalAutoCommit));
        } catch (final Throwable e) { //NOSONAR - see above
            cleanupFailure = e;
        }

        try {
            restoreConnectionIsolation(_originalIsolationLevel);
        } catch (final SQLException e) {
            logFailure = mergeCleanupFailures(primaryFailure, logFailure, logCleanupFailure(e,
                    () -> logger.warn(e, "Failed to reset transaction isolation for transaction(id={}) to {}", _timedId, _originalIsolationLevel)));
        } catch (final Throwable e) { //NOSONAR - see above
            cleanupFailure = mergeCleanupFailures(primaryFailure, cleanupFailure, e);
        }

        if (_closeConnection) {
            try {
                logFailure = mergeCleanupFailures(primaryFailure, logFailure, releaseConnection());
            } catch (final Throwable e) { //NOSONAR - see above
                cleanupFailure = mergeCleanupFailures(primaryFailure, cleanupFailure, e);
            }
        }

        return cleanupFailure == null && logFailure == null ? ExitResult.NONE : new ExitResult(cleanupFailure, logFailure);
    }

    /**
     * Returns whether Spring binds to the data source the resource of the transaction this one participates in (see
     * {@link #getTransaction(javax.sql.DataSource, CreatedBy)}); always {@code true} for a transaction that does not participate.
     *
     * @return {@code false} while Spring runs another transaction on the data source, or none
     */
    private boolean isParticipatedResourceBound() {
        return !_springParticipating || JdbcUtil.boundSpringResource(_ds) == _springResource;
    }

    // A local transaction is always the head of its chain. Only Spring participants can be shadowed.
    boolean hasLocalSpringBindingForOtherSource(final javax.sql.DataSource ds) {
        return _localSpringBinding != null && _ds != ds;
    }

    boolean sharesLocalSpringResource(final javax.sql.DataSource ds, final Object directBound, final Object unwrappedBound) {
        if (_localSpringBinding == null || _ds == ds) {
            return false;
        }

        _localSpringBinding.captureTargets();
        final Object directHeld = _localSpringBinding.resourceFor(_ds);
        if (directHeld != null && (directHeld == directBound || directHeld == unwrappedBound)) {
            return true;
        }

        final Object targetHeld = _localSpringBinding.targetResource();
        if (targetHeld != null && (targetHeld == directBound || targetHeld == unwrappedBound)) {
            return true;
        }

        // Also match intermediate TransactionAwareDataSourceProxy layers captured by _localSpringBinding.
        return JdbcUtil.isInSpring && targetHeld != null && sharesIntermediateLocalSpringResource(directBound, unwrappedBound);
    }

    private boolean sharesIntermediateLocalSpringResource(final Object directBound, final Object unwrappedBound) {
        try {
            javax.sql.DataSource current = _ds;
            java.util.IdentityHashMap<javax.sql.DataSource, Boolean> visited = null;
            while (true) {
                final javax.sql.DataSource next;
                if (current instanceof final org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy proxy) {
                    next = proxy.getTargetDataSource();
                } else if (current instanceof final org.springframework.core.InfrastructureProxy alias
                        && alias.getWrappedObject() instanceof final org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy proxy) {
                    next = proxy.getTargetDataSource();
                } else {
                    return false;
                }
                if (next == null || next == _ds) {
                    return false;
                }
                if (visited == null) {
                    visited = new java.util.IdentityHashMap<>(4);
                    visited.put(_ds, Boolean.TRUE);
                }
                if (visited.put(next, Boolean.TRUE) != null) {
                    return false;
                }
                final Object held = _localSpringBinding.resourceFor(next);
                if (held != null && (held == directBound || held == unwrappedBound)) {
                    return true;
                }
                current = next;
            }
        } catch (final LinkageError e) {
            return false;
        }
    }

    /**
     * Checks the exact owner captured at participation, also from a deferred query's worker thread. Synchronization order
     * cannot identify completion reliably: registration during beforeCompletion misses its snapshot, and a worker cannot
     * read the owner's Spring thread-local phase. Mandatory tracking publishes the owner's decision before callbacks run.
     *
     * @return whether the owning transaction is deciding its outcome or has completed
     */
    private boolean hasParticipatedTransactionCompleted() {
        return _springOwner.isDeciding();
    }

    private IllegalStateException springCommitFailure() {
        return new IllegalStateException(
                "Transaction(id=" + _timedId + ") cannot be committed because " + springCompletionReason() + "; its work may already have been rolled back");
    }

    /** Describes the captured owner's completion, independent of another manager's synchronization on this thread. */
    private String springCompletionReason() {
        return "the owning Spring-managed transaction has completed or runs its completion callbacks";
    }

    /**
     * Removes {@code exited}, whose outermost scope has exited, from the chain of transactions this registered one heads (it
     * and those it hides, see {@link #putTransaction}), keeping the participating transaction {@code exited} hid, unless that
     * one has completed meanwhile.
     *
     * @param exited the transaction whose outermost scope has exited
     * @return the transaction to register in place of this one
     */
    private TransactionContext unlink(final TransactionContext exited) {
        final TransactionContext hidden = firstOpen(exited._shadowed);

        if (this == exited) {
            _shadowed = null;
            return hidden;
        }

        // WHY the walk: a hidden transaction exiting before the one hiding it (scopes completed out of order) only compared
        // itself with the registered one, and dropped the transaction it hid: still open, it was no longer found, so later work
        // began a transaction of its own instead of joining it.
        for (TransactionContext tran = this; tran != null; tran = tran._shadowed) {
            if (tran._shadowed == exited) {
                tran._shadowed = hidden;
                exited._shadowed = null;
                break;
            }
        }

        return this;
    }

    /**
     * Returns {@code tran}, or the first transaction down the chain it heads (see {@link #putTransaction}) whose outermost
     * scope is still open. The walk is defensive: a registered chain holds no completed transaction, as one whose outermost
     * scope exits while its chain is registered is unlinked from it (see {@link #unlink}), and one that completed while its
     * chain could not be reached (suspended by a {@code callOutsideTransaction} under its key) is removed by
     * {@link #compactOpenChain} before that method registers the chain again. Should a completed one still be met, looking
     * one level down only would drop the open transaction it hid, so that later work would begin a transaction of its
     * own instead of joining it.
     *
     * @param tran the transaction to start from, or {@code null}
     * @return the first open transaction, or {@code null} if none is
     */
    private static TransactionContext firstOpen(TransactionContext tran) {
        while (tran != null && tran.depth() == 0) {
            tran = tran._shadowed;
        }

        return tran;
    }

    /**
     * Releases the connection the way it was acquired. The thread's Spring setting may have changed since the transaction
     * began (it completes inside {@link JdbcUtil#runIgnoringSpringTransaction(Throwables.Runnable)}, or began in one): read
     * at completion, it made this transaction close a connection that Spring had bound to the thread when it was acquired
     * (for synchronization, in a {@code SUPPORTS} scope or while a Spring transaction runs on another data source), which
     * Spring's synchronization still used.
     *
     * @return any failure of the close warning logger, or {@code null}
     */
    private Throwable releaseConnection() {
        if (_localSpringBinding != null) {
            _localSpringBinding.release();
            return null;
        }
        return _acquiredThroughSpring ? JdbcUtil.releaseSpringManagedConnection(_conn, _ds) : JdbcUtil.closeConnectionCapturingLogFailure(_conn);
    }

    /**
     * Aborts the connection ({@link Connection#abort(java.util.concurrent.Executor)}), so that a pool discards it; a failure,
     * such as a driver that does not support it, is logged. That includes a {@link LinkageError}: a driver written for a JDBC
     * version before 4.1 throws {@link AbstractMethodError} (jTDS, for one).
     *
     * @return any failure of the abort warning logger, or {@code null}
     */
    private Throwable abortConnection() {
        try {
            _conn.abort(Runnable::run);
            return null;
        } catch (final Exception | LinkageError e) { // also an undeclared checked exception, which skipped the release
            JdbcFailures.restoreInterruptIfInterrupted(e);
            return logCleanupFailure(e, () -> logger.warn(e, "Failed to abort the connection of transaction(id={}) after its rollback failed", _timedId));
        }
    }

    /**
     * Maps a scope's isolation level to the JDBC constant the connection runs at: {@link IsolationLevel#DEFAULT} resolves to
     * the level captured when this transaction was created.
     */
    private int toConnectionIsolationLevel(final IsolationLevel isolationLevel) {
        return isolationLevel == IsolationLevel.DEFAULT ? _originalIsolationLevel : isolationLevel.intValue();
    }

    /**
     * Sets the connection back to {@code level}, a level captured from it (or a scope's level), unless that is
     * {@link Connection#TRANSACTION_NONE} and the connection still reports it.
     *
     * @param level the JDBC isolation level to restore
     * @throws SQLException if the connection rejects reading or setting the level
     */
    private void restoreConnectionIsolation(final int level) throws SQLException {
        // WHY: JDBC forbids passing TRANSACTION_NONE to setTransactionIsolation. A driver reporting it (no transaction support
        // claimed, or the level unknown) rejected the reset of every transaction (a WARN each), a nested scope's commit, and
        // made a rejected nested level rollback-only. Still attempted after the level was changed, as nothing else restores it.
        if (level != Connection.TRANSACTION_NONE || _conn.getTransactionIsolation() != Connection.TRANSACTION_NONE) {
            _conn.setTransactionIsolation(level);
        }
    }

    /**
     * Runs {@code cmd} with whatever transaction chain is registered on the thread under this transaction's key
     * unregistered: this transaction with any it shadows, or a newer transaction with the ones it shadows. That chain may
     * not include this transaction (it has completed), or may be empty: see {@link SqlTransaction#runOutsideTransaction}.
     *
     * @param <E> the exception type the command may throw
     * @param cmd the command to execute outside this transaction
     * @throws IllegalStateException if called from another thread or the command leaves another transaction open
     * @throws IllegalArgumentException if {@code cmd} is {@code null}
     * @throws E if the command fails
     */
    <E extends Throwable> void runOutsideTransaction(final Throwables.Runnable<E> cmd) throws IllegalStateException, IllegalArgumentException, E {
        assertOwnerThread();
        N.checkArgNotNull(cmd, cs.cmd);

        // WHY not this.callOutsideTransaction(cmd): that names "SqlTransaction.callOutsideTransaction" in the leak report, so a
        // transaction left open inside runOutsideTransaction was reported as left in the wrong method (the JdbcUtil twins pass
        // their own names).
        callOutsideTransaction(_ds, _creator, "SqlTransaction.runOutsideTransaction", () -> {
            cmd.run();
            return null;
        });
    }

    /**
     * Calls {@code cmd} with whatever transaction chain is registered on the thread under this transaction's key
     * unregistered, as {@link #runOutsideTransaction(Throwables.Runnable)} does: see {@link SqlTransaction#callOutsideTransaction}.
     *
     * @param <R> the command's result type
     * @param <E> the exception type the command may throw
     * @param cmd the command to execute outside this transaction
     * @return the command's result
     * @throws IllegalStateException if called from another thread or the command leaves another transaction open
     * @throws IllegalArgumentException if {@code cmd} is {@code null}
     * @throws E if the command fails
     */
    <R, E extends Throwable> R callOutsideTransaction(final Throwables.Callable<? extends R, E> cmd) throws IllegalStateException, IllegalArgumentException, E {
        assertOwnerThread();
        N.checkArgNotNull(cmd, cs.cmd);

        return callOutsideTransaction(_ds, _creator, "SqlTransaction.callOutsideTransaction", cmd);
    }

    /**
     * Runs {@code cmd} with Spring transaction participation suspended for {@code ds} and any {@code JdbcUtil}-managed
     * transaction chain under {@code creator} temporarily unregistered on the current thread, rolling back and reporting
     * any transaction opened inside {@code cmd} and left open when {@code cmd} exits.
     *
     * @param <R> the result type
     * @param <E> the exception type declared by the callback
     * @param ds the data source whose transaction participation is suspended
     * @param creator identifies the transaction chain to suspend
     * @param methodName the calling method to identify in leak diagnostics
     * @param cmd the operation to run outside the suspended transaction
     * @return the callback result
     * @throws E if the callback fails, with any leak report or cleanup failure attached as a suppressed exception (a
     *         {@link VirtualMachineError} of the cleanup propagates instead, with the callback's failure suppressed)
     * @throws IllegalStateException if the callback returns with a transaction still open (rolled back before this throws);
     *         a failure resuming Spring participation for {@code ds} propagates in preference to it
     */
    static <R, E extends Throwable> R callOutsideTransaction(final javax.sql.DataSource ds, final CreatedBy creator, final String methodName,
            final Throwables.Callable<? extends R, E> cmd) throws IllegalStateException, E {
        // Leave Spring's transactions on the data source too, as JdbcUtil.callOutsideTransaction does: a participating
        // transaction's connection is Spring's, and while Spring's transaction synchronization is active (a SUPPORTS scope, or a
        // Spring transaction on another data source) Spring has bound the registered transaction's own connection to the thread
        // as well. Unless that transaction participated, cmd got its connection back, so cmd's work ran in it and rolled back
        // with it. Work on other data sources keeps joining their Spring transactions. Suspended before the chain under the key
        // is unregistered, whose registration nothing would restore if the suspension failed.
        // A proxy can be retargeted inside cmd. Resume exactly the data source we suspended on entry.
        final javax.sql.DataSource suspensionKey = JdbcUtil.suspendSpringTransactional(ds);

        // No monitor around cmd: the context is confined to its owner thread, so the one used here could never be
        // contended, while it pinned a virtual thread to its carrier for all of cmd's JDBC work (JDK 21 to 23).
        // Suspend any transaction chain currently bound under the key (not only when this == head) so cmd always runs outside
        // any transaction on ds even when invoked on a shadowed or already-completed handle, and always enforce the leak check
        // in finally (including when no transaction was active on entry).
        TransactionContext suspended = null;
        boolean suspendedReplaced = false;
        Throwable throwable = null;

        try {
            // WHY inside try with suspendedReplaced: if replace() fails, finally must still resume Spring participation
            // via suspensionKey, while skipping leak checks and chain restoration because no suspension occurred.
            suspended = creator.replace(ds, null);
            suspendedReplaced = true;
            creator.pushSuspended(suspended);
            return cmd.call();
        } catch (final Throwable e) { //NOSONAR
            throwable = e;
            throw e;
        } finally {
            Throwable cleanupFailure = null;
            Throwable leakFailure = null;

            try {
                if (suspendedReplaced && creator.current(ds) != null) {
                    final List<Throwable> rollbackFailures = new ArrayList<>(1);
                    final String outcome = rollBackLeftOpen(ds, creator, rollbackFailures);

                    // WHY created after the rollback, worded after its outcome: it said "it has been rolled back" also when that
                    // rollback (or the Spring mark) had failed, as the failure of a commit that exits a leaked scope used to.
                    leakFailure = new IllegalStateException("Another transaction is opened but not closed in '" + methodName + "'; it " + outcome); //NOSONAR

                    for (final Throwable rollbackFailure : rollbackFailures) {
                        // Don't point back to the command failure. As with explicit rollback, a VM error
                        // must propagate even if the command failed or the leak report already exists.
                        if (rollbackFailure != throwable) {
                            leakFailure = mergePreservingVmError(leakFailure, rollbackFailure);
                        }
                    }
                }
            } catch (final Throwable e) { //NOSONAR - leak cleanup Error must not prevent restoring suspended outer chain
                cleanupFailure = mergePreservingVmError(cleanupFailure, e);
            } finally {
                // Rollback can call application code, including generated-ID setters. If Spring resumes
                // before those callbacks finish, they can borrow and commit the suspended connection.
                if (suspensionKey != null) {
                    try {
                        JdbcUtil.resumeSpringTransactional(suspensionKey);
                    } catch (final Throwable e) { //NOSONAR - must still restore the suspended outer chain
                        cleanupFailure = mergePreservingVmError(cleanupFailure, e);
                    }
                }

                if (suspendedReplaced) {
                    creator.popSuspended(suspended);
                    final TransactionContext toRegister = compactOpenChain(suspended, null);

                    if (toRegister != null) {
                        creator.replace(ds, toRegister);
                    }
                }
            }

            // A failure to resume the outer scope takes precedence over an ordinary leak report.
            cleanupFailure = mergePreservingVmError(cleanupFailure, leakFailure);
            if (cleanupFailure != null) {
                // A VirtualMachineError of the cleanup propagates instead of the command's failure, with that failure suppressed.
                final Throwable propagating = mergePreservingVmError(throwable, cleanupFailure);
                if (propagating != throwable) {
                    throw JdbcFailures.rethrow(propagating);
                }
            }
        }
    }

    /**
     * Removes a particular Spring owner's participants from a registered chain. When restoring a suspended
     * chain, remove all closed scopes and any Spring participants whose owners stopped accepting work while
     * the chain was outside the registry. The handles remain valid for cleanup by their callers.
     *
     * @param head the first context in the chain
     * @param owner the owner to remove, or {@code null} when resuming the entire chain
     * @return the first remaining context, or {@code null} if none remains
     */
    static TransactionContext compactOpenChain(TransactionContext head, final SpringTransactionOwners.Owner owner) {
        TransactionContext previous = null;

        for (TransactionContext current = head; current != null;) {
            final TransactionContext next = current._shadowed;
            final boolean remove = owner != null ? current._springOwner == owner
                    : current.depth() == 0 || current._springParticipating && current.hasParticipatedTransactionCompleted();

            if (remove) {
                if (previous == null) {
                    head = next;
                } else {
                    previous._shadowed = next;
                }
                current._shadowed = null;
            } else {
                previous = current;
            }

            current = next;
        }

        return head;
    }

    /**
     * Rolls back the transactions that a command run outside a transaction left open on this data source.
     * Each ends as by {@code rollbackIfNotCommitted()} of its outermost
     * scope, its nested scopes exited first; a participating one marks its Spring-managed transaction rollback-only. A failure
     * is added to {@code failures}. WHY: reported only, such a transaction stayed registered on the thread, so subsequent work
     * on the data source joined it, and its connection stayed held on the (pooled) thread.
     *
     * @param ds the data source on the current thread
     * @param creator the transaction registry that was suspended
     * @param failures receives the failure of each rollback that throws
     * @return what has become of them, to follow "it " in a message (see {@link #rollbackOutcome()}): that of the first one
     *         whose rollback did not succeed, or else that of the first one
     */
    private static String rollBackLeftOpen(final javax.sql.DataSource ds, final CreatedBy creator, final List<Throwable> failures) {
        String outcome = null;
        boolean outcomeIsFailure = false;

        for (TransactionContext leaked; (leaked = creator.current(ds)) != null;) {
            try {
                final SqlTransaction outermost = leaked._openScopes.peekLast();

                if (outermost != null) {
                    leaked.rollbackIfNotCommitted(outermost);
                }
            } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                // Restore any reported interrupt when attaching the failure, after all rollbacks have run.
                failures.add(e);
            } finally {
                // Removed whatever its rollback did, so that the loop ends: a transaction it hid, registered again, is next.
                if (creator.current(ds) == leaked) {
                    creator.replace(ds, leaked.unlink(leaked));
                }
            }

            // A rollback that failed is reported, not one that succeeded before it.
            final boolean failed = leaked._status != Status.ROLLED_BACK;

            if (outcome == null || failed && !outcomeIsFailure) {
                outcome = leaked.rollbackOutcome();
                outcomeIsFailure = failed;
            }
        }

        return outcome;
    }

    /**
     * Returns the transaction available for new work on the current thread. A Spring participant is visible only
     * while its owner still accepts work and its holder is bound. A temporarily suspended owner stays registered
     * so it can be found again when Spring resumes it.
     *
     * @param ds the data source
     * @param creator the transaction creator type, must not be {@code null}
     * @return the active transaction, or {@code null} if none exists (or it is hidden)
     * @throws IllegalArgumentException if {@code creator} is {@code null}
     */
    static TransactionContext getTransaction(final javax.sql.DataSource ds, final CreatedBy creator) throws IllegalArgumentException {
        N.checkArgNotNull(creator, cs.creator);

        TransactionContext current = creator.current(ds);
        if (current == null || !current._springParticipating) {
            return current;
        }

        // Spring can keep a completed holder bound through afterCommit/afterCompletion. Joining a
        // leaked scope then lets Spring's auto-commit reset commit a callback's rolled-back work.
        final Object bound = JdbcUtil.boundSpringResource(ds);
        TransactionContext previous = null;

        while (current != null) {
            if (!current._springParticipating) {
                return current;
            }

            final TransactionContext next = current._shadowed;
            if (current.hasParticipatedTransactionCompleted()) {
                // A leaked REQUIRES_NEW participant must neither hide the resumed owner nor keep the
                // completed connection reachable from a pooled thread. Its handle can still be closed.
                if (previous == null) {
                    creator.replace(ds, next);
                } else {
                    previous._shadowed = next;
                }
                current._shadowed = null;
            } else if (current._springResource == bound) {
                return current;
            } else {
                previous = current;
            }

            current = next;
        }

        return null;
    }

    /**
     * Registers {@code tran} on its owner thread. A transaction registered there before can only be a participating one
     * hidden from {@link #getTransaction(javax.sql.DataSource, CreatedBy)} (callers register a transaction only when that
     * method returns {@code null}): {@code tran} keeps it, and registers it again when its own outermost scope exits.
     *
     * @param tran the transaction to register, must not be {@code null}
     * @return the previously registered transaction for that thread and data source, or {@code null}
     */
    static TransactionContext putTransaction(final TransactionContext tran) {
        tran.assertOwnerThread();
        final TransactionContext previous = tran._creator.replace(tran._ds, tran);

        tran._shadowed = previous;

        if (tran._springParticipating) {
            tran._springOwner.participantRegistered(tran._creator);
        }

        return previous;
    }

    @Override
    public String toString() {
        // No depth: the context of another thread may be logged (see the class comment), and the open scopes may be read only
        // by their owner thread.
        return "TransactionContext={id=" + _timedId + "}";
    }
}
