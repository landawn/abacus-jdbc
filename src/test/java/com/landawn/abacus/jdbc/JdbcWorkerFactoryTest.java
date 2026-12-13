package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.IOUtil;

@Tag("base-test")
class JdbcWorkerFactoryTest {
    @Test
    void discardedUnstartedWorkerDoesNotRetainShutdownHook() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        try {
            final var factory = pool.getThreadFactory();
            factory.newThread(() -> {
            });
            assertNull(hook(pool));
            final Thread started = factory.newThread(() -> {
            });
            started.start();
            started.join(10_000);
            assertFalse(started.isAlive());
            assertNull(hook(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void defaultPoolCanRetireEveryWorker() {
        final ThreadPoolExecutor pool = assertInstanceOf(ThreadPoolExecutor.class, JdbcUtil.asyncExecutor.getExecutor());
        final int expectedMaxThreads = Math.max(128, IOUtil.CPU_CORES * 16);
        assertInstanceOf(JdbcWorkerFactory.class, pool.getThreadFactory());
        assertEquals(1, pool.getCorePoolSize());
        assertEquals(expectedMaxThreads, pool.getMaximumPoolSize());
        assertTrue(pool.allowsCoreThreadTimeOut());
        assertEquals(180, pool.getKeepAliveTime(TimeUnit.SECONDS));
    }

    @Test
    void sequentialTasksReuseIdleWorkersAndConcurrentTasksScaleUp() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        try {
            // Sequential awaited traffic must reuse idle workers instead of accumulating 16 threads.
            for (int i = 0; i < 16; i++) {
                assertEquals(i, pool.submit(() -> {
                    Thread.yield();
                    return 0;
                }).get(10, TimeUnit.SECONDS) + i);
            }
            assertTrue(pool.getLargestPoolSize() <= 2, "sequential tasks should reuse idle workers, but largestPoolSize was " + pool.getLargestPoolSize());

            // Concurrent blocking tasks must scale immediately beyond corePoolSize (1) up to maximumPoolSize.
            final int concurrency = 16;
            final CountDownLatch allRunning = new CountDownLatch(concurrency);
            final CountDownLatch release = new CountDownLatch(1);
            final var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    allRunning.countDown();
                    return release.await(10, TimeUnit.SECONDS);
                }));
            }
            assertTrue(allRunning.await(10, TimeUnit.SECONDS), "pool must scale up to run all 16 blocking tasks concurrently");
            assertTrue(pool.getLargestPoolSize() >= concurrency, "expected largestPoolSize >= 16, got " + pool.getLargestPoolSize());
            release.countDown();
            for (final var f : futures) {
                assertTrue(f.get(10, TimeUnit.SECONDS));
            }

            // Bursts beyond maximumPoolSize must queue cleanly rather than throwing RejectedExecutionException.
            pool.setMaximumPoolSize(4);
            final CountDownLatch burstRelease = new CountDownLatch(1);
            final var burstFutures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>(12);
            for (int i = 0; i < 12; i++) {
                burstFutures.add(pool.submit(() -> burstRelease.await(10, TimeUnit.SECONDS)));
            }
            burstRelease.countDown();
            for (final var f : burstFutures) {
                assertTrue(f.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void workerAndHookDoNotInheritRequestState() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        pool.setCorePoolSize(1);

        final Thread caller = Thread.currentThread();
        final ClassLoader original = caller.getContextClassLoader();
        final AtomicInteger copies = new AtomicInteger();
        final InheritableThreadLocal<String> request = new InheritableThreadLocal<>() {
            @Override
            protected String childValue(final String parentValue) {
                copies.incrementAndGet();
                return parentValue;
            }
        };

        try {
            assertNull(hook(pool));
            final Thread worker;
            try {
                request.set("first request");
                caller.setContextClassLoader(new ClassLoader(original) {
                });
                worker = pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            } finally {
                caller.setContextClassLoader(original);
                request.remove();
            }

            assertEquals(0, copies.get(), "neither the worker nor the hook should copy a request's inheritable locals");
            assertTrue(worker.isDaemon());
            assertEquals(Thread.NORM_PRIORITY, worker.getPriority());
            assertSame(JdbcUtil.class.getClassLoader(), worker.getContextClassLoader());
            assertSame(JdbcUtil.class.getClassLoader(), hook(pool).getContextClassLoader());
            assertSame(worker, executor.execute((Callable<Thread>) Thread::currentThread).get(10, TimeUnit.SECONDS));
            assertNull(executor.execute((Callable<String>) request::get).get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void interruptedShutdownStopsSubmissionsAndPreservesTheInterrupt() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final var pending = pool.submit(() -> {
                running.countDown();
                return release.await(10, TimeUnit.SECONDS);
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            final Thread shutdown = hook(pool);
            try {
                Thread.currentThread().interrupt();
                shutdown.run();
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertTrue(pool.isShutdown());
            assertFalse(pending.isDone());
            assertThrows(IllegalStateException.class, executor::getExecutor);
            release.countDown();
            assertTrue(pending.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void lastIdleWorkerReleasesTheHookAndLaterWorkCanRestartThePool() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        try {
            final Thread first = pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            final Thread originalHook = hook(pool);
            pool.setKeepAliveTime(1, TimeUnit.MILLISECONDS);
            first.join(10_000);
            assertFalse(first.isAlive());
            assertNull(hook(pool));

            pool.setKeepAliveTime(180, TimeUnit.SECONDS);
            final Thread second = pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
            assertNotSame(first, second);
            final Thread nextHook = hook(pool);
            assertNotSame(originalHook, nextHook);
            // Simulate the hook only for this private pool. Both direct DAO submissions and async
            // wrapper submissions must stop, even though AsyncExecutor borrows its executor.
            nextHook.run();
            second.join(10_000);
            assertFalse(second.isAlive());
            assertTrue(pool.isTerminated());
            assertThrows(IllegalStateException.class, executor::getExecutor);
            assertNull(hook(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    private static Thread hook(final ThreadPoolExecutor pool) throws ReflectiveOperationException {
        final Field field = JdbcWorkerFactory.class.getDeclaredField("shutdownHook");
        field.setAccessible(true);
        return (Thread) field.get(pool.getThreadFactory());
    }
}
