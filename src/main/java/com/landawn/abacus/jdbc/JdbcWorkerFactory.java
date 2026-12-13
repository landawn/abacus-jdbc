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

import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(Math.max(64, IOUtil.CPU_CORES * 8), Math.max(128, IOUtil.CPU_CORES * 16), 180L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        final AsyncExecutor executor = new AsyncExecutor(pool);
        pool.setThreadFactory(new JdbcWorkerFactory("abacus-async-jdbc-", "abacus-async-jdbc-shutdown-hook", () -> {
            // AsyncExecutor borrows the pool. Stop both submission paths and wait for the queue once.
            executor.shutdown();
            shutdown(pool, shutdownTimeoutMillis());
        }));
        return executor;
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

        return runnable -> {
            // Before JDK 24 a new thread also retained the protection domains on the caller's stack.
            // Limit that inherited access context to this library.
            final Thread thread = java.security.AccessController.doPrivileged((java.security.PrivilegedAction<Thread>) () -> factory.newThread(runnable));
            thread.setContextClassLoader(loader);
            return thread;
        };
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
