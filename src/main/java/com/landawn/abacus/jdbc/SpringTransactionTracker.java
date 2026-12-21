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

package com.landawn.abacus.jdbc;

import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.transaction.ConfigurableTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * Tells this library, from a Spring transaction manager, when each transaction it runs is committed or rolled back, so that
 * the library follows the transaction that actually owns a data source's connection. Required for participating
 * {@link SqlTransaction} scopes; optional for ordinary SQL and scope-free queries. Register it before transactions begin with every
 * transaction manager whose transactions this library's work joins ({@code DataSourceTransactionManager},
 * {@code JdbcTransactionManager}, {@code JpaTransactionManager} or another {@code AbstractPlatformTransactionManager} whose
 * transaction object exposes its JDBC connection holder); it needs Spring 6.1 or later. One instance can be registered with
 * any number of transaction managers: it keeps no state of its own.
 *
 * <p>Participating scopes require the owner recorded when the transaction began. Synchronizations first registered in
 * {@code beforeCompletion} miss Spring's snapshot, and worker threads cannot observe their owner's thread-local phase.
 * A scope therefore cannot infer its lifetime from synchronization ordering or another manager's transaction.
 * With synchronization enabled, generated-ID restoration and cache invalidation follow this same owner even when
 * another transaction manager suspends its callbacks. Synchronization disabled on the owner still prevents observing
 * those callbacks. Ordinary SQL and scope-free queries remain usable without tracking.
 * The tracker does not prevent asynchronous handoff
 * of scope-free queries or propagate Spring transactions to worker threads; see {@link AbstractQuery} for the caller's
 * responsibilities. Untracked DAO caches retain the holder/synchronization limits described in
 * {@link com.landawn.abacus.jdbc.annotation.CacheResult}.</p>
 *
 * <p><b>Savepoints.</b> With synchronization enabled on the owner, Spring 6.2 and later report
 * savepoint rollbacks. Prefer {@code PROPAGATION_NESTED} when two transaction managers are active.
 * The execution listener identifies which manager started that scope and installs a callback before
 * savepoint creation, even inside the other manager's {@code PROPAGATION_NOT_SUPPORTED} scope.
 * When that nested scope completes, its savepoint no longer delays ID restoration on a later
 * participating rollback, even if an application callback retains the savepoint object. If a
 * listener creates additional manual savepoints during the same begin notification, identifying
 * the held one requires reflective access to Spring's protected {@code AbstractTransactionStatus.getSavepoint()}.
 * Avoid mixing these calls when that package is closed to reflection. Otherwise callbacks can remain
 * associated with the manager dispatching them. A listener that aborts a nested begin can
 * prevent Spring from reporting the failure. While the failed status is reachable, savepoints
 * on another manager can then delay ID restoration until that manager completes. A nested scope whose commit
 * fails (whether savepoint release throws a {@code TransactionException} reported via {@code afterCommit}
 * with default {@code rollbackOnCommitFailure == false}, or a failure triggers {@code afterRollback} without
 * rolling back to the savepoint) or whose savepoint rollback fails releases its savepoint mark and keeps its
 * generated IDs until the enclosing transaction completes.</p>
 *
 * <p>For a manual {@code TransactionStatus.createSavepoint()}, create the savepoint while its own
 * manager controls synchronization. The creation callback supplies only the savepoint object, so
 * creating one under a different manager can associate ID restoration with the wrong transaction.
 * Roll back a manual savepoint while the owner or another tracked transaction controls synchronization.
 * A nontransactional scope can have active synchronization with no tracker callback. Spring sends
 * no execution-listener notification for a manual rollback, so the entity may keep an ID for a row
 * that was rolled back. Manual savepoint release is also unreported. Retaining a released manual
 * savepoint may delay restoration until the transaction rolls back.</p>
 *
 * <p>The tracker marks the owner as deciding in its {@code beforeCommit}/{@code beforeRollback} listener. Participating
 * scopes and queries associated with them use that boundary even before the physical commit/rollback starts. The tracker
 * does not prohibit statement execution on the completing connection. Database work in completion callbacks must use an
 * independent transaction such as Spring's {@code PROPAGATION_REQUIRES_NEW} or DAO {@code REQUIRES_NEW}; Spring gives this
 * guidance for both {@code afterCommit} and {@code afterCompletion}. Work on the completing transaction has no SQL safety
 * or cache-consistency guarantee. See {@link JdbcUtil} for the callback contract and Spring documentation.</p>
 *
 * <p><b>Registration requirements.</b> Register the tracker first on every transaction manager for
 * a data source. {@link #register(ConfigurableTransactionManager...)} places it before other execution
 * listeners. A {@link Registrar} bean applies this to every manager in a Spring context. A transaction
 * begun before registration is untracked. Participating scopes and savepoints share the enclosing
 * owner's completion record.</p>
 *
 * <p>Registering only some managers for a data source is unsupported. A participating scope cannot join
 * a transaction whose owner is unknown. Reusing a previously bound holder can make an untracked
 * transaction appear complete, causing work to use a separate connection and survive rollback.</p>
 *
 * <p>Spring stops notifying execution listeners if one throws. Registering first protects completion
 * reports from later failures in {@code afterCommit} or {@code afterRollback}. A failure in
 * {@code beforeRollback} can skip every completion listener. The same applies when {@code beforeCommit}
 * throws a {@code TransactionException} such as {@code TransactionSystemException}, unless rollback on
 * commit failure is enabled. With synchronization enabled, the tracker still receives a completion callback.</p>
 *
 * <p>Do not throw {@code UnexpectedRollbackException} from a {@code beforeCommit} listener or
 * synchronization. Spring can then report a clean rollback without having committed or rolled back.
 * Restoring auto-commit during cleanup can still commit the work. The tracker releases cache blocks on
 * the reported rollback, so a concurrent read could cache values from before that commit.</p>
 *
 * <p>Each report applies to the record of the transaction it is about, made when that transaction began: a later
 * transaction with the same connection holder gets a record of its own. The completion is also reported by a transaction
 * synchronization the tracker registers when a transaction begins, as Spring runs every synchronization's
 * {@code afterCompletion} callback whatever the others throw. This synchronization runs first, including ahead of
 * equal-priority callbacks installed by the manager before {@code afterBegin}, while preserving their relative order.
 * A failing {@code beforeCommit} synchronization can skip the execution-listener notification; this fallback still
 * publishes completion before application callbacks attempt to complete participating scopes.</p>
 *
 * <p>A failed or unreported completion keeps affected DAO caches disabled until a later clean completion report or
 * explicit {@link #confirmSettled(long)} confirmation. This applies to JDBC and JPA alike: Spring clears JDBC holders even
 * when resetting the connection failed. A single failed commit can also leave pending work on a pre-bound connection
 * whose auto-commit was already disabled: Spring neither restores auto-commit nor releases that connection during cleanup.
 * Neither an entity manager's closed flag nor garbage collection proves that pending database work has settled.
 * A successful rollback reported after a failed commit automatically releases that transaction's cache block; explicit
 * confirmation is needed only when no clean completion is reported. Cache-affecting transactions are retained from their
 * first write, so a missing notification cannot silently release the cache block. Transactions that affect no DAO cache
 * need no retained record.
 * Only metadata is retained, not connections, entity managers, transaction statuses or exceptions.</p>
 *
 * <p><b>Avoiding confirmations.</b> {@code DataSourceTransactionManager} with its default settings reports every failed
 * commit as an unknown outcome (it wraps the {@code SQLException} in a {@code TransactionSystemException}), also a routine
 * one such as a deadlock or a serialization failure, which the database has rolled back: each then needs a confirmation.
 * {@code JdbcTransactionManager} translates a recognized commit failure into a {@code DataAccessException}, for which Spring
 * rolls the transaction back, and {@code setRollbackOnCommitFailure(true)} makes any transaction manager roll back after a
 * failed commit: a clean rollback report then releases the block without a confirmation.</p>
 *
 * <p><b>Scope of a block.</b> The blocks are kept per table name, ignoring case, not per data source or cache: an unresolved
 * transaction keeps the DAO caches of every data source in the process out of the tables it wrote, and out of the other
 * table names that share their hashed slot; a write through a DAO with an empty table name blocks every table.</p>
 *
 * <p>{@link #unresolvedTransactions()} and {@link #unresolvedTransactionCount()} expose failed completions and missing
 * reports detected after Spring marks the execution completed (or its status becomes unreachable). Detection of a missing
 * report can be delayed until the next cache read or monitoring call. Cross-thread detection of missing completion reports
 * is best-effort and is not guaranteed while the transaction status remains reachable (Spring keeps its completion in a
 * plain field). Until detection, unresolved snapshots may omit the transaction and confirmation may be rejected; caching
 * remains blocked. A warning identifies the transaction ID, its tables and the failure reported, if any.
 * Recovery is per transaction, never global: after verifying that that transaction's pending work can no longer commit,
 * confirm its ID. Closing an entity manager or returning from Spring's cleanup is not that verification. Without a clean
 * report or explicit confirmation, caching remains disabled indefinitely. The registry is process-local; restarting is not
 * a substitute for settling database work or invalidating any externally persisted cache.</p>
 *
 * <p><b>Spring Configuration Examples:</b></p>
 * <pre>{@code
 * // For every transaction manager of the application context (a static bean method: it is a BeanPostProcessor).
 * @Bean
 * public static SpringTransactionTracker.Registrar springTransactionTrackerRegistrar() {
 *     return new SpringTransactionTracker.Registrar();
 * }
 *
 * // Or for one transaction manager.
 * @Bean
 * public DataSourceTransactionManager transactionManager(DataSource dataSource) {
 *     DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
 *     SpringTransactionTracker.register(transactionManager);
 *     return transactionManager;
 * }
 * }</pre>
 *
 * @see SqlTransaction
 * @see com.landawn.abacus.jdbc.annotation.CacheResult
 */
public final class SpringTransactionTracker implements TransactionExecutionListener {

    private static final SpringTransactionTracker INSTANCE = new SpringTransactionTracker();

    /**
     * Creates a tracker. Every instance reports to the same records.
     */
    public SpringTransactionTracker() {
        // stateless
    }

    /**
     * A monitoring snapshot of one transaction that still blocks DAO caching without a confirmed outcome.
     *
     * @param id unique ID within this process, used by {@link #confirmSettled(long)}
     * @param transactionName Spring's transaction name, or an empty string when unnamed
     * @param tables immutable table-name list, ordered ignoring case; an empty name in the list means every table. The block
     *        covers these names for the DAO caches of every data source, and the other names sharing their hashed slot (see
     *        the scope of a block above)
     * @param beganAt when the transaction began
     * @param unresolvedSince when this library first saw its outcome unresolved: at the failure report, or, when no report
     *        came, at the first cache read or monitoring call after Spring ended the transaction's execution
     * @param failure a compact description of what left it unresolved: the class and message (truncated to 200 characters)
     *        of the failure the transaction manager reported, {@code "unknown outcome"} when Spring reported only an unknown
     *        status, or {@code "no completion report"} when no report came. The exception itself is not retained: it can
     *        retain application objects through its cause or fields
     */
    public record UnresolvedTransaction(long id, String transactionName, List<String> tables, Instant beganAt, Instant unresolvedSince, String failure) {
        /**
         * Creates an immutable snapshot. Constructing one does not register or resolve a transaction.
         *
         * @param id transaction ID
         * @param transactionName transaction name
         * @param tables affected table names
         * @param beganAt when the transaction began
         * @param unresolvedSince when its outcome was first seen unresolved
         * @param failure what left it unresolved
         * @throws NullPointerException if {@code tables} is {@code null} or contains a {@code null} element
         */
        public UnresolvedTransaction {
            tables = List.copyOf(tables);
        }
    }

    /**
     * Returns an immutable snapshot of transactions with cache-affecting writes and failed or missing completion reports.
     * Active transactions are excluded. Concurrent completion or failure can change the registry after this snapshot.
     * Logs the one-time warning of each listed transaction not warned of yet.
     *
     * @return unresolved transactions, ordered by ID
     */
    public static List<UnresolvedTransaction> unresolvedTransactions() {
        final List<SpringTransactionOwners.Unresolved> unresolved = SpringTransactionOwners.unresolvedTransactions();
        if (unresolved.isEmpty()) {
            return List.of();
        }

        return unresolved.stream()
                .map(record -> new UnresolvedTransaction(record.id(), record.transactionName(), record.tables(), Instant.ofEpochMilli(record.beganAt()),
                        Instant.ofEpochMilli(record.unresolvedSince()), record.failure()))
                .toList();
    }

    /**
     * Returns the current monitoring count; concurrent completion or failure can change it immediately. Like
     * {@link #unresolvedTransactions()}, logs the one-time warning of each counted transaction not warned of yet.
     *
     * @return number of unresolved transactions with cache-affecting writes
     */
    public static int unresolvedTransactionCount() {
        return SpringTransactionOwners.unresolvedTransactionCount();
    }

    /**
     * Acknowledges externally verified settlement of one unresolved transaction and allows its cache blocks to expire on
     * the next read. The caller must establish that all its pending work has committed, rolled back or otherwise cannot
     * commit later, including work left by failed cleanup. This method does not perform database recovery. An entity
     * manager's close, holder collection or Spring cleanup returning is insufficient evidence on its own.
     *
     * <p>Evidence of settlement is, for example, that the physical connection holding the work was closed or aborted (not
     * returned to a pool), that the database ended its session, or that the database shows no open transaction for it.
     * Seeing the expected rows in a query is not: pending work could still commit afterwards. Nothing releases a block
     * automatically, neither elapsed time nor garbage collection: nothing bounds when pending work may still commit. The
     * registry is process-local, but a restart doesn't settle the database work either.</p>
     *
     * <p>Only this ID is affected; other transactions, including failures arriving concurrently, remain blocked. Repeated
     * confirmation is harmless. A clean completion report also removes the record. Reads that began while the block was
     * present remain ineligible to cache their results.</p>
     *
     * @param transactionId ID from {@link #unresolvedTransactions()} or its warning log
     * @return {@code true} if this call resolved the record; {@code false} if it was already resolved or is unknown (an
     *         ID of a transaction that wrote no table through a DAO with a cache is unknown: it blocks no cache)
     * @throws IllegalStateException if the ID belongs to a transaction still active with no failure report
     */
    public static boolean confirmSettled(final long transactionId) throws IllegalStateException {
        return SpringTransactionOwners.confirmSettled(transactionId);
    }

    /**
     * Acknowledges the externally verified settlement of each of the given unresolved transactions, and of no other (see
     * {@link #confirmSettled(long)} for what the caller must establish first). Pass the IDs of a snapshot from
     * {@link #unresolvedTransactions()} whose transactions were verified: a transaction that becomes unresolved meanwhile is
     * not among them, and stays blocked. The input is traversed once. Unknown and completed IDs are
     * skipped. Nothing is confirmed if any ID belongs to a transaction still active with no failure report.
     *
     * @param transactionIds the IDs, from {@link #unresolvedTransactions()} or the warning log
     * @return the IDs this call resolved, in the order given, without duplicates
     * @throws IllegalArgumentException if {@code transactionIds} or one of its elements is {@code null}
     * @throws IllegalStateException if one of the IDs belongs to a transaction still active with no failure report
     */
    public static List<Long> confirmSettled(final Collection<Long> transactionIds) throws IllegalArgumentException, IllegalStateException {
        if (transactionIds == null) {
            throw new IllegalArgumentException("'transactionIds' cannot be null");
        }

        return SpringTransactionOwners.confirmSettled(transactionIds);
    }

    /**
     * Registers a tracker with each of {@code transactionManagers}, before their other execution listeners (see the
     * registration requirements above), replacing any tracker registered with them before.
     *
     * @param transactionManagers the transaction managers, such as {@code DataSourceTransactionManager},
     *        {@code JdbcTransactionManager} or {@code JpaTransactionManager}
     * @throws IllegalArgumentException if {@code transactionManagers} or one of them is {@code null}
     */
    public static void register(final ConfigurableTransactionManager... transactionManagers) throws IllegalArgumentException {
        if (transactionManagers == null) {
            throw new IllegalArgumentException("'transactionManagers' cannot be null");
        }

        for (final ConfigurableTransactionManager transactionManager : transactionManagers) {
            if (transactionManager == null) {
                throw new IllegalArgumentException("An element of 'transactionManagers' cannot be null");
            }
        }

        for (final ConfigurableTransactionManager transactionManager : transactionManagers) {
            final List<TransactionExecutionListener> listeners = new ArrayList<>();
            listeners.add(INSTANCE);

            for (final TransactionExecutionListener listener : transactionManager.getTransactionExecutionListeners()) {
                if (!(listener instanceof SpringTransactionTracker)) {
                    listeners.add(listener);
                }
            }

            transactionManager.setTransactionExecutionListeners(listeners);
        }
    }

    /**
     * Registers a tracker, first, with every transaction manager of the Spring application context it is a bean of (see
     * {@link SpringTransactionTracker#register(ConfigurableTransactionManager...)}): every bean that is a
     * {@code ConfigurableTransactionManager}, once it is initialized. Declare it with a {@code static} bean method, as any
     * {@code BeanPostProcessor}, so that it is created before the transaction managers. Needs spring-beans.
     */
    public static final class Registrar implements BeanPostProcessor {
        /**
         * Creates a registrar.
         */
        public Registrar() {
            // stateless
        }

        @Override
        public Object postProcessAfterInitialization(final Object bean, final String beanName) {
            if (bean instanceof final ConfigurableTransactionManager transactionManager) {
                register(transactionManager);
            }

            return bean;
        }
    }

    @Override
    public void beforeBegin(final TransactionExecution transaction) {
        final SpringTransactionOwners.Owner owner = ownerOfNestedScope(transaction);
        if (owner != null) {
            JdbcUtil.SpringRollbackActions.preparingNestedScope(owner, transaction);
        }
    }

    // A nested scope shares a holder. Only its execution listener identifies the manager that created
    // its savepoint when Spring is dispatching synchronization callbacks to another transaction.
    private static SpringTransactionOwners.Owner ownerOfNestedScope(final TransactionExecution transaction) {
        if (transaction instanceof final DefaultTransactionStatus status && status.isNested() && !status.isNewTransaction() && status.hasTransaction()
                && status.getTransaction() instanceof final JdbcTransactionObjectSupport tx && tx.hasConnectionHolder()) {
            return SpringTransactionOwners.of(tx.getConnectionHolder());
        }

        return null;
    }

    @Override
    public void afterBegin(final TransactionExecution transaction, final Throwable beginFailure) {
        final SpringTransactionOwners.Owner nestedOwner = ownerOfNestedScope(transaction);
        if (nestedOwner != null) {
            final boolean savepointHeld = beginFailure == null && ((DefaultTransactionStatus) transaction).hasSavepoint();
            JdbcUtil.SpringRollbackActions.nestedScopeStarted(nestedOwner, transaction, savepointHeld);
            return;
        }

        if (beginFailure == null) {
            final Object holder = connectionHolderOf(transaction);

            if (holder != null) {
                // A missing report may be detected from the status, but its completion/GC never proves resource settlement.
                // Keep only a weak status reference: pending cache records must not retain database resources.
                final WeakReference<TransactionExecution> execution = new WeakReference<>(transaction);
                final SpringTransactionOwners.Owner owner = SpringTransactionOwners.began(transaction, holder, () -> {
                    final TransactionExecution status = execution.get();
                    return status == null || status.isCompleted();
                }, transaction.getTransactionName());

                // WHY also a synchronization: an earlier execution listener that throws from afterCommit or afterRollback, or
                // any listener that throws from beforeRollback (or, unless rollbackOnCommitFailure is set, a
                // TransactionException other than an UnexpectedRollbackException from beforeCommit), keeps Spring from calling
                // this one's, which left the transaction pending for good; Spring calls every synchronization's afterCompletion,
                // whatever the others throw, once the outcome is decided: with STATUS_COMMITTED or STATUS_ROLLED_BACK before
                // the afterCommit or afterRollback listeners, and with STATUS_UNKNOWN in the beforeRollback and beforeCommit
                // cases named here.
                // A failing beforeCommit synchronization can skip every execution-listener decision notification.
                // Publish the outcome before application afterCompletion callbacks so a scope cannot claim COMMITTED
                // after rollback, even when another callback has the same priority.
                JdbcUtil.SpringRollbackActions.registerFirst(owner);
            }
        }
    }

    @Override
    public void beforeCommit(final TransactionExecution transaction) {
        deciding(transaction);
    }

    @Override
    public void afterCommit(final TransactionExecution transaction, final Throwable commitFailure) {
        completed(transaction, commitFailure);
    }

    @Override
    public void beforeRollback(final TransactionExecution transaction) {
        // WHY: nested scopes do not mark the enclosing owner deciding (and deciding() ignores !isNewTransaction());
        // afterRollback handles nested rollback actions once the DB savepoint rollback succeeds.
        deciding(transaction);
    }

    @Override
    public void afterRollback(final TransactionExecution transaction, final Throwable rollbackFailure) {
        final SpringTransactionOwners.Owner nestedOwner = ownerOfNestedScope(transaction);
        if (nestedOwner != null) {
            if (rollbackFailure == null && !((DefaultTransactionStatus) transaction).hasSavepoint()) {
                if (nestedOwner.synchronization() instanceof final JdbcUtil.SpringRollbackActions actions) {
                    actions.nestedScopeRolledBack(transaction);
                } else {
                    // Under SYNCHRONIZATION_NEVER, participant logs hold the nested scope's status-keyed mark:
                    // drop the ended nested scope from the owner first so no late participant inherits it,
                    // then run nested rollback actions now that the DB savepoint rollback succeeded.
                    nestedOwner.removeUnsynchronizedNestedScope(transaction);
                    nestedOwner.forEachParticipantLog(false,
                            log -> log.completeNestedRollback(transaction, JdbcUtil.SpringRollbackActions::logSavepointFailure));
                }
            } else if (rollbackFailure == null || rollbackFailure instanceof TransactionException) {
                // WHY: a nested scope that reaches afterRollback with hasSavepoint() still true (e.g., a RuntimeException
                // from beforeCommit or failed savepoint release with rollbackOnCommitFailure == true) or with a
                // TransactionException (e.g., failed rollbackToHeldSavepoint() or doSetRollbackOnly()) has permanently ended
                // via cleanupAfterCompletion() without a confirmed rollback to the savepoint. Release its mark so subsequent
                // participating rollbacks are not blocked, while keeping its generated IDs for the enclosing transaction.
                // Raw non-TransactionException failures (synthetic SQLException in SpringTransactionParticipationTest) keep
                // the mark while the savepoint is treated as still held.
                releaseNestedScope(nestedOwner, transaction);
            }
            return;
        }

        completed(transaction, rollbackFailure);
    }

    private static void deciding(final TransactionExecution transaction) {
        if (transaction == null || !transaction.isNewTransaction()) {
            return;
        }

        final SpringTransactionOwners.Owner owner = SpringTransactionOwners.ofTransaction(transaction);

        if (owner != null) {
            owner.deciding();
        }
    }

    /**
     * Reports the completion of {@code transaction}. WHY a failure apart: a failed commit or rollback proves nothing about the
     * work on the connection. Spring's cleanup may still commit it (restoring auto-commit), or leave it pending (on a
     * connection bound before the transaction with auto-commit already off, which the cleanup neither resets nor releases, or
     * on one an entity manager keeps after the transaction), so the outcome stays unresolved until a clean report or a
     * confirmation of its settlement; reported as completed, the caches stored rows that the pending work then changed.
     */
    private static void completed(final TransactionExecution transaction, final Throwable failure) {
        final SpringTransactionOwners.Owner nestedOwner = ownerOfNestedScope(transaction);
        if (nestedOwner != null) {
            // Release on clean commit or when Spring reports a TransactionException via afterCommit (which
            // AbstractPlatformTransactionManager.processCommit() does only when rollbackOnCommitFailure == false,
            // never calling afterRollback before cleanupAfterCompletion() marks the nested status completed).
            // Non-TransactionException failures keep the mark until afterRollback (as exercised by SpringTransactionOwnersTest
            // and SpringTransactionParticipationTest).
            if (failure == null || failure instanceof TransactionException) {
                releaseNestedScope(nestedOwner, transaction);
            }
            return;
        }

        if (transaction == null || !transaction.isNewTransaction()) {
            return;
        }

        final SpringTransactionOwners.Owner owner = SpringTransactionOwners.ofTransaction(transaction);

        if (owner != null) {
            if (failure == null) {
                owner.completed();
            } else {
                owner.uncertain(failure);
            }
        }
    }

    // Removes an ended nested scope from unsynchronized owner tracking and discards its savepoint mark
    // while keeping actions registered after the mark for the enclosing transaction's outcome.
    private static void releaseNestedScope(final SpringTransactionOwners.Owner nestedOwner, final TransactionExecution transaction) {
        if (nestedOwner.synchronization() instanceof final JdbcUtil.SpringRollbackActions actions) {
            actions.nestedScopeCompleted(transaction);
        } else {
            nestedOwner.removeUnsynchronizedNestedScope(transaction);
            nestedOwner.forEachParticipantLog(false, log -> log.releaseMark(transaction));
        }
    }

    /**
     * Returns the connection holder the transaction of {@code transaction} binds to its data source.
     *
     * @param transaction the execution reported
     * @return the holder, or {@code null} if {@code transaction} is not a new transaction (a scope participating in one, or
     *         a savepoint of one, which share its transaction object: they complete with it), or its transaction object
     *         exposes no JDBC connection holder
     */
    private static Object connectionHolderOf(final TransactionExecution transaction) {
        if (transaction == null || !transaction.isNewTransaction()) {
            return null;
        }

        // WHY status.hasTransaction() before status.getTransaction(): DefaultTransactionStatus.getTransaction()
        // throws IllegalStateException("No transaction active") when its transaction object is null.
        return transaction instanceof final DefaultTransactionStatus status && status.hasTransaction()
                && status.getTransaction() instanceof final JdbcTransactionObjectSupport tx && tx.hasConnectionHolder() ? tx.getConnectionHolder() : null;
    }
}
