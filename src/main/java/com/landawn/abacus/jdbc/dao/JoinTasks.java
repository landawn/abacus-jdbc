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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

import javax.sql.DataSource;

import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinDelivery;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.stream.Stream;

/**
 * Submits a group of join operations in encounter order. An executor can cancel a future while its
 * JDBC action still runs, or start a task and then reject the submission. In either case the caller
 * waits for every started action and receives its failures before regaining access to the entities.
 *
 * @param <R> the result type of one property operation
 */
final class JoinTasks<R> implements Function<String, ContinuableFuture<R>> {
    private static final ThreadLocal<DaoBase<?, ?>> READING_PARENT = new ThreadLocal<>();
    private final long callerId = Thread.currentThread().threadId();
    private final Executor executor;
    private final Throwables.Function<String, R, SQLException> action;
    private final DaoBase<?, ?> daoBase;
    private final DataSource dataSource;
    private final List<JoinAction> submitted = new ArrayList<>();
    private boolean callerInterrupted;
    private InterruptedException waitInterruption;
    private boolean waitInterruptionReported;
    private JoinAction submitting;

    private JoinTasks(final Executor executor, final Throwables.Function<String, R, SQLException> action, final TransactionState txState) {
        this.executor = executor;
        this.action = action;
        this.daoBase = txState.dao();
        this.dataSource = txState.dataSource();
    }

    /**
     * A DAO's data source, resolved once, and whether the caller must stay on its own thread.
     *
     * @param dao the DAO, or {@code null} for a helper that is not a {@link DaoBase}
     * @param dataSource the resolved data source, or {@code null} if the DAO has none (always {@code null} without a DAO)
     * @param inTransaction whether {@code dataSource} is in a transaction; also {@code true} if that cannot be determined
     *        or there is no data source
     */
    record TransactionState(DaoBase<?, ?> dao, DataSource dataSource, boolean inTransaction) {
    }

    /**
     * Runs {@code action} for each name: one at a time on the calling thread, stopping at the first failure, when the DAO
     * is in a transaction, its transaction state cannot be determined, or it has no data source; otherwise as one task per
     * name on {@code requested}, waiting for every task before the first failure is thrown.
     */
    static void load(final JoinEntityBase<?, ?> dao, final Collection<String> names, final Executor requested,
            final Throwables.Consumer<String, SQLException> action) throws SQLException {
        // A separate thread would miss uncommitted writes and could block on a connection held by this caller.
        // Resolve dataSource() once and pin it across all sequential property loads so a dynamically routed
        // dataSource() cannot switch targets mid-transaction.
        final TransactionState txState = transactionState(dao);
        if (txState.inTransaction()) {
            // Translate failures and restore the caller's interrupt status as the executor path does,
            // so a caller sees the same failure types on both paths.
            withPin(txState.dao(), txState.dataSource(), () -> {
                for (final String name : names) {
                    try {
                        action.accept(name);
                    } catch (final Exception ex) {
                        if (DaoUtil.isLocalInterruption(ex)) {
                            Thread.currentThread().interrupt();
                        }

                        if (dao instanceof UncheckedJoinEntityReadOps<?, ?>) {
                            DaoUtil.throwUncheckedSQLException.accept(ex);
                        } else {
                            DaoUtil.throwSQLExceptionAction.accept(ex);
                        }
                    }
                }
                return null;
            });

            return;
        }

        final JoinTasks<Void> tasks = new JoinTasks<>(requested, name -> {
            action.accept(name);
            return null;
        }, txState);

        try {
            final List<ContinuableFuture<Void>> futures = submit(names, tasks);
            if (dao instanceof UncheckedJoinEntityReadOps<?, ?>) {
                DaoUtil.complete(futures, tasks, DaoUtil.throwUncheckedSQLException);
            } else {
                DaoUtil.complete(futures, tasks, DaoUtil.throwSQLExceptionAction);
            }
        } catch (final Throwable failure) {
            tasks.finish(failure);
            throw failure;
        }
    }

