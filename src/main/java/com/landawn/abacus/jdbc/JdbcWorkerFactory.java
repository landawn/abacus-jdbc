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

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.IOUtil;

/** Creates JDBC-owned threads without retaining the application that happened to start the pool. */
final class JdbcWorkerFactory implements ThreadFactory {
    private final ThreadFactory workers;
    private final String hookName;
    private final Runnable shutdown;

    // Guarded by this factory. Counts worker lifetimes, including replacements, rather than submitted tasks.
    private int workerCount;
    private Thread shutdownHook;

    private JdbcWorkerFactory(final String workerPrefix, final String hookName, final Runnable shutdown) {
        workers = isolated(Thread.ofPlatform().name(workerPrefix, 1).daemon(true));
        this.hookName = hookName;
        this.shutdown = shutdown;
    }

    static AsyncExecutor newAsyncExecutor() {
        // WHY elastic queue with corePoolSize = 1 and maximumPoolSize = maxThreadNum:
        // - With a plain LinkedBlockingQueue and high corePoolSize, ThreadPoolExecutor spawns a new core worker
        //   on every sequential submission even when idle workers exist (accumulating up to 128-256 idle threads).
        // - With a plain LinkedBlockingQueue and low corePoolSize, maximumPoolSize is never reached.
        // - ElasticTaskQueue hands off to an idle worker whenever one is available (reusing 1 thread under sequential
        //   traffic), scales immediately up to maxThreadNum when concurrent blocking JDBC tasks exceed active workers,
        //   queues unboundedly once at maxThreadNum, and retires all idle workers after 180 seconds.
        final int maxThreadNum = Math.max(128, IOUtil.CPU_CORES * 16);
        final ElasticTaskQueue queue = new ElasticTaskQueue();
        final ElasticThreadPoolExecutor pool = new ElasticThreadPoolExecutor(1, maxThreadNum, 180L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final AsyncExecutor executor = new AsyncExecutor(pool);
        pool.setThreadFactory(new JdbcWorkerFactory("abacus-async-jdbc-", "abacus-async-jdbc-shutdown-hook", () -> {
            // AsyncExecutor borrows the pool. Stop both submission paths and wait for the queue once.
            executor.shutdown();
            shutdown(pool, shutdownTimeoutMillis());
        }));
        return executor;
    }

    static final class ElasticThreadPoolExecutor extends ThreadPoolExecutor {
        // ThreadPoolExecutor can call remove(command) and reject(command) after a successful offer.
        // Track the handoff for this submission, including reentrant calls from a rejection handler.
        private static final ThreadLocal<ExecuteFrame> EXECUTE_FRAME = new ThreadLocal<>();

        // Only a dequeue by ThreadPoolExecutor is followed by afterExecute or worker retirement.
        // getQueue() also allows application code (including a running task) to take work directly.
        private static final ThreadLocal<WorkerState> WORKER = new ThreadLocal<>();

        private static final class WorkerState {
            final ElasticThreadPoolExecutor pool;
            boolean ownsTask;

            WorkerState(final ElasticThreadPoolExecutor pool) {
                this.pool = pool;
            }
        }

        private static final class ExecuteFrame {
            final ElasticThreadPoolExecutor pool;
            final Runnable command;
            boolean queued;
            boolean rejected;

            ExecuteFrame(final ElasticThreadPoolExecutor pool, final Runnable command) {
                this.pool = pool;
                this.command = command;
            }
        }

        // Submitted only to make the pool start a worker, which then serves the queue.
        private static final Runnable START_WORKER = () -> {
        };

        // Queue size accounts for waiting tasks, including concurrent removals, purges and shutdownNow drains.
        // Count only pending submissions and tasks owned by a worker here.
        private final AtomicInteger nonQueuedTasks = new AtomicInteger();
        private volatile RejectedExecutionHandler rejectionHandler = new AbortPolicy();

        ElasticThreadPoolExecutor(final int corePoolSize, final int maximumPoolSize, final long keepAliveTime, final TimeUnit unit,
                final ElasticTaskQueue workQueue) {
            super(requireCoreWorker(corePoolSize), maximumPoolSize, keepAliveTime, unit, workQueue,
                    (task, executor) -> ((ElasticThreadPoolExecutor) executor).handleRejection(task));
            setThreadFactory(super.getThreadFactory());
        }

        private static int requireCoreWorker(final int size) {
            // The fallback must be able to restart a worker after the last idle worker timed out.
            if (size < 1) {
                throw new IllegalArgumentException("corePoolSize must be positive");
            }
            return size;
        }

        @Override
        public void setCorePoolSize(final int corePoolSize) {
            super.setCorePoolSize(requireCoreWorker(corePoolSize));
        }

        @Override
        public void setRejectedExecutionHandler(final RejectedExecutionHandler handler) {
            rejectionHandler = Objects.requireNonNull(handler);
        }

        @Override
        public RejectedExecutionHandler getRejectedExecutionHandler() {
            return rejectionHandler;
        }

        /**
         * Creates the threads with the specified factory and tells this pool when one of its workers has left it, for which
         * {@code ThreadPoolExecutor} has no callback. It obtains this wrapper from {@code getThreadFactory()} for every
         * worker, so that method can't return the original factory.
         */
        private record WorkerThreadFactory(ThreadFactory delegate, ElasticThreadPoolExecutor pool) implements ThreadFactory {
            @Override
            public Thread newThread(final Runnable worker) {
                return delegate.newThread(() -> {
                    final WorkerState state = new WorkerState(pool);
                    WORKER.set(state);
                    try {
                        worker.run();
                    } finally {
                        WORKER.remove();
                        // A caller can reuse getThreadFactory() for its own thread. A task it took
                        // directly from this queue has no matching afterExecute callback.
                        if (state.ownsTask) {
                            pool.nonQueuedTasks.decrementAndGet();
                        }
                        // The pool no longer counts this worker.
                        ((ElasticTaskQueue) pool.getQueue()).forgetRetiredWorker();
                        pool.startWorkerForQueuedTask();
                    }
                });
            }
        }

        @Override
        public void setThreadFactory(final ThreadFactory threadFactory) {
            Objects.requireNonNull(threadFactory);
            final ThreadFactory original = threadFactory instanceof final WorkerThreadFactory factory ? factory.delegate : threadFactory;
            super.setThreadFactory(new WorkerThreadFactory(original, this));
        }

        /** The factory set for this pool, without the wrapper that {@link #getThreadFactory()} returns. */
        ThreadFactory originalThreadFactory() {
            return ((WorkerThreadFactory) getThreadFactory()).delegate;
        }

        // WHY: ThreadPoolExecutor counts a worker whose keep-alive time ran out against the maximum pool size until it has
        // left, but lets it leave without a replacement while any other worker exists. A task submitted to a full pool in
        // between was queued behind the busy workers although one place was about to become free, forever if they wait for
        // that task. Called after such a task is queued and after a worker has left, so that the later of the two sees both.
        private void startWorkerForQueuedTask() {
            if (!((ElasticTaskQueue) getQueue()).needsAnotherWorker(this)) {
                return;
            }
            if (!isShutdown()) {
                execute(START_WORKER);
            } else if (!prestartCoreThread()) {
                // A pool that has been shut down still runs its queued tasks, but execute() starts no worker any more. A larger
                // core size does, at most one for each queued task. Not getPoolSize() + 1: it doesn't count a worker that is
                // still being created, so that two workers leaving at once were replaced by a single one.
                super.setCorePoolSize(getMaximumPoolSize());
            }
        }

        private void handleRejection(final Runnable task) {
            final ExecuteFrame frame = EXECUTE_FRAME.get();
            if (task == START_WORKER) {
                // Another submission took the free place, whose worker serves the queue, or the pool has been shut down.
                frame.rejected = true;
                if (!frame.queued) {
                    nonQueuedTasks.decrementAndGet();
                }
                if (isShutdown()) {
                    // Shut down since startWorkerForQueuedTask() looked: the queued task still needs its worker.
                    startWorkerForQueuedTask();
                }
                return;
            }

            // A concurrent submission can fill the last worker slot after offer() requested another
            // worker. Recover before invoking a policy that could discard, resubmit or run the task.
            if (!frame.queued && !isShutdown() && ((ElasticTaskQueue) getQueue()).forceOffer(task)) {
                if (!isShutdown() && getPoolSize() == 0) {
                    try {
                        prestartCoreThread();
                    } catch (final Throwable failure) {
                        remove(task);
                        throw failure;
                    }
                }
                // A reserved worker might not yet appear in getPoolSize(). As with an ordinary
                // offer, leave accepted work queued unless shutdown can withdraw this submission.
                if (!isShutdown() || !remove(task)) {
                    try {
                        startWorkerForQueuedTask();
                    } catch (final Throwable failure) { // No thread could be created. As above, unless the task has started.
                        if (remove(task)) {
                            throw failure;
                        }
                    }
                    return;
                }
            }

            // A returning policy has no afterExecute callback. Retire this submission before a
            // possible reentrant execute(), unless enqueue() already transferred its count.
            frame.rejected = true;
            if (!frame.queued) {
                nonQueuedTasks.decrementAndGet();
            }
            rejectionHandler.rejectedExecution(task, this);
        }

        int submittedTaskCount() {
            return ((ElasticTaskQueue) getQueue()).submittedTaskCount(this);
        }

        @Override
        public void execute(final Runnable command) {
            final ExecuteFrame parent = EXECUTE_FRAME.get();
            final ExecuteFrame frame = new ExecuteFrame(this, command);
            EXECUTE_FRAME.set(frame);
            nonQueuedTasks.incrementAndGet();
            try {
                super.execute(command);
            } catch (final Throwable t) {
                if (!frame.queued && !frame.rejected) {
                    nonQueuedTasks.decrementAndGet();
                }
                throw t;
            } finally {
                if (parent == null) {
                    EXECUTE_FRAME.remove();
                } else {
                    EXECUTE_FRAME.set(parent);
                }
            }
        }

        @Override
        public boolean remove(final Runnable task) {
            final ExecuteFrame frame = EXECUTE_FRAME.get();
            if (frame == null || frame.pool != this || frame.command != task || !frame.queued) {
                return super.remove(task);
            }

            // Shutdown rollback must remove only this submission. Equality-based removal can discard
            // an earlier, accepted future and leave the rejected one in the queue.
            final AtomicBoolean matched = new AtomicBoolean();
            final boolean removed = getQueue().removeIf(queued -> queued == task && matched.compareAndSet(false, true));
            super.remove(null); // LinkedBlockingQueue has no null elements. Recheck termination after removal.
            return removed;
        }

        @Override
        public void purge() {
            // One bulk traversal tests each queued instance directly. Counting predicate matches would
            // double-count entries that a worker claims before the queue unlinks them.
            getQueue().removeIf(task -> task instanceof final Future<?> future && future.isCancelled());
            if (isShutdown()) {
                // LinkedBlockingQueue never contains null. Let ThreadPoolExecutor recheck termination.
                super.remove(null);
            }
        }

        @Override
        protected void beforeExecute(final Thread thread, final Runnable task) {
            WORKER.get().ownsTask = true;
            super.beforeExecute(thread, task);
        }

        @Override
        protected void afterExecute(final Runnable r, final Throwable t) {
            WORKER.get().ownsTask = false;
            nonQueuedTasks.decrementAndGet();
            super.afterExecute(r, t);
        }
    }

    static class ElasticTaskQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        // A task moving from the queue to a worker must never be absent from both counts.
        // Only hold this lock for transfers and snapshots, never while waiting for work or calling pool methods
        // (other than getPoolSize() in offer).
        private final ReentrantLock handoff = new ReentrantLock();
        // Waiting workers, the most recently idle first; guarded by handoff. One shared Condition wakes its waiters in
        // arrival order, which hands every worker a task before its keep-alive time runs out as soon as tasks arrive
        // more often than (workers / keep-alive time): the workers of one burst then never retire while any traffic
        // continues. Waking the most recently idle worker lets the others time out.
        private final ArrayDeque<IdleWorker> idleWorkers = new ArrayDeque<>();
        // Workers whose keep-alive wait ran out; guarded by handoff. ThreadPoolExecutor retires such a worker without
        // looking at the queue while other workers exist, but getPoolSize() counts it until it has left the pool. A task
        // queued for it in between would wait for a busy worker to finish although the pool could still grow. Each worker
        // removes itself when it ends: an idle pool must not hold ended threads, whose context class loader a task may
        // have replaced.
        private final Set<Thread> retiringWorkers = Collections.newSetFromMap(new IdentityHashMap<>(2));
        private volatile ElasticThreadPoolExecutor pool;

        /** A worker's own wake-up; {@code parked} is {@code true} while it is in {@code idleWorkers}. */
        private static final class IdleWorker {
            private final Condition wakeUp;
            private boolean parked;

            IdleWorker(final Condition wakeUp) {
                this.wakeUp = wakeUp;
            }
        }

        private int submittedTaskCount(final ElasticThreadPoolExecutor executor) {
            handoff.lock();
            try {
                return executor.nonQueuedTasks.get() + super.size();
            } finally {
                handoff.unlock();
            }
        }

        // Called with handoff held. A worker that has been woken polls the queue before it waits again or leaves.
        private void wakeIdleWorker() {
            final IdleWorker worker = idleWorkers.pollFirst();
            if (worker != null) {
                worker.parked = false;
                worker.wakeUp.signal();
            }
        }

        void bind(final ElasticThreadPoolExecutor executor) {
            pool = executor;
        }

        private void forgetRetiredWorker() {
            handoff.lock();
            try {
                retiringWorkers.remove(Thread.currentThread());
            } finally {
                handoff.unlock();
            }
        }

        // Whether a task waits that no present worker is free to take, while the pool has room for another one.
        private boolean needsAnotherWorker(final ElasticThreadPoolExecutor executor) {
            handoff.lock();
            try {
                if (super.isEmpty()) {
                    return false;
                }
                final int poolSize = executor.getPoolSize(); // For the lock order, see offer().
                return poolSize < executor.getMaximumPoolSize() && executor.nonQueuedTasks.get() + super.size() > poolSize - retiringWorkers.size();
            } finally {
                handoff.unlock();
            }
        }

        boolean forceOffer(final Runnable task) {
            return enqueue(task);
        }

        private boolean enqueue(final Runnable task) {
            handoff.lock();
            try {
                return enqueueLocked(task);
            } finally {
                handoff.unlock();
            }
        }

        // Called with handoff held so callers can check queue/active counts and enqueue atomically.
        private boolean enqueueLocked(final Runnable task) {
            if (!super.offer(task)) {
                return false;
            }
            final var frame = ElasticThreadPoolExecutor.EXECUTE_FRAME.get();
            if (frame != null && frame.pool == pool && frame.command == task && !frame.queued && !frame.rejected) {
                frame.queued = true;
                frame.pool.nonQueuedTasks.decrementAndGet();
            }
            wakeIdleWorker();
            return true;
        }

        // Direct queue insertions bypass execute(), but must still wake waiting consumers.
        @Override
        public void put(final Runnable task) throws InterruptedException {
            super.put(task);
            signalWorker();
        }

        @Override
        public boolean offer(final Runnable task, final long timeout, final TimeUnit unit) throws InterruptedException {
            if (!super.offer(task, timeout, unit)) {
                return false;
            }
            signalWorker();
            return true;
        }

        private void signalWorker() {
            handoff.lock();
            try {
                wakeIdleWorker();
            } finally {
                handoff.unlock();
            }
        }

        // ThreadPoolExecutor acquires queued work via take or timed poll, depending on worker timeout.
        @Override
        public Runnable take() throws InterruptedException {
            return awaitTask(false, 0);
        }

        @Override
        public Runnable poll(final long timeout, final TimeUnit unit) throws InterruptedException {
            return awaitTask(true, unit.toNanos(timeout));
        }

        private Runnable awaitTask(final boolean timed, long remainingNanos) throws InterruptedException {
            handoff.lockInterruptibly();
            IdleWorker self = null;
            Runnable task = null;
            try {
                final ElasticThreadPoolExecutor executor = pool;
                final var state = ElasticThreadPoolExecutor.WORKER.get();
                final boolean worker = state != null && state.pool == executor && !state.ownsTask;
                // The pool kept this worker after all: it is the last one and work is queued, or timeouts were switched off.
                if (worker) {
                    retiringWorkers.remove(Thread.currentThread());
                }
                while ((task = super.poll()) == null) {
                    if (timed && remainingNanos <= 0) {
                        if (worker) {
                            retiringWorkers.add(Thread.currentThread());
                        }
                        return null;
                    }
                    if (self == null) {
                        self = new IdleWorker(handoff.newCondition());
                    }
                    if (!self.parked) {
                        self.parked = true;
                        idleWorkers.addFirst(self);
                    }
                    if (timed) {
                        remainingNanos = self.wakeUp.awaitNanos(remainingNanos);
                    } else {
                        self.wakeUp.await();
                    }
                }
                if (worker) {
                    state.ownsTask = true;
                    executor.nonQueuedTasks.incrementAndGet();
                }
                return task;
            } finally {
                if (self != null) {
                    if (self.parked) {
                        // Timed out, interrupted, or served a task that arrived without a wake-up for this worker.
                        self.parked = false;
                        idleWorkers.remove(self);
                    } else if (task == null && !super.isEmpty()) {
                        // Woken for a task but leaving without one: an interrupt that arrived before the wake-up is
                        // reported in its place. Pass the wake-up on, or the task would wait for the next submission.
                        wakeIdleWorker();
                    }
                }
                handoff.unlock();
            }
        }

        @Override
        public boolean offer(final Runnable task) {
            final ElasticThreadPoolExecutor executor = pool;
            if (executor == null) {
                return enqueue(task);
            }
            if (task == ElasticThreadPoolExecutor.START_WORKER) {
                // It starts a worker or is dropped. Queued, it would count as a submitted task until a busy worker is free, and
                // shutdownNow() would return it.
                return false;
            }
            final int maxPoolSize = executor.getMaximumPoolSize();
            handoff.lock();
            try {
                // The pool size is read here, after the retiring workers are counted, and not before taking handoff as other
                // pool state is: a worker that ended (and was forgotten) after an earlier reading would still be counted as
                // available. getPoolSize() takes the pool's main lock, under which the pool calls none of the methods
                // overridden here, so the two locks are only ever taken in this order.
                // A worker that has just left the pool may be subtracted twice for a moment, which only starts a worker where
                // a task could have queued.
                final int retiring = retiringWorkers.size();
                final int availablePoolSize = executor.getPoolSize() - retiring;
                if (executor.nonQueuedTasks.get() + super.size() <= availablePoolSize || availablePoolSize >= maxPoolSize) {
                    return enqueueLocked(task);
                }
                return false;
            } finally {
                handoff.unlock();
            }
        }

    }

