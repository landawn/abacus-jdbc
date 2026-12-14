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

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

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

        // Queue size accounts for waiting tasks, including concurrent removals, purges and shutdownNow drains.
        // Count only pending submissions and tasks owned by a worker here.
        private final AtomicInteger nonQueuedTasks = new AtomicInteger();
        private volatile RejectedExecutionHandler rejectionHandler = new AbortPolicy();

        ElasticThreadPoolExecutor(final int corePoolSize, final int maximumPoolSize, final long keepAliveTime, final TimeUnit unit,
                final ElasticTaskQueue workQueue) {
            super(requireCoreWorker(corePoolSize), maximumPoolSize, keepAliveTime, unit, workQueue,
                    (task, executor) -> ((ElasticThreadPoolExecutor) executor).handleRejection(task));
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

        private void handleRejection(final Runnable task) {
            final ExecuteFrame frame = EXECUTE_FRAME.get();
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
        protected void afterExecute(final Runnable r, final Throwable t) {
            nonQueuedTasks.decrementAndGet();
            super.afterExecute(r, t);
        }
    }

    static class ElasticTaskQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        // A task moving from the queue to a worker must never be absent from both counts.
        // Only hold this lock for transfers and snapshots, never while waiting for work or calling pool methods.
        private final ReentrantLock handoff = new ReentrantLock();
        private final Condition workAvailable = handoff.newCondition();
        private volatile ElasticThreadPoolExecutor pool;

        private int submittedTaskCount(final ElasticThreadPoolExecutor executor) {
            handoff.lock();
            try {
                return executor.nonQueuedTasks.get() + super.size();
            } finally {
                handoff.unlock();
            }
        }

        void bind(final ElasticThreadPoolExecutor executor) {
            pool = executor;
        }

        boolean forceOffer(final Runnable task) {
            return enqueue(task);
        }

        private boolean enqueue(final Runnable task) {
            handoff.lock();
            try {
                if (!super.offer(task)) {
                    return false;
                }
                final var frame = ElasticThreadPoolExecutor.EXECUTE_FRAME.get();
                if (frame != null && frame.pool == pool && frame.command == task && !frame.queued && !frame.rejected) {
                    frame.queued = true;
                    frame.pool.nonQueuedTasks.decrementAndGet();
                }
                workAvailable.signal();
                return true;
            } finally {
                handoff.unlock();
            }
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
                workAvailable.signal();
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
            try {
                Runnable task;
                while ((task = super.poll()) == null) {
                    if (!timed) {
                        workAvailable.await();
                    } else if (remainingNanos <= 0) {
                        return null;
                    } else {
                        remainingNanos = workAvailable.awaitNanos(remainingNanos);
                    }
                }
                final ElasticThreadPoolExecutor executor = pool;
                if (executor != null) {
                    executor.nonQueuedTasks.incrementAndGet();
                }
                return task;
            } finally {
                handoff.unlock();
            }
        }

        @Override
        public boolean offer(final Runnable task) {
            final ElasticThreadPoolExecutor executor = pool;
            if (executor == null) {
                return enqueue(task);
            }
            final int currentPoolSize = executor.getPoolSize();
            if (executor.submittedTaskCount() <= currentPoolSize) {
                return enqueue(task);
            }
            if (currentPoolSize < executor.getMaximumPoolSize()) {
                return false;
            }
            return enqueue(task);
        }
    }

    static ScheduledExecutorService newLockScheduler() {
        final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(8);
        pool.setKeepAliveTime(180, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setRemoveOnCancelPolicy(true);
        pool.setThreadFactory(new JdbcWorkerFactory("DBLock-refresh-", "DBLock-shutdown-hook", () -> shutdown(pool, 120_000L)));
        return Executors.unconfigurableScheduledExecutorService(pool);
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