    /**
     * Loads several associations of existing parents on the calling thread, from a single database.
     *
     * @param parents the parent, or the non-empty list of parents
     */
    static void loadInto(final JoinEntityBase<?, ?> dao, final Object parents, final Collection<String> names,
            final Throwables.Consumer<String, SQLException> action) throws SQLException {
        JoinDelivery.loadExisting(parents, shared -> shared.run(() -> runPinned(dao, () -> {
            for (final String name : names) {
                action.accept(name);
            }
        })));
    }

    /** As {@link #load(JoinEntityBase, Collection, Executor, Throwables.Consumer)}, for associations of the given existing parents. */
    static void loadInto(final JoinEntityBase<?, ?> dao, final Object parents, final Collection<String> names, final Executor requested,
            final Throwables.Consumer<String, SQLException> action) throws SQLException {
        // load() waits for every task it started, also when one fails, so no task can still attach a child afterwards.
        JoinDelivery.loadExisting(parents, shared -> load(dao, names, requested, name -> shared.run(() -> action.accept(name))));
    }

    /** Runs validated, independent deletes outside a transaction using an already-resolved {@link TransactionState}. */
    static int delete(final JoinEntityBase<?, ?> dao, final TransactionState txState, final Collection<String> names, final Executor executor,
            final Throwables.Function<String, Integer, SQLException> action) throws SQLException {
        final JoinTasks<Integer> tasks = new JoinTasks<>(executor, action, txState);
        int count = 0;
        Throwable failure = null;
        try {
            final List<ContinuableFuture<Integer>> futures = submit(names, tasks);
            count = dao instanceof UncheckedJoinEntityDeleteOps<?, ?> ? DaoUtil.completeSum(futures, tasks, DaoUtil.throwUncheckedSQLException)
                    : DaoUtil.completeSum(futures, tasks, DaoUtil.throwSQLExceptionAction);
            return count;
        } catch (final Throwable ex) {
            failure = ex;
            try {
                tasks.finish(ex);
            } catch (final Throwable primary) {
                failure = primary;
                throw primary;
            }
            throw ex;
        } finally {
            // A task can finish its DELETE even if execute() throws. Wait for it before allowing
            // the caller's next read to refill the cache. Inline transactional deletes skip this path.
            if (!tasks.submitted.isEmpty()) {
                DaoUtil.completedJoinDeletes(dao, tasks::submittedNames, count, tasks.dataSource, failure);
            }
        }
    }

    private Collection<String> submittedNames() {
        // An executor can edit the input collection or reject a task before later names are submitted.
        final List<String> names = new ArrayList<>(submitted.size());
        for (final JoinAction task : submitted) {
            names.add(task.name);
        }
        return names;
    }

    @Override
    public ContinuableFuture<R> apply(final String name) {
        submitting = new JoinAction(name);
        submitted.add(submitting);
        final ContinuableFuture<R> future = ContinuableFuture.call(submitting, executor);
        submitting = null;
        return future;
    }

    // FutureTask discards an action's exception if cancellation wins. Also, execute() can
    // run a task and then throw, in which case the caller never receives its future.
    private final class JoinAction implements Callable<R> {
        private final String name;
        private boolean running;
        private boolean closed;
        private Throwable failure;

        private JoinAction(final String name) {
            this.name = name;
        }

        @Override
        public R call() throws SQLException {
            synchronized (this) {
                if (closed) {
                    // An executor may have scheduled this task before throwing from execute().
                    return null;
                }
                running = true;
            }

            try {
                // Pins are per thread. Pin the source resolved by the caller here too, so a dynamically
                // routed DAO uses the same database on every worker.
                return withPin(daoBase, dataSource, () -> action.apply(name));
            } catch (final Throwable ex) {
                failure = ex;
                // A caller-runs executor can mix inline work with background tasks. Only the submitting
                // thread ever reads or writes the flag. Defer restoration so later waits can finish.
                if (Thread.currentThread().threadId() == callerId && DaoUtil.isLocalInterruption(ex)) {
                    Thread.interrupted(); // Defer restoration to finish() so awaiting earlier background tasks does not observe a spurious interrupt.
                    callerInterrupted = true;
                }

                throw ex;
            } finally {
                synchronized (this) {
                    running = false;
                    if (closed) {
                        notifyAll();
                    }
                }
            }
        }

