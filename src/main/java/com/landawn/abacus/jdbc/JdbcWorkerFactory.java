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

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final class ElasticThreadPoolExecutor extends ThreadPoolExecutor {
        private final AtomicInteger submittedTasks = new AtomicInteger();

        ElasticThreadPoolExecutor(final int corePoolSize, final int maximumPoolSize, final long keepAliveTime, final TimeUnit unit,
                final ElasticTaskQueue workQueue) {
            super(corePoolSize, maximumPoolSize, keepAliveTime, unit, workQueue);
        }

        int submittedTaskCount() {
            return submittedTasks.get();
        }

        @Override
        public void execute(final Runnable command) {
            submittedTasks.incrementAndGet();
            try {
                super.execute(command);
            } catch (final RejectedExecutionException ex) {
                if (isShutdown()) {
                    submittedTasks.decrementAndGet();
                    throw ex;
                }
                // Concurrent submissions may race past ElasticTaskQueue.offer() just as maximumPoolSize is reached.
                // Enqueue unconditionally so bursts above maximumPoolSize wait in the queue instead of rejecting.
                final ElasticTaskQueue queue = (ElasticTaskQueue) getQueue();
                if (!queue.forceOffer(command)) {
                    submittedTasks.decrementAndGet();
                    throw ex;
                }
                if (isShutdown() && remove(command)) {
                    submittedTasks.decrementAndGet();
                    throw ex;
                }
                if (getPoolSize() == 0) {
                    prestartCoreThread();
                }
            } catch (final Throwable t) {
                submittedTasks.decrementAndGet();
                throw t;
            }
        }

        @Override
        protected void afterExecute(final Runnable r, final Throwable t) {
            submittedTasks.decrementAndGet();
            super.afterExecute(r, t);
        }

        @Override
        public List<Runnable> shutdownNow() {
            final List<Runnable> drained = super.shutdownNow();
            if (!drained.isEmpty()) {
                submittedTasks.addAndGet(-drained.size());
            }
            return drained;
        }
    }

    private static final class ElasticTaskQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        private volatile ElasticThreadPoolExecutor pool;

        void bind(final ElasticThreadPoolExecutor executor) {
            pool = executor;
        }

        boolean forceOffer(final Runnable task) {
            return super.offer(task);
        }

        @Override
        public boolean offer(final Runnable task) {
            final ElasticThreadPoolExecutor executor = pool;
            if (executor == null) {
                return super.offer(task);
            }
            final int currentPoolSize = executor.getPoolSize();
            if (executor.submittedTaskCount() <= currentPoolSize) {
                return super.offer(task);
            }
            if (currentPoolSize < executor.getMaximumPoolSize()) {
                return false;
            }
            return super.offer(task);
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