    static ScheduledExecutorService newLockScheduler() {
        return Executors.unconfigurableScheduledExecutorService(newLockSchedulerPool(8));
    }

    static ScheduledThreadPoolExecutor newLockSchedulerPool(final int maxThreadNum) {
        final ScheduledThreadPoolExecutor pool = new LockScheduler(maxThreadNum);
        pool.setKeepAliveTime(180, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setThreadFactory(new JdbcWorkerFactory("DBLock-refresh-", "DBLock-shutdown-hook", () -> shutdown(pool, 120_000L)));
        return pool;
    }

    /**
     * ScheduledThreadPoolExecutor starts another core worker on every scheduled run until corePoolSize workers exist,
     * and periodic runs rotate among the workers, so none of them times out: a fixed core of 8 kept 8 threads alive for a
     * single DBLock. The core grows instead with the live tasks (at most one run of each executes at a time), up to
     * {@code maxThreadNum}, and shrinks again as soon as a task is released. A task is live from its submission until it
     * is done and its current run, if any, has returned: a task cancelled during a run that ignores interruption still
     * occupies its worker. The maximum pool size follows the core, because the rotation keeps excess workers from ever
     * timing out: only a worker above the maximum retires at once.
     */
    static final class LockScheduler extends ScheduledThreadPoolExecutor {
        private final int maxThreadNum;
        private final Object resizeLock = new Object();
        private int liveTasks;

        LockScheduler(final int maxThreadNum) {
            super(1);
            this.maxThreadNum = maxThreadNum;
            setRemoveOnCancelPolicy(true);
            setMaximumPoolSize(1);
        }

        // Called with resizeLock held. The maximum may never be below the core.
        private void resize(final int tasks) {
            final int wanted = Math.max(1, Math.min(maxThreadNum, tasks));
            final int core = getCorePoolSize();
            if (wanted > core && !isShutdown()) {
                // Never grow after shutdown: setCorePoolSize calls addWorker(null, true) when delayed tasks remain queued.
                setMaximumPoolSize(wanted);
                setCorePoolSize(wanted);
            } else if (wanted < core) {
                setCorePoolSize(wanted);
                setMaximumPoolSize(wanted);
            }
        }

        @Override
        public ScheduledFuture<?> schedule(final Runnable command, final long delay, final TimeUnit unit) {
            return schedule(Executors.callable(command), delay, unit);
        }

        @Override
        public <V> ScheduledFuture<V> schedule(final Callable<V> callable, final long delay, final TimeUnit unit) {
            final LockCommand<V> command = new LockCommand<>(Objects.requireNonNull(callable), null);
            return command.submit(() -> super.schedule((Callable<V>) command, delay, unit));
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(final Runnable runnable, final long initialDelay, final long period, final TimeUnit unit) {
            final LockCommand<Void> command = new LockCommand<>(null, Objects.requireNonNull(runnable));
            return command.submit(() -> super.scheduleAtFixedRate(command, initialDelay, period, unit));
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(final Runnable runnable, final long initialDelay, final long delay, final TimeUnit unit) {
            final LockCommand<Void> command = new LockCommand<>(null, Objects.requireNonNull(runnable));
            return command.submit(() -> super.scheduleWithFixedDelay(command, initialDelay, delay, unit));
        }

        // Keep the native task in the delay queue. Its heap index makes removal logarithmic. Enqueuing
        // a future wrapper instead forces the JDK to search the whole queue on each cancellation.
        @Override
        protected <V> RunnableScheduledFuture<V> decorateTask(final Runnable runnable, final RunnableScheduledFuture<V> task) {
            ((LockCommand<?>) runnable).queued = task;
            return task;
        }

        @Override
        protected <V> RunnableScheduledFuture<V> decorateTask(final Callable<V> callable, final RunnableScheduledFuture<V> task) {
            ((LockCommand<?>) callable).queued = task;
            return task;
        }

        // The command owns the callback, so a completed future need not retain it. The scheduling
        // thread holds the reservation monitor through submission, never through a JDBC call.
        private final class LockCommand<V> implements Callable<V>, Runnable {
            private final Callable<V> once;
            private final Runnable periodic;
            private final Reservation reservation = new Reservation();
            private RunnableScheduledFuture<?> queued;

            LockCommand(final Callable<V> once, final Runnable periodic) {
                this.once = once;
                this.periodic = periodic;
            }

            <T> ScheduledFuture<T> submit(final Supplier<ScheduledFuture<T>> schedule) {
                synchronized (reservation) {
                    try {
                        synchronized (resizeLock) {
                            resize(++liveTasks);
                        }
                        final ScheduledFuture<T> task = schedule.get();
                        if (task.isCancelled()) {
                            reservation.release();
                        }
                        return new LockTask<>(task, reservation);
                    } catch (final Throwable failure) {
                        // Worker startup can throw AFTER enqueue. Another worker may already have taken
                        // this task, but it cannot enter the callback until we finish rolling back.
                        try {
                            if (queued != null) {
                                queued.cancel(false);
                                if (!getRemoveOnCancelPolicy()) {
                                    remove(queued);
                                }
                            }
                        } finally {
                            reservation.release();
                        }
                        throw failure;
                    }
                }
            }

            @Override
            public V call() throws Exception {
                if (!reservation.start()) {
                    return null;
                }
                try {
                    return once.call();
                } finally {
                    reservation.finish(false);
                }
            }

            @Override
            public void run() {
                if (!reservation.start()) {
                    return;
                }
                boolean repeat = false;
                try {
                    periodic.run();
                    repeat = true;
                } finally {
                    reservation.finish(repeat);
                }
            }
        }

        // A cancelled future is done immediately. Keep its worker reserved until a callback that
        // ignores interruption actually exits. No global lock is needed on a normal periodic run.
        private final class Reservation {
            private boolean running;
            private boolean cancelled;
            private boolean released;

            synchronized boolean start() {
                if (released) {
                    return false;
                }
                running = true;
                return true;
            }

            synchronized void finish(final boolean repeat) {
                running = false;
                if (!repeat || cancelled) {
                    release();
                }
            }

            synchronized void cancel() {
                cancelled = true;
                if (!running) {
                    release();
                }
            }

            // Called with this reservation locked.
            private void release() {
                if (!released) {
                    released = true;
                    synchronized (resizeLock) {
                        liveTasks--;
                        // Shrinking is safe in SHUTDOWN state and restores pool bounds after a concurrent shutdown rollback.
                        resize(liveTasks);
                    }
                }
            }
        }

        private static final class LockTask<V> implements ScheduledFuture<V> {
            private final ScheduledFuture<V> task;
            private final Reservation reservation;

            LockTask(final ScheduledFuture<V> task, final Reservation reservation) {
                this.task = task;
                this.reservation = reservation;
            }

            @Override
            public boolean cancel(final boolean mayInterruptIfRunning) {
                final boolean cancelled = task.cancel(mayInterruptIfRunning);
                if (cancelled) {
                    reservation.cancel();
                }
                return cancelled;
            }

            @Override
            public long getDelay(final TimeUnit unit) {
                return task.getDelay(unit);
            }

            @Override
            public int compareTo(final Delayed other) {
                // Unwrapped, equal trigger times keep their submission order.
                return task.compareTo(other instanceof LockTask<?> lockTask ? lockTask.task : other);
            }

            @Override
            public boolean isCancelled() {
                return task.isCancelled();
            }

            @Override
            public boolean isDone() {
                return task.isDone();
            }

            @Override
            public V get() throws InterruptedException, ExecutionException {
                return task.get();
            }

            @Override
            public V get(final long timeout, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
                return task.get(timeout, unit);
            }

            @Override
            public String toString() {
                return task.toString();
            }
        }
    }

    @SuppressWarnings("removal")
    private static ThreadFactory isolated(final Thread.Builder.OfPlatform builder) {
        final ThreadFactory factory = builder.priority(Thread.NORM_PRIORITY).inheritInheritableThreadLocals(false).factory();
        final ClassLoader loader = JdbcWorkerFactory.class.getClassLoader();

        return runnable -> java.security.AccessController.doPrivileged((java.security.PrivilegedAction<Thread>) () -> {
            // Before JDK 24 a new thread also retained the protection domains on the caller's stack, and
            // setting its context class loader requires RuntimePermission("setContextClassLoader").
            // Limit both to this library's protection domain.
            final Thread thread = factory.newThread(runnable);
            thread.setContextClassLoader(loader);
            return thread;
        });
    }

    @Override
    public Thread newThread(final Runnable worker) {
        return workers.newThread(() -> {
            // An executor can discard an unstarted worker during shutdown.
            workerStarted();
            try {
                worker.run();
            } finally {
                workerExited();
            }
        });
    }

    private synchronized void workerStarted() {
        // Register before this worker accepts work. A discarded Thread must never retain a shutdown hook.
        if (workerCount == 0 && shutdownHook == null) {
            try {
                final Thread hook = isolated(Thread.ofPlatform().name(hookName)).newThread(shutdown);
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHook = hook;
            } catch (final IllegalStateException | SecurityException ignored) {
                // As in AsyncExecutor, the pool remains usable if hook registration is unavailable.
            }
        }
        workerCount++;
    }

    private synchronized void workerExited() {
        // A hook would otherwise retain this library's class loader even after the last idle worker left.
        if (--workerCount == 0 && shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
                shutdownHook = null;
            } catch (final IllegalStateException | SecurityException ignored) {
                // The VM is already shutting down, or it still owns this hook.
            }
        }
    }

    private static void shutdown(final ThreadPoolExecutor pool, final long timeoutMillis) {
        pool.shutdown();
        try {
            pool.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long shutdownTimeoutMillis() {
        try {
            return Math.max(0L, Long.parseLong(System.getProperty("abacus.asyncExecutor.shutdownHookTimeoutMillis", "120000").trim()));
        } catch (final NumberFormatException | SecurityException ignored) {
            return 120_000L;
        }
    }
}