        // FutureTask.cancel(false) can succeed during a JDBC call. Prevent a late start, or
        // wait for this action itself before reading its failure and returning its entities.
        private synchronized Throwable closeAndAwait() {
            closed = true;
            while (running) {
                try {
                    wait();
                } catch (final InterruptedException e) {
                    recordWaitInterruption(e);
                }
            }
            return failure;
        }
    }

    /**
     * Records the first wait interruption seen across {@code submit}, {@code awaitAll}, and {@code closeAndAwait}.
     *
     * @return {@code true} only when this call recorded the very first wait interruption
     */
    boolean recordWaitInterruption(final InterruptedException e) {
        if (waitInterruption == null) {
            waitInterruption = e;
            return true;
        }

        return false;
    }

    /** Marks the recorded wait interruption as already attached to the collected failure in encounter order. */
    void markWaitInterruptionReported() {
        waitInterruptionReported = true;
    }

    /** Returns the recorded wait interruption if not yet attached, marking it reported. */
    InterruptedException takeUnreportedWaitInterruption() {
        if (waitInterruption != null && !waitInterruptionReported) {
            waitInterruptionReported = true;
            return waitInterruption;
        }

        return null;
    }

    /** Retrieves the outcome that cancellation hid, before processing the next task. */
    Throwable awaitAction(final int index) {
        return submitted.get(index).closeAndAwait();
    }

    private void finish(final Throwable primary) {
        Throwable failure = primary;
        // If execute() threw after starting work, only the last submission has no future to drain.
        if (submitting != null) {
            callerInterrupted |= Thread.interrupted(); // a previous wait may have restored this interrupt
            final Throwable unreported = submitting.closeAndAwait();
            if (unreported != null) {
                failure = DaoUtil.collectSubmittedTaskFailure(failure, unreported);
            }
        }
        final InterruptedException unreportedWait = takeUnreportedWaitInterruption();
        if (callerInterrupted || waitInterruption != null) {
            Thread.currentThread().interrupt();
        }
        if (unreportedWait != null) {
            failure = DaoUtil.collectSubmittedTaskFailure(failure, unreportedWait);
        }

        if (failure != primary && failure instanceof final Error error) {
            throw error;
        }
    }

    /** Resolves the DAO's data source once (honoring any active pin) and determines whether it is in a transaction. */
    static TransactionState transactionState(final JoinEntityBase<?, ?> dao) {
        final DaoBase<?, ?> daoBase = dao instanceof final DaoBase<?, ?> base ? base : null;
        // WHY: honor an active outer DaoUtil.withPinnedDataSource on a custom DaoBase instead of
        // re-querying dataSource(), which could route to a different target or overwrite the outer pin.
        final DataSource pinned = DaoUtil.pinnedDataSource(daoBase);
        final DataSource ds = pinned != null ? pinned : (daoBase != null ? daoBase.dataSource() : null);

        if (ds == null) {
            return new TransactionState(daoBase, null, true);
        }

        try {
            return new TransactionState(daoBase, ds, JdbcUtil.isInTransaction(ds));
        } catch (final RuntimeException e) {
            // The fallback consumes the exception. A proxy may have wrapped this thread's
            // interruption, while an asynchronous failure belongs to the worker that reported it.
            if (DaoUtil.isLocalInterruption(e)) {
                Thread.currentThread().interrupt();
            }
            return new TransactionState(daoBase, ds, true);
        }
    }

