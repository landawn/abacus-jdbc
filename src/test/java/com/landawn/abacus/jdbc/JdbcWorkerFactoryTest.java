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
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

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
            // Wait for afterExecute() and worker release before the next submission so Future.get() cannot race decrement.
            for (int i = 0; i < 16; i++) {
                assertEquals(i, pool.submit(() -> {
                    Thread.yield();
                    return 0;
                }).get(10, TimeUnit.SECONDS) + i);
                awaitIdle(pool);
            }
            assertEquals(1, pool.getLargestPoolSize(), "sequential tasks should reuse a single idle worker");

            // Concurrent blocking tasks must scale immediately beyond corePoolSize (1) up to maximumPoolSize.
            final int concurrency = 16;
            final CountDownLatch allRunning = new CountDownLatch(concurrency);
            final CountDownLatch release = new CountDownLatch(1);
            final var futures = new java.util.ArrayList<Future<Boolean>>(concurrency);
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
            awaitIdle(pool);

            // Bursts beyond maximumPoolSize must queue cleanly rather than throwing RejectedExecutionException.
            pool.setMaximumPoolSize(4);
            final CountDownLatch burstRelease = new CountDownLatch(1);
            final var burstFutures = new java.util.ArrayList<Future<Boolean>>(12);
            for (int i = 0; i < 12; i++) {
                burstFutures.add(pool.submit(() -> burstRelease.await(10, TimeUnit.SECONDS)));
            }
            burstRelease.countDown();
            for (final var f : burstFutures) {
                assertTrue(f.get(10, TimeUnit.SECONDS));
            }
            awaitIdle(pool);
            assertEquals(0, submittedTaskCount(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void elasticPoolRequiresARestartableCoreAndBalancesReturningRejectionPolicies() throws Exception {
        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            boolean forceOffer(final Runnable task) {
                return false; // A genuine rejection while the pool is still running.
            }
        };
        assertThrows(IllegalArgumentException.class, () -> new JdbcWorkerFactory.ElasticThreadPoolExecutor(0, 2, 60, TimeUnit.SECONDS, queue));
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 2, 60, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        try {
            assertThrows(IllegalArgumentException.class, () -> pool.setCorePoolSize(0));
            assertEquals(1, pool.getCorePoolSize());
            assertThrows(NullPointerException.class, () -> pool.setRejectedExecutionHandler(null));
            final AtomicInteger calls = new AtomicInteger();
            pool.setThreadFactory(task -> null);
            pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            pool.execute(calls::incrementAndGet);
            assertEquals(1, calls.get());
            assertEquals(0, pool.submittedTaskCount());
            assertTrue(queue.isEmpty());

            pool.shutdown();
            for (final RejectedExecutionHandler policy : List.of(new ThreadPoolExecutor.DiscardPolicy(), new ThreadPoolExecutor.CallerRunsPolicy(),
                    new ThreadPoolExecutor.DiscardOldestPolicy())) {
                pool.setRejectedExecutionHandler(policy);
                assertSame(policy, pool.getRejectedExecutionHandler());
                pool.execute(calls::incrementAndGet);
                assertEquals(1, calls.get());
                assertEquals(0, pool.submittedTaskCount());
                assertNull(currentExecuteFrame());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void forceOfferFallbackHandlesConcurrentRaceAtMaximumPoolSize() throws Exception {
        for (final RejectedExecutionHandler policy : List.of(new ThreadPoolExecutor.AbortPolicy(), new ThreadPoolExecutor.DiscardPolicy(),
                new ThreadPoolExecutor.CallerRunsPolicy(), new ThreadPoolExecutor.DiscardOldestPolicy())) {
            checkCapRace(policy);
        }
    }

    private static void checkCapRace(final RejectedExecutionHandler policy) throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        final CountDownLatch firstRunning = new CountDownLatch(1);
        final CountDownLatch releaseTasks = new CountDownLatch(1);
        final CountDownLatch creatingSecondWorker = new CountDownLatch(1);
        final CountDownLatch allowSecondWorker = new CountDownLatch(1);
        final AtomicInteger rejections = new AtomicInteger();

        try {
            pool.setMaximumPoolSize(2);
            pool.setRejectedExecutionHandler((r, e) -> {
                rejections.incrementAndGet();
                policy.rejectedExecution(r, e);
            });

            // Occupy the core worker so poolSize == 1 < maximumPoolSize == 2.
            final Future<Boolean> first = pool.submit(() -> {
                firstRunning.countDown();
                return releaseTasks.await(10, TimeUnit.SECONDS);
            });
            assertTrue(firstRunning.await(10, TimeUnit.SECONDS));
            assertEquals(1, pool.getPoolSize());

            // Pause 2nd worker creation after ThreadPoolExecutor increments ctl workerCount to 2
            // but before workers.add(w) updates getPoolSize(), reproducing the cap race deterministically.
            final var delegateFactory = pool.getThreadFactory();
            pool.setThreadFactory(runnable -> {
                creatingSecondWorker.countDown();
                try {
                    allowSecondWorker.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return delegateFactory.newThread(runnable);
            });

            final AtomicReference<Future<String>> secondFutureRef = new AtomicReference<>();
            final Thread submitter = new Thread(() -> secondFutureRef.set(pool.submit(() -> {
                releaseTasks.await(10, TimeUnit.SECONDS);
                return "second";
            })));
            submitter.start();

            assertTrue(creatingSecondWorker.await(10, TimeUnit.SECONDS));
            assertEquals(1, pool.getPoolSize());

            // offer() sees poolSize (1) < maxPoolSize (2) and returns false; addWorker() fails at ctl cap (2),
            // triggering ElasticTaskQueue.forceOffer() before a rejection policy can act.
            final Future<String> third = pool.submit(() -> "queued-via-forceOffer");
            assertEquals(0, rejections.get(), "recoverable cap races should not reach " + policy);
            assertEquals(1, pool.getQueue().size(), "fallback task should be queued via forceOffer");
            assertEquals(3, submittedTaskCount(pool));

            allowSecondWorker.countDown();
            submitter.join(10_000);
            assertFalse(submitter.isAlive());
            releaseTasks.countDown();

            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertEquals("second", secondFutureRef.get().get(10, TimeUnit.SECONDS));
            assertEquals("queued-via-forceOffer", third.get(10, TimeUnit.SECONDS));
            awaitIdle(pool);
            assertEquals(0, submittedTaskCount(pool));
        } finally {
            allowSecondWorker.countDown();
            releaseTasks.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void removeAndPurgeKeepSubmittedTaskCountBalancedWithoutOverSpawning() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        final CountDownLatch firstRunning = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);

        try {
            pool.setMaximumPoolSize(1);

            final Future<Boolean> blocker = pool.submit(() -> {
                firstRunning.countDown();
                return releaseFirst.await(10, TimeUnit.SECONDS);
            });
            assertTrue(firstRunning.await(10, TimeUnit.SECONDS));
            assertEquals(1, submittedTaskCount(pool));

            // Directly removing a queued Runnable decrements submittedTasks once; repeated remove is a no-op.
            final Runnable queuedTask = () -> {
            };
            pool.execute(queuedTask);
            assertEquals(1, pool.getQueue().size());
            assertEquals(2, submittedTaskCount(pool));

            assertTrue(pool.remove(queuedTask));
            assertEquals(0, pool.getQueue().size());
            assertEquals(1, submittedTaskCount(pool));
            assertFalse(pool.remove(queuedTask));
            assertEquals(1, submittedTaskCount(pool));

            // Cancelling queued Futures and calling purge() decrements submittedTasks for each removed Future.
            final Future<String> cancelled1 = pool.submit(() -> "c1");
            final Future<String> cancelled2 = pool.submit(() -> "c2");
            final Future<String> active = pool.submit(() -> "kept");
            assertEquals(3, pool.getQueue().size());
            assertEquals(4, submittedTaskCount(pool));

            assertTrue(cancelled1.cancel(false));
            assertTrue(cancelled2.cancel(false));
            pool.purge();
            assertEquals(1, pool.getQueue().size());
            assertEquals(2, submittedTaskCount(pool));

            // Calling purge() again with no remaining cancelled Futures leaves submittedTasks unchanged.
            pool.purge();
            assertEquals(2, submittedTaskCount(pool));

            // After draining, raising maxPoolSize and running sequential tasks must still reuse the single worker.
            pool.setMaximumPoolSize(8);
            releaseFirst.countDown();
            assertTrue(blocker.get(10, TimeUnit.SECONDS));
            assertEquals("kept", active.get(10, TimeUnit.SECONDS));
            awaitIdle(pool);
            assertEquals(0, submittedTaskCount(pool));

            for (int i = 0; i < 8; i++) {
                assertEquals(i, pool.submit(() -> 0).get(10, TimeUnit.SECONDS) + i);
                awaitIdle(pool);
            }
            assertEquals(1, pool.getLargestPoolSize(), "balanced submittedTaskCount must not over-spawn workers");
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    private static final class EqualFuture extends FutureTask<String> {
        EqualFuture(final String value) {
            super(() -> value);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof EqualFuture;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void purgeRemovesOnlyCancelledInstancesWhenQueuedFuturesCompareEqual() throws Exception {
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) JdbcWorkerFactory.newAsyncExecutor().getExecutor();
        final CountDownLatch release = new CountDownLatch(1);
        try {
            pool.setMaximumPoolSize(1);
            final Future<Boolean> blocker = pool.submit(() -> release.await(10, TimeUnit.SECONDS));
            final EqualFuture live = new EqualFuture("live");
            final EqualFuture cancelled = new EqualFuture("cancelled");
            pool.execute(live);
            pool.execute(cancelled);
            pool.execute(cancelled);
            assertTrue(cancelled.cancel(false));
            assertEquals(4, submittedTaskCount(pool));

            pool.purge();
            assertEquals(1, pool.getQueue().size());
            assertSame(live, pool.getQueue().peek());
            assertEquals(2, submittedTaskCount(pool));

            pool.shutdown();
            release.countDown();
            assertTrue(blocker.get(10, TimeUnit.SECONDS));
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals("live", live.get(1, TimeUnit.SECONDS));
            assertEquals(0, submittedTaskCount(pool));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void purgeVisitsLargeMixedBacklogOnce() throws Exception {
        final AtomicInteger visits = new AtomicInteger();
        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean removeIf(final Predicate<? super Runnable> filter) {
                return super.removeIf(task -> {
                    visits.incrementAndGet();
                    return filter.test(task);
                });
            }
        };
        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final Future<Boolean> blocker = pool.submit(() -> release.await(10, TimeUnit.SECONDS));
            final int count = 10_000;
            for (int i = 0; i < count; i++) {
                final Future<Integer> future = pool.submit(() -> 1);
                if (i % 2 == 0) {
                    assertTrue(future.cancel(false));
                }
            }
            pool.purge();
            assertEquals(count, visits.get(), "a single pass should inspect each entry once");
            assertEquals(count / 2, queue.size());
            assertEquals(1 + count / 2, pool.submittedTaskCount());
            pool.shutdown();
            release.countDown();
            assertTrue(blocker.get(10, TimeUnit.SECONDS));
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void purgeOfLastCancelledTaskAllowsShutdownWithoutAWorker() throws Exception {
        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        pool.setThreadFactory(task -> null); // No worker will trigger the termination check after purge.
        try {
            final Future<String> queued = pool.submit(() -> "unused");
            assertTrue(queued.cancel(false));
            pool.shutdown();
            assertFalse(pool.isTerminated());
            pool.purge();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shutdownNowDrainsQueuedTasksAndUpdatesSubmittedTaskCount() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        try {
            pool.setMaximumPoolSize(1);
            pool.execute(() -> {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));

            for (int i = 0; i < 3; i++) {
                pool.execute(() -> {
                });
            }
            assertEquals(3, pool.getQueue().size());
            assertEquals(4, submittedTaskCount(pool));

            final List<Runnable> drained = pool.shutdownNow();
            assertEquals(3, drained.size());
            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0, submittedTaskCount(pool));

            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
            assertEquals(0, submittedTaskCount(pool));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void executeNullKeepsSubmittedTaskCountBalanced() throws Exception {
        final AsyncExecutor executor = JdbcWorkerFactory.newAsyncExecutor();
        final ThreadPoolExecutor pool = (ThreadPoolExecutor) executor.getExecutor();
        try {
            assertEquals(0, submittedTaskCount(pool));
            assertThrows(NullPointerException.class, () -> pool.execute(null));
            assertEquals(0, submittedTaskCount(pool));

            assertEquals("ok", pool.submit(() -> "ok").get(10, TimeUnit.SECONDS));
            awaitIdle(pool);
            assertEquals(0, submittedTaskCount(pool));
            assertEquals(1, pool.getLargestPoolSize());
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

    @Test
    void executeShutdownRaceAfterOfferDoesNotDoubleDecrementOnRejectedExecutionException() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean shutdownOnOffer = new AtomicBoolean();
        final EqualFuture accepted = new EqualFuture("accepted");
        final EqualFuture rejected = new EqualFuture("rejected");
        final AtomicInteger rejections = new AtomicInteger();
        final AtomicReference<JdbcWorkerFactory.ElasticThreadPoolExecutor> poolRef = new AtomicReference<>();

        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean offer(final Runnable task) {
                final boolean offered = super.offer(task);
                if (offered && shutdownOnOffer.compareAndSet(true, false)) {
                    // Simulate shutdown() racing between workQueue.offer(command) and ThreadPoolExecutor's recheck/remove.
                    poolRef.get().shutdown();
                }
                return offered;
            }
        };

        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        poolRef.set(pool);
        pool.setRejectedExecutionHandler((r, e) -> {
            rejections.incrementAndGet();
            throw new RejectedExecutionException("shutdown-race");
        });

        try {
            pool.execute(() -> {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            assertEquals(1, submittedTaskCount(pool));

            pool.execute(accepted);
            shutdownOnOffer.set(true);
            assertThrows(RejectedExecutionException.class, () -> pool.execute(rejected));
            assertEquals(1, rejections.get());
            assertTrue(pool.isShutdown());
            assertEquals(1, pool.getQueue().size());
            assertSame(accepted, pool.getQueue().peek());
            assertEquals(2, submittedTaskCount(pool));
            assertNull(currentExecuteFrame());

            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0, submittedTaskCount(pool));
            assertEquals("accepted", accepted.get(1, TimeUnit.SECONDS));
            assertFalse(rejected.isDone());

            // Subsequent rejection after shutdown (where remove() is not called) still decrements cleanly to 0.
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> {
            }));
            assertEquals(0, submittedTaskCount(pool));
            assertNull(currentExecuteFrame());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void executeShutdownRaceAfterOfferDoesNotDoubleDecrementOnCustomThrowableHandler() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean shutdownOnOffer = new AtomicBoolean();
        final AtomicBoolean nestedAllowed = new AtomicBoolean(true);
        final AtomicBoolean racedTaskRan = new AtomicBoolean();
        final AtomicInteger rejections = new AtomicInteger();
        final AssertionError customRejection = new AssertionError("custom-reject-error");
        final AtomicReference<JdbcWorkerFactory.ElasticThreadPoolExecutor> poolRef = new AtomicReference<>();

        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean offer(final Runnable task) {
                final boolean offered = super.offer(task);
                if (offered && shutdownOnOffer.compareAndSet(true, false)) {
                    poolRef.get().shutdown();
                }
                return offered;
            }
        };

        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        poolRef.set(pool);
        pool.setRejectedExecutionHandler((r, e) -> {
            rejections.incrementAndGet();
            // Exercise nested execute() on the same thread to verify ExecuteFrame stack push/pop.
            if (nestedAllowed.compareAndSet(true, false)) {
                assertSame(customRejection, assertThrows(AssertionError.class, () -> e.execute(() -> {
                })));
            }
            throw customRejection;
        });

        try {
            pool.execute(() -> {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            assertEquals(1, submittedTaskCount(pool));

            shutdownOnOffer.set(true);
            assertSame(customRejection, assertThrows(AssertionError.class, () -> pool.execute(() -> racedTaskRan.set(true))));
            assertEquals(2, rejections.get());
            assertTrue(pool.isShutdown());
            assertEquals(0, pool.getQueue().size());
            assertEquals(1, submittedTaskCount(pool));
            assertNull(currentExecuteFrame());

            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0, submittedTaskCount(pool));
            assertFalse(racedTaskRan.get());

            // Non-race Throwable rejection after shutdown decrements cleanly to 0 without leaking ThreadLocal.
            assertSame(customRejection, assertThrows(AssertionError.class, () -> pool.execute(() -> {
            })));
            assertEquals(0, submittedTaskCount(pool));
            assertNull(currentExecuteFrame());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void forceOfferShutdownRaceRemovesTaskAndKeepsSubmittedTaskCountBalanced() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean rejectOfferOnce = new AtomicBoolean();
        final AtomicBoolean shutdownOnForceOffer = new AtomicBoolean();
        final EqualFuture accepted = new EqualFuture("accepted");
        final EqualFuture rejected = new EqualFuture("rejected");
        final AtomicReference<JdbcWorkerFactory.ElasticThreadPoolExecutor> poolRef = new AtomicReference<>();

        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean offer(final Runnable task) {
                if (rejectOfferOnce.compareAndSet(true, false)) {
                    return false;
                }
                return super.offer(task);
            }

            @Override
            boolean forceOffer(final Runnable task) {
                final boolean offered = super.forceOffer(task);
                if (offered && shutdownOnForceOffer.compareAndSet(true, false)) {
                    // Simulate shutdown() racing right after forceOffer() enqueues the task.
                    poolRef.get().shutdown();
                }
                return offered;
            }
        };

        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        poolRef.set(pool);

        try {
            pool.execute(() -> {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            assertEquals(1, submittedTaskCount(pool));

            pool.execute(accepted);
            rejectOfferOnce.set(true);
            shutdownOnForceOffer.set(true);
            assertThrows(RejectedExecutionException.class, () -> pool.execute(rejected));
            assertTrue(pool.isShutdown());
            assertEquals(1, pool.getQueue().size());
            assertSame(accepted, pool.getQueue().peek());
            assertEquals(2, submittedTaskCount(pool));
            assertNull(currentExecuteFrame());

            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0, submittedTaskCount(pool));
            assertEquals("accepted", accepted.get(1, TimeUnit.SECONDS));
            assertFalse(rejected.isDone());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static Object currentExecuteFrame() throws ReflectiveOperationException {
        final Field field = JdbcWorkerFactory.ElasticThreadPoolExecutor.class.getDeclaredField("EXECUTE_FRAME");
        field.setAccessible(true);
        final ThreadLocal<?> tl = (ThreadLocal<?>) field.get(null);
        final Object value = tl.get();
        if (value == null) {
            tl.remove();
        }
        return value;
    }

    private static Thread hook(final ThreadPoolExecutor pool) throws ReflectiveOperationException {
        final Field field = JdbcWorkerFactory.class.getDeclaredField("shutdownHook");
        field.setAccessible(true);
        return (Thread) field.get(pool.getThreadFactory());
    }

    private static int submittedTaskCount(final ThreadPoolExecutor pool) throws ReflectiveOperationException {
        final Method method = pool.getClass().getDeclaredMethod("submittedTaskCount");
        method.setAccessible(true);
        return (Integer) method.invoke(pool);
    }

    private static void awaitIdle(final ThreadPoolExecutor pool) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (submittedTaskCount(pool) != 0 || pool.getActiveCount() != 0) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Pool did not become idle: submittedTaskCount=" + submittedTaskCount(pool) + ", activeCount=" + pool.getActiveCount());
            }
            Thread.yield();
        }
    }
}