    /**
     * Resolves {@code dao}'s data source once and pins it across {@code action} when not already pinned,
     * so sequential multi-property join loads on a dynamically routed DAO stay on a single database.
     */
    static void runPinned(final JoinEntityBase<?, ?> dao, final Throwables.Runnable<SQLException> action) throws SQLException {
        if (!(dao instanceof final DaoBase<?, ?> base)) {
            action.run();
            return;
        }
        DaoUtil.callPinned(base, () -> {
            action.run();
            return null;
        });
    }

    static <R> R readJoined(final JoinEntityBase<?, ?> dao, final Throwables.Supplier<R, SQLException> read, final Throwables.Consumer<R, SQLException> loader)
            throws SQLException {
        return callPinned(dao, () -> JoinDelivery.read(dao instanceof final DaoBase<?, ?> base ? base : null, read, loader));
    }

    /** Whether {@link #callPinned(JoinEntityBase, Throwables.Supplier)} is running for {@code dao} on this thread. */
    static boolean isReadingParent(final DaoBase<?, ?> dao) {
        return dao != null && READING_PARENT.get() == dao;
    }

    /**
     * Runs a parent query and its join loads on a single database: resolves {@code dao}'s data source once and pins
     * it across {@code action} when not already pinned. While {@code action} runs, {@link #isReadingParent(DaoBase)}
     * reports {@code dao}, so its cache does not hand out a shared parent that the join loads would modify.
     */
    static <R> R callPinned(final JoinEntityBase<?, ?> dao, final Throwables.Supplier<R, SQLException> action) throws SQLException {
        if (!(dao instanceof final DaoBase<?, ?> base)) {
            return action.get();
        }

        // A direct Interface.super call bypasses the proxy's join-method interceptor. Mark
        // only this DAO while fetching the parent that is about to be modified in place.
        final DaoBase<?, ?> previous = READING_PARENT.get();
        READING_PARENT.set(base);
        try {
            return DaoUtil.callPinned(base, action);
        } finally {
            if (previous == null) {
                READING_PARENT.remove();
            } else {
                READING_PARENT.set(previous);
            }
        }
    }

    /**
     * Keeps the route pinned at stream creation. If none is pinned, selects one on first traversal.
     * Parent stream construction, batch reads and join loads use that route. Downstream callbacks
     * see the consumer's own route, even when it differs from the route captured here.
     */
    @SuppressWarnings("resource")
    static <T> Stream<T> streamPinned(final ReadOps<T, ?> dao, final Collection<String> names, final Condition cond,
            final Throwables.Consumer<List<T>, SQLException> batchLoader) {
        // The caller may mutate the projection before traversal. Keep the original selection, including null for defaults.
        final List<String> selection = DaoUtil.snapshotArguments(names);
        // A MANDATORY method verifies the transaction on this source, then releases the pin before traversal.
        final DataSource creationSource = DaoUtil.pinnedDataSource(dao);
        return Stream.defer(() -> {
            final DataSource pinned = creationSource != null ? creationSource : DaoUtil.pinnedDataSource(dao);
            final DataSource ds = pinned != null ? pinned : dao.dataSource();

            // A stream override can capture dataSource() immediately even when the query itself is lazy.
            return withPin(dao, ds, () -> {
                final Stream<T> parent = dao.stream(selection, cond);
                try {
                    final JoinDelivery.Batches<T> batches = new JoinDelivery.Batches<>(dao, parent, batchLoader);
                    // The loader fetches each batch under the captured route. Transfer individual rows
                    // only on next(), so closing after hasNext() can still reclaim the whole batch.
                    return Stream.iterate(batches::hasNext, batches::next).onClose(batches::close);
                } catch (final Throwable failure) {
                    // Stream.defer can only close a successfully constructed pipeline.
                    try (parent) {
                        throw failure;
                    }
                }
            });
        });
    }

    /**
     * Runs {@code operation} with {@code ds} pinned for {@code dao}. Adds no pin if {@code ds} is {@code null}
     * or already the effective pin.
     */
    static <T, E extends Exception> T withPin(final DaoBase<?, ?> dao, final DataSource ds, final Throwables.Supplier<T, E> operation) throws E {
        return ds == null || DaoUtil.pinnedDataSource(dao) == ds ? operation.get() : DaoUtil.withPinnedDataSource(dao, ds, operation);
    }

    /**
     * Submits one task per property in encounter order. If submission fails, drain the earlier tasks
     * before propagating the failure so they cannot keep modifying the entities or deleting rows.
     * A task error takes precedence over a rejection, as it does on normal completion.
     *
     * @param <R> the task result type
     * @param names the properties to process
     * @param taskSubmitter submits the task for a property
     * @return all accepted futures in submission order
     * @throws RejectedExecutionException if the executor rejects a task and no earlier task throws an error; any other
     *         submission failure is likewise rethrown as itself, with the failures of earlier tasks suppressed on it
     */
    static <R> List<ContinuableFuture<R>> submit(final Collection<String> names, final Function<? super String, ContinuableFuture<R>> taskSubmitter) {
        final List<ContinuableFuture<R>> futures = new ArrayList<>(names.size());

        try {
            for (final String name : names) {
                futures.add(taskSubmitter.apply(name));
            }
        } catch (final Throwable submitFailure) { // An executor may also throw an undeclared checked exception.
            final boolean localSubmitInterruption = DaoUtil.isLocalInterruption(submitFailure);
            if (localSubmitInterruption) {
                Thread.interrupted(); // Clear before draining futures so earlier waits do not manufacture a suppressed interrupt.
            }
            InterruptedException waitInterruption = null;
            Throwable failure = submitFailure;
            // Avoid capturing ? super String in Eclipse's instanceof check for cancelled join tasks.
            final Function<?, ?> submitter = taskSubmitter;
            final JoinTasks<?> joins = submitter instanceof final JoinTasks<?> t ? t : null;
            int index = 0;

            for (final ContinuableFuture<R> future : futures) {
                while (true) {
                    try {
                        future.get();
                        break;
                    } catch (final InterruptedException e) {
                        // Finish waiting and report the first interruption on whichever failure wins.
                        // An accepted task may still throw an Error that outranks the rejection.
                        // WHY: share wait-interruption tracking with JoinTasks so an interruption during
                        // future.get() and another during closeAndAwait() never attach two wait interruptions.
                        if (joins != null) {
                            joins.recordWaitInterruption(e);
                        } else if (waitInterruption == null) {
                            waitInterruption = e;
                        }
                    } catch (final ExecutionException | RuntimeException e) { // Includes CancellationException.
                        failure = DaoUtil.collectSubmittedTaskFailure(failure, e);
                        if (e instanceof CancellationException && joins != null) {
                            final Throwable cancelled = joins.awaitAction(index);
                            final InterruptedException awaitInterrupted = joins.takeUnreportedWaitInterruption();
                            if (awaitInterrupted != null) {
                                failure = DaoUtil.collectSubmittedTaskFailure(failure, awaitInterrupted);
                            }
                            if (cancelled != null) {
                                failure = DaoUtil.collectSubmittedTaskFailure(failure, cancelled);
                            }
                        }
                        break;
                    }
                }
                index++;
            }

            final InterruptedException reportedWait = joins != null ? joins.takeUnreportedWaitInterruption() : waitInterruption;
            if (reportedWait != null || (joins != null && joins.waitInterruption != null) || localSubmitInterruption) {
                Thread.currentThread().interrupt();
            }

            if (reportedWait != null) {
                failure = DaoUtil.collectSubmittedTaskFailure(failure, reportedWait);
            }

            if (failure instanceof final Error error) {
                throw error;
            }

            // Only a task Error can replace the submission failure, so preserve its original type here.
            throw submitFailure;
        }

        return futures;
    }
}
