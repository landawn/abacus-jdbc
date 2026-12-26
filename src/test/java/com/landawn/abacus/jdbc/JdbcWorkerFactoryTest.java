package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.IOUtil;

@Tag("base-test")
class JdbcWorkerFactoryTest extends TestBase {

    // =========================================================================
    // newAsyncExecutor(), ElasticThreadPoolExecutor & ElasticTaskQueue
    // =========================================================================

    @Test
    void defaultPoolCanRetireEveryWorker() {
        final ThreadPoolExecutor pool = assertInstanceOf(ThreadPoolExecutor.class, JdbcUtil.asyncExecutor.getExecutor());
        final int expectedMaxThreads = Math.max(128, IOUtil.CPU_CORES * 16);
        assertInstanceOf(JdbcWorkerFactory.class, originalThreadFactory(pool));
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void submissionDuringQueueHandoff_startsAnotherWorkerForTheBlockedTask(final boolean timed) throws Exception {
        final CountDownLatch firstRunning = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final Field lockField = queue.getClass().getDeclaredField("handoff");
        lockField.setAccessible(true);
        final ReentrantLock handoff = (ReentrantLock) lockField.get(queue);
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(timed);
        final AtomicReference<Thread> worker = new AtomicReference<>();
        pool.setThreadFactory(task -> {
            final Thread thread = new Thread(task);
            worker.compareAndSet(null, thread);
            return thread;
        });
        final FutureTask<Future<Integer>> submit = new FutureTask<>(() -> pool.submit(() -> 42));
        final Thread submitter = new Thread(submit);
        try {
            final FutureTask<Void> first = new FutureTask<>(() -> {
                firstRunning.countDown();
                awaitSignal(release);
                return null;
            });
            queue.put(first);
            // Queue the worker first on the actual transfer lock, then the submitting thread on
            // the snapshot. Both must contend before either is allowed to proceed.
            handoff.lock();
            try {
                assertTrue(pool.prestartCoreThread());
                awaitHandoff(handoff, worker.get());
                submitter.start();
                awaitHandoff(handoff, submitter);
                assertEquals(1, queue.size());
                assertEquals(1, pool.getLargestPoolSize());
            } finally {
                handoff.unlock();
            }
            final Future<Integer> second = submit.get(5, TimeUnit.SECONDS);
            assertTrue(firstRunning.await(5, TimeUnit.SECONDS));
            assertEquals(2, pool.getLargestPoolSize(), "a task in transit still occupies the only worker");
            assertEquals(42, second.get(5, TimeUnit.SECONDS));
            assertFalse(first.isDone());
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
            submitter.join(5_000);
        }
    }

    // Both must be replaced, or two tasks that wait for each other never end.
    @Test
    void twoWorkersRetiringFromAShutDownPool_areBothReplacedForQueuedTasks() throws Exception {
        final CountDownLatch timedOut = new CountDownLatch(2);
        final CountDownLatch retire = new CountDownLatch(1);
        final AtomicInteger pauses = new AtomicInteger();
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public Runnable poll(final long timeout, final TimeUnit unit) throws InterruptedException {
                final Runnable task = super.poll(timeout, unit);
                if (task == null && pauses.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                    timedOut.countDown();
                    awaitQuietly(retire);
                }
                return task;
            }
        };
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 3, 100, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final AtomicBoolean slowThreadCreation = new AtomicBoolean();
        pool.setThreadFactory(worker -> {
            if (slowThreadCreation.get()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300)); // The second worker leaves in the meantime.
            }
            return new Thread(worker);
        });
        final CountDownLatch busyRunning = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            pool.submit(() -> {
                busyRunning.countDown();
                awaitSignal(release);
            });
            assertTrue(busyRunning.await(5, TimeUnit.SECONDS));
            pauses.set(2);
            final CountDownLatch bothStarted = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                pool.submit(() -> {
                    bothStarted.countDown();
                    awaitSignal(bothStarted);
                });
            }
            assertTrue(timedOut.await(10, TimeUnit.SECONDS), "the keep-alive time of the two workers did not run out");
            assertEquals(3, pool.getPoolSize(), "the retiring workers have not left the pool yet");

            final CountDownLatch bothRunning = new CountDownLatch(2);
            final List<Future<Boolean>> dependent = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                dependent.add(pool.submit(() -> {
                    bothRunning.countDown();
                    return bothRunning.await(5, TimeUnit.SECONDS);
                }));
            }
            pool.shutdown();
            slowThreadCreation.set(true);
            retire.countDown();
            for (final Future<Boolean> task : dependent) {
                assertTrue(task.get(10, TimeUnit.SECONDS), "it waited for the other task in vain");
            }
        } finally {
            retire.countDown();
            release.countDown();
            pool.shutdownNow();
        }
    }

    // The pool still counts a worker whose keep-alive wait has run out until that worker has left it. A task queued for
    // such a worker has nobody to run it while the remaining workers are busy. At the maximum pool size (2) another worker
    // can only be started once the retiring one has left.
    // So must it be if the pool is shut down in between, or while that worker is created: its queued tasks still run.
    @ParameterizedTest(name = "maximum = {0}, shutdown = {1}")
    @CsvSource({ "2, never", "3, never", "2, before", "2, during" })
    void submissionWhileAnIdleWorkerRetires_startsAnotherWorker(final int maximumPoolSize, final String shutdown) throws Exception {
        final CountDownLatch timedOut = new CountDownLatch(1);
        final CountDownLatch retire = new CountDownLatch(1);
        final AtomicBoolean pauseAfterTimeout = new AtomicBoolean();
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public Runnable poll(final long timeout, final TimeUnit unit) throws InterruptedException {
                final Runnable task = super.poll(timeout, unit);
                if (task == null && pauseAfterTimeout.compareAndSet(true, false)) {
                    // Like a worker preempted between its timed-out wait and leaving the pool.
                    timedOut.countDown();
                    awaitQuietly(retire);
                }
                return task;
            }
        };
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, maximumPoolSize, 200, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final AtomicInteger rejections = new AtomicInteger();
        pool.setRejectedExecutionHandler((task, executor) -> rejections.incrementAndGet());
        final AtomicBoolean shutdownWithNextThread = new AtomicBoolean();
        pool.setThreadFactory(worker -> {
            if (shutdownWithNextThread.compareAndSet(true, false)) {
                pool.shutdown();
            }
            return new Thread(worker);
        });
        final CountDownLatch busyRunning = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final Future<?> busy = pool.submit(() -> {
                busyRunning.countDown();
                awaitSignal(release);
            });
            assertTrue(busyRunning.await(5, TimeUnit.SECONDS));
            pauseAfterTimeout.set(true);
            assertEquals(42, pool.submit(() -> 42).get(5, TimeUnit.SECONDS));
            assertTrue(timedOut.await(10, TimeUnit.SECONDS), "the second worker's keep-alive time did not run out");
            assertEquals(2, pool.getPoolSize(), "the retiring worker has not left the pool yet");

            final Future<Integer> queuedForRetiringWorker = pool.submit(() -> 43);
            if ("before".equals(shutdown)) {
                pool.shutdown();
            }
            shutdownWithNextThread.set("during".equals(shutdown));
            retire.countDown();
            assertEquals(43, queuedForRetiringWorker.get(5, TimeUnit.SECONDS));
            assertFalse(busy.isDone());
            assertEquals(!"never".equals(shutdown), pool.isShutdown());

            release.countDown();
            busy.get(5, TimeUnit.SECONDS);
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
            assertEquals(0, rejections.get());
        } finally {
            retire.countDown();
            release.countDown();
            pool.shutdownNow();
        }
    }

    // The marker submitted to start a worker is no task: when the free place has been taken in the meantime, it is dropped.
    @Test
    void markerThatStartsAWorker_isNeverQueued() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 200, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        final AtomicInteger rejections = new AtomicInteger();
        pool.setRejectedExecutionHandler((task, executor) -> rejections.incrementAndGet());
        final Field markerField = JdbcWorkerFactory.ElasticThreadPoolExecutor.class.getDeclaredField("START_WORKER");
        markerField.setAccessible(true);
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            pool.execute(() -> {
                running.countDown();
                awaitSignal(release);
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));

            pool.execute((Runnable) markerField.get(null));

            assertTrue(queue.isEmpty());
            assertEquals(1, pool.submittedTaskCount());
            assertEquals(0, rejections.get());
        } finally {
            release.countDown();
            assertEquals(List.of(), pool.shutdownNow());
        }
    }

    // An ended thread keeps the context class loader a task may have given it, so an idle pool must not hold one.
    @Test
    void retiredWorkers_areNotRetainedByTheIdlePool() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 3, 50, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final Field retiringField = JdbcWorkerFactory.ElasticTaskQueue.class.getDeclaredField("retiringWorkers");
        retiringField.setAccessible(true);
        final var workers = java.util.concurrent.ConcurrentHashMap.<Thread> newKeySet();
        final CountDownLatch allRunning = new CountDownLatch(3);
        try {
            for (int i = 0; i < 3; i++) {
                pool.execute(() -> {
                    workers.add(Thread.currentThread());
                    allRunning.countDown();
                    awaitSignal(allRunning);
                });
            }
            assertTrue(allRunning.await(5, TimeUnit.SECONDS));
            assertEquals(3, workers.size());
            for (final Thread worker : workers) {
                worker.join(10_000);
                assertFalse(worker.isAlive(), "the worker did not retire");
            }

            assertEquals(0, pool.getPoolSize());
            assertEquals(java.util.Set.of(), retiringField.get(queue));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void threadFactory_isWrappedOnce() {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        final ThreadFactory factory = Thread::new;
        try {
            assertNotNull(pool.originalThreadFactory());
            pool.setThreadFactory(factory);
            assertSame(factory, pool.originalThreadFactory());
            pool.setThreadFactory(pool.getThreadFactory());
            assertSame(factory, pool.originalThreadFactory());
            assertThrows(NullPointerException.class, () -> pool.setThreadFactory(null));
            assertSame(factory, pool.originalThreadFactory());
        } finally {
            pool.shutdownNow();
        }
    }

    // Waking the longest-idle worker hands every worker of a burst a task before its keep-alive time elapses, so none of
    // them ever retires while even sequential traffic continues. The most recently idle worker must be reused instead.
    @Test
    void workersOfABurstRetireWhileSequentialTrafficContinues() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 4, 1, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final int burst = 4;
        final CountDownLatch allRunning = new CountDownLatch(burst);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final var blocked = new java.util.ArrayList<Future<?>>(burst);
            for (int i = 0; i < burst; i++) {
                blocked.add(pool.submit(() -> {
                    allRunning.countDown();
                    awaitSignal(release);
                }));
            }
            assertTrue(allRunning.await(10, TimeUnit.SECONDS));
            assertEquals(burst, pool.getPoolSize());
            release.countDown();
            for (final Future<?> task : blocked) {
                task.get(10, TimeUnit.SECONDS);
            }
            awaitIdle(pool);

            // Several keep-alive periods of sequential traffic, each task well within the keep-alive time of the previous one.
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (pool.getPoolSize() > 2 && System.nanoTime() < deadline) {
                assertEquals(1, pool.submit(() -> 1).get(10, TimeUnit.SECONDS));
                awaitIdle(pool);
                Thread.sleep(10);
            }
            assertTrue(pool.getPoolSize() <= 2, "idle workers of the burst did not retire: poolSize=" + pool.getPoolSize());
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // A worker interrupted in its wait reports the interrupt even when it was chosen for a task in the meantime, and may
    // then leave without polling (a worker above a lowered maximum pool size does). Another idle worker must get the task.
    @Test
    void wakeUpOfAnInterruptedWorker_isPassedToAnotherIdleWorker() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final Field lockField = queue.getClass().getDeclaredField("handoff");
        lockField.setAccessible(true);
        final ReentrantLock handoff = (ReentrantLock) lockField.get(queue);
        final FutureTask<Runnable> earlier = new FutureTask<>(queue::take);
        final FutureTask<Runnable> latest = new FutureTask<>(queue::take);
        final Thread earlierIdle = new Thread(earlier);
        final Thread latestIdle = new Thread(latest);
        try {
            earlierIdle.start();
            awaitWorkerState(earlierIdle, Thread.State.WAITING);
            latestIdle.start();
            awaitWorkerState(latestIdle, Thread.State.WAITING);

            final Runnable task = () -> {
            };
            handoff.lock();
            try {
                // The most recently idle worker is the next to be woken. Its interrupt arrives first, but it cannot report
                // it before the lock is released, after the task has been queued for it.
                latestIdle.interrupt();
                awaitHandoff(handoff, latestIdle);
                queue.put(task);
            } finally {
                handoff.unlock();
            }

            assertInstanceOf(InterruptedException.class, assertThrows(ExecutionException.class, () -> latest.get(5, TimeUnit.SECONDS)).getCause());
            assertSame(task, earlier.get(5, TimeUnit.SECONDS));
            assertTrue(queue.isEmpty());
        } finally {
            earlierIdle.interrupt();
            latestIdle.interrupt();
            earlierIdle.join(5_000);
            latestIdle.join(5_000);
        }
    }

    // Keep-alive times that run out between submissions exercise every wake-up, timeout and retirement path at once:
    // no task may be left without a worker.
    @Test
    void concurrentSubmissionsWithExpiringWorkers_runEveryTask() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 8, 1, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final int submitters = 4;
        final int tasksPerSubmitter = 1_500;
        final AtomicInteger executed = new AtomicInteger();
        final CountDownLatch done = new CountDownLatch(submitters * tasksPerSubmitter);
        final ExecutorService producers = Executors.newFixedThreadPool(submitters);
        try {
            final var submissions = new java.util.ArrayList<Future<?>>(submitters);
            for (int s = 0; s < submitters; s++) {
                final int seed = s;
                submissions.add(producers.submit(() -> {
                    for (int i = 0; i < tasksPerSubmitter; i++) {
                        pool.execute(() -> {
                            executed.incrementAndGet();
                            done.countDown();
                        });
                        if ((i + seed) % 64 == 0) {
                            Thread.sleep(2); // let idle workers expire while the other submitters continue
                        }
                    }
                    return null;
                }));
            }
            for (final Future<?> submission : submissions) {
                submission.get(60, TimeUnit.SECONDS);
            }
            assertTrue(done.await(60, TimeUnit.SECONDS), "tasks left without a worker: " + done.getCount());
            assertEquals(submitters * tasksPerSubmitter, executed.get());
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
            assertTrue(queue.isEmpty());
        } finally {
            producers.shutdownNow();
            pool.shutdownNow();
        }
    }

    // Submissions spaced about one keep-alive time apart meet the idle workers in every state between the end of their wait
    // and their exit. While the pool can grow, none of these tasks may wait for the workers that never become free.
    @Test
    void submissionsAtTheEndOfTheKeepAliveTime_neverWaitForABusyWorker() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 32, 1, TimeUnit.MILLISECONDS, queue);
        queue.bind(pool);
        pool.allowCoreThreadTimeOut(true);
        final int busyWorkers = 2;
        final CountDownLatch busyRunning = new CountDownLatch(busyWorkers);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < busyWorkers; i++) {
                pool.execute(() -> {
                    busyRunning.countDown();
                    awaitQuietly(release);
                });
            }
            assertTrue(busyRunning.await(10, TimeUnit.SECONDS));

            for (int i = 0; i < 150; i++) {
                assertEquals(42, pool.submit(() -> 42).get(10, TimeUnit.SECONDS));
                LockSupport.parkNanos(900_000L + i % 16 * 25_000L);
            }

            release.countDown();
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (pool.getPoolSize() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(0, pool.getPoolSize());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void elasticPoolRequiresARestartableCoreAndBalancesReturningRejectionPolicies() throws Exception {
        final var queue = queueRefusingForcedOffers();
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

    @ParameterizedTest(name = "rejection handler retries on backup pool={0}")
    @ValueSource(booleans = { false, true })
    void rejectionHandlerRequeuesTheTaskExactlyOnce(final boolean useBackup) throws Exception {
        final var queue = queueRefusingForcedOffers();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        final var backupQueue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var backup = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, backupQueue);
        backupQueue.bind(backup);
        final var destination = useBackup ? backup : pool;
        try {
            pool.setThreadFactory(worker -> null);
            pool.setRejectedExecutionHandler((task, executor) -> {
                assertEquals(0, pool.submittedTaskCount());
                assertTrue(destination.getQueue().offer(task));
            });

            final AtomicInteger calls = new AtomicInteger();
            final Future<Integer> result = pool.submit(calls::incrementAndGet);
            assertSame(result, destination.getQueue().peek());
            assertEquals(1, destination.submittedTaskCount());
            assertEquals(1, pool.submittedTaskCount() + backup.submittedTaskCount());

            destination.setThreadFactory(Thread::new);
            assertTrue(destination.prestartCoreThread());
            assertEquals(1, result.get(5, TimeUnit.SECONDS));
            awaitIdle(destination);
            assertEquals(0, pool.submittedTaskCount());
            assertEquals(0, backup.submittedTaskCount());
            assertEquals(1, calls.get());
        } finally {
            pool.shutdownNow();
            backup.shutdownNow();
        }
    }

    @Test
    void activeRejectionsBalanceDiscardResubmissionInlineAndDirectQueuePolicies() throws Exception {
        final AtomicBoolean reject = new AtomicBoolean();
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean offer(final Runnable task) {
                return !reject.getAndSet(false) && super.offer(task);
            }

            @Override
            boolean forceOffer(final Runnable task) {
                return false;
            }
        };
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger executions = new AtomicInteger();
        try {
            pool.execute(() -> {
                running.countDown();
                awaitSignal(release);
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            pool.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
            reject.set(true);
            pool.execute(executions::incrementAndGet);
            assertEquals(1, pool.submittedTaskCount());
            assertTrue(queue.isEmpty());

            // Reject only once. DiscardOldestPolicy resubmits synchronously after polling the head.
            pool.execute(() -> executions.addAndGet(100));
            pool.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
            reject.set(true);
            final Future<Integer> resubmitted = pool.submit(executions::incrementAndGet);
            assertSame(resubmitted, queue.peek());
            assertEquals(2, pool.submittedTaskCount());

            final Thread caller = Thread.currentThread();
            pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            reject.set(true);
            pool.execute(() -> {
                assertSame(caller, Thread.currentThread());
                assertEquals(2, pool.submittedTaskCount());
                pool.execute(executions::incrementAndGet);
            });
            assertEquals(3, pool.submittedTaskCount());
            assertNull(currentExecuteFrame());

            pool.setRejectedExecutionHandler((task, executor) -> assertTrue(executor.getQueue().offer(task)));
            reject.set(true);
            final Future<Integer> directlyQueued = pool.submit(executions::incrementAndGet);
            assertEquals(4, pool.submittedTaskCount());
            assertEquals(3, queue.size());
            assertNull(currentExecuteFrame());
            release.countDown();
            assertEquals(1, resubmitted.get(5, TimeUnit.SECONDS));
            assertEquals(3, directlyQueued.get(5, TimeUnit.SECONDS));
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void unboundQueue_preservesFifoOrderWithoutWorkerAccounting() throws InterruptedException {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final Runnable first = new FutureTask<>(() -> 1);
        final Runnable second = new FutureTask<>(() -> 2);
        assertTrue(queue.offer(first));
        assertTrue(queue.forceOffer(second));
        assertSame(first, queue.take());
        assertSame(second, queue.poll(0, TimeUnit.MILLISECONDS));
        assertNull(queue.poll(0, TimeUnit.MILLISECONDS));
    }

    @Test
    void directQueueInsertions_wakeWorkersWithAndWithoutCoreTimeout() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        try {
            final Thread worker = pool.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            awaitWorkerState(worker, Thread.State.WAITING);
            final FutureTask<Thread> first = new FutureTask<>(Thread::currentThread);
            queue.put(first);
            assertSame(worker, first.get(5, TimeUnit.SECONDS));

            pool.allowCoreThreadTimeOut(true);
            awaitWorkerState(worker, Thread.State.TIMED_WAITING);
            final FutureTask<Thread> second = new FutureTask<>(Thread::currentThread);
            assertTrue(queue.offer(second, 1, TimeUnit.SECONDS));
            assertSame(worker, second.get(5, TimeUnit.SECONDS));
            awaitIdle(pool);
            assertEquals(0, pool.submittedTaskCount());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedWorkerRestart_removesTheForcedTaskAndRestoresSubmissionCount() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 2, 60, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        final IllegalStateException failure = new IllegalStateException("worker creation failed");
        final AtomicInteger calls = new AtomicInteger();
        try {
            pool.setThreadFactory(worker -> {
                if (queue.isEmpty()) {
                    return null;
                }
                throw failure;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, () -> pool.execute(calls::incrementAndGet)));
            assertEquals(0, calls.get());
            assertTrue(queue.isEmpty());
            assertEquals(0, pool.submittedTaskCount());
            assertNull(currentExecuteFrame());

            pool.setThreadFactory(Thread::new);
            assertEquals(1, pool.submit((Callable<Integer>) calls::incrementAndGet).get(10, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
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

    @Test
    void forceOfferShutdownRaceWhenTaskAlreadyClaimedReturnsWithoutRejecting() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean rejectOfferOnce = new AtomicBoolean();
        final AtomicBoolean claimAndShutdown = new AtomicBoolean();
        final AtomicInteger rejections = new AtomicInteger();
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
                if (offered && claimAndShutdown.compareAndSet(true, false)) {
                    // Simulate a worker claiming the queued task before shutdown() runs.
                    assertSame(task, super.poll());
                    poolRef.get().shutdown();
                }
                return offered;
            }
        };

        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        poolRef.set(pool);
        pool.setRejectedExecutionHandler((r, e) -> rejections.incrementAndGet());

        try {
            pool.execute(() -> {
                running.countDown();
                awaitSignal(release);
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));

            rejectOfferOnce.set(true);
            claimAndShutdown.set(true);
            pool.execute(() -> {
            });
            assertEquals(0, rejections.get(), "claimed task must not be passed to the rejection handler");
            assertTrue(pool.isShutdown());

            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void removeAndEnqueueRespectActiveExecuteFrameAndDuplicateIdentityAndPlainRunnables() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean shutdownOnOffer = new AtomicBoolean();
        final AtomicBoolean doubleOfferOnNext = new AtomicBoolean();
        final AtomicReference<JdbcWorkerFactory.ElasticThreadPoolExecutor> poolRef = new AtomicReference<>();

        final JdbcWorkerFactory.ElasticTaskQueue queue = new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean offer(final Runnable task) {
                final boolean offered = super.offer(task);
                if (offered && doubleOfferOnNext.compareAndSet(true, false)) {
                    // Enqueue again while frame.queued is already true.
                    assertTrue(forceOffer(task));
                }
                if (offered && shutdownOnOffer.compareAndSet(true, false)) {
                    poolRef.get().shutdown();
                }
                return offered;
            }
        };

        final JdbcWorkerFactory.ElasticThreadPoolExecutor pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, queue);
        queue.bind(pool);
        poolRef.set(pool);

        final var otherQueue = new JdbcWorkerFactory.ElasticTaskQueue();
        final var otherPool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, otherQueue);
        otherQueue.bind(otherPool);

        try {
            pool.execute(() -> {
                running.countDown();
                awaitSignal(release);
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));

            // 1. Plain Runnable alongside a cancelled Future in purge().
            final AtomicInteger plainRan = new AtomicInteger();
            final Runnable plain = plainRan::incrementAndGet;
            pool.execute(plain);
            final Future<String> cancelled = pool.submit(() -> "cancelled");
            assertTrue(cancelled.cancel(false));
            pool.purge();
            assertEquals(1, queue.size());
            assertSame(plain, queue.peek());

            // 2. Enqueue same task while frame.queued == true (hits !frame.queued == false in enqueueLocked).
            final Runnable dupTask = () -> {
            };
            doubleOfferOnNext.set(true);
            pool.execute(dupTask);
            assertEquals(3, queue.size());
            assertTrue(pool.remove(dupTask)); // remove one of the duplicate copies

            // 3. Shutdown race when the exact same Runnable instance is already queued once:
            //    remove(task) must remove only ONE copy (matched.compareAndSet(false, true) false on 2nd copy).
            shutdownOnOffer.set(true);
            assertThrows(RejectedExecutionException.class, () -> pool.execute(dupTask));
            assertEquals(2, queue.size(), "earlier accepted copy of dupTask and plain must remain queued");

            // 4. Inside a rejection handler (with active ExecuteFrame where frame.queued == false):
            //    - otherPool.remove(task) hits frame.pool != this
            //    - pool.remove(otherTask) hits frame.command != task
            //    - pool.remove(task) hits !frame.queued
            //    - queue.forceOffer(otherTask) hits frame.command != task in enqueueLocked
            final Runnable otherTask = () -> {
            };
            final AtomicBoolean handlerChecked = new AtomicBoolean();
            pool.setRejectedExecutionHandler((task, executor) -> {
                assertFalse(otherPool.remove(task));
                assertFalse(pool.remove(otherTask));
                assertFalse(pool.remove(task));
                assertTrue(queue.forceOffer(otherTask));
                assertTrue(queue.remove(otherTask));
                handlerChecked.set(true);
            });
            pool.execute(() -> {
            });
            assertTrue(handlerChecked.get());

            release.countDown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(1, plainRan.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
            otherPool.shutdownNow();
        }
    }

    // =========================================================================
    // newLockSchedulerPool(), LockScheduler & LockTask (ScheduledFuture)
    // =========================================================================

    // ScheduledThreadPoolExecutor starts a worker for every periodic re-run until corePoolSize workers exist.
    // A single DBLock refresh task must not keep the whole refresh pool alive.
    @Test
    void singlePeriodicTaskKeepsOneWorker() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        try {
            final CountDownLatch runs = new CountDownLatch(40);
            pool.scheduleWithFixedDelay(runs::countDown, 0, 1, TimeUnit.MILLISECONDS);

            assertTrue(runs.await(30, TimeUnit.SECONDS));
            assertEquals(1, pool.getLargestPoolSize());
        } finally {
            shutdown(pool);
        }
    }

    // Tasks of different DBLock instances must still refresh concurrently, up to the pool's limit, including a task
    // scheduled while the first one is being handed to its worker.
    @Test
    void blockedPeriodicTaskDoesNotDelayAnotherOne() throws Exception {
        for (int i = 0; i < 30; i++) {
            final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
            final CountDownLatch release = new CountDownLatch(1);
            try {
                final CountDownLatch firstStarted = new CountDownLatch(1);
                final CountDownLatch secondRan = new CountDownLatch(1);
                pool.scheduleWithFixedDelay(() -> {
                    firstStarted.countDown();
                    awaitQuietly(release);
                }, 0, 1, TimeUnit.MILLISECONDS);
                if (i % 2 == 0) {
                    assertTrue(firstStarted.await(30, TimeUnit.SECONDS));
                }
                pool.scheduleWithFixedDelay(secondRan::countDown, 0, 1, TimeUnit.MILLISECONDS);

                assertTrue(firstStarted.await(30, TimeUnit.SECONDS));
                assertTrue(secondRan.await(30, TimeUnit.SECONDS), "iteration " + i);
            } finally {
                release.countDown();
                shutdown(pool);
            }
        }
    }

    @Test
    void concurrentPeriodicTasksAreCappedAtTheThreadLimit() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(3);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final AtomicInteger running = new AtomicInteger();
            final CountDownLatch threeRunning = new CountDownLatch(3);
            for (int i = 0; i < 5; i++) {
                pool.scheduleWithFixedDelay(() -> {
                    running.incrementAndGet();
                    threeRunning.countDown();
                    awaitQuietly(release);
                    running.decrementAndGet();
                }, 0, 1, TimeUnit.MILLISECONDS);
            }

            assertTrue(threeRunning.await(30, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertEquals(3, running.get());
            assertEquals(3, pool.getLargestPoolSize());
            assertEquals(3, pool.getCorePoolSize());
        } finally {
            release.countDown();
            shutdown(pool);
        }
    }

    @Test
    void workersOfABurstRetireWhileOneTaskRemains() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final CountDownLatch allRunning = new CountDownLatch(4);
            final List<ScheduledFuture<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final CountDownLatch firstRun = new CountDownLatch(1);
                tasks.add(pool.scheduleWithFixedDelay(() -> {
                    if (firstRun.getCount() > 0) {
                        firstRun.countDown();
                        allRunning.countDown();
                        awaitQuietly(release);
                    }
                }, 0, 1, TimeUnit.MILLISECONDS));
            }

            assertTrue(allRunning.await(30, TimeUnit.SECONDS));
            assertEquals(4, pool.getPoolSize());

            release.countDown();
            for (int i = 1; i < tasks.size(); i++) {
                tasks.get(i).cancel(false);
            }

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (pool.getPoolSize() > 1 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }

            assertEquals(1, pool.getPoolSize());
            assertEquals(1, pool.getCorePoolSize());

            // The pool still grows for another lock.
            final CountDownLatch secondRan = new CountDownLatch(1);
            pool.scheduleWithFixedDelay(secondRan::countDown, 0, 1, TimeUnit.MILLISECONDS);
            assertTrue(secondRan.await(30, TimeUnit.SECONDS));
            assertEquals(2, pool.getCorePoolSize());
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void cancelledTaskBlockedInItsRunKeepsItsWorkerUntilTheRunReturns() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final CountDownLatch firstStarted = new CountDownLatch(1);
            final ScheduledFuture<?> first = pool.scheduleWithFixedDelay(() -> {
                firstStarted.countDown();
                awaitUninterruptibly(release);
            }, 0, 1, TimeUnit.MILLISECONDS);
            assertTrue(firstStarted.await(30, TimeUnit.SECONDS));

            final AtomicInteger secondRuns = new AtomicInteger();
            final ScheduledFuture<?> second = pool.scheduleWithFixedDelay(secondRuns::incrementAndGet, 0, 1, TimeUnit.MILLISECONDS);
            assertTrue(awaitRuns(secondRuns, 5, 30));

            assertTrue(first.cancel(true));
            assertTrue(first.isDone());

            // The cancelled run is still blocked: the other task must keep running.
            final int runsAtCancel = secondRuns.get();
            assertTrue(awaitRuns(secondRuns, runsAtCancel + 50, 20), "runs after cancel: " + (secondRuns.get() - runsAtCancel));
            assertEquals(2, pool.getCorePoolSize());

            // Once the cancelled run returns, its worker is released.
            release.countDown();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while ((pool.getCorePoolSize() > 1 || pool.getPoolSize() > 1) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, pool.getCorePoolSize());
            assertEquals(1, pool.getPoolSize());

            final int runsAfterRelease = secondRuns.get();
            assertTrue(awaitRuns(secondRuns, runsAfterRelease + 20, 20));
            second.cancel(false);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    // A one-shot task and a periodic task that throws are done after their run; neither may keep a worker reserved.
    @Test
    void completedAndFailedTasksReleaseTheirWorkers() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        try {
            final AtomicInteger runs = new AtomicInteger();
            final ScheduledFuture<?> periodic = pool.scheduleWithFixedDelay(runs::incrementAndGet, 0, 1, TimeUnit.MILLISECONDS);
            final ScheduledFuture<?> failing = pool.scheduleWithFixedDelay(() -> {
                throw new IllegalStateException("refresh failed");
            }, 0, 1, TimeUnit.MILLISECONDS);
            final ScheduledFuture<?> oneShot = pool.schedule(() -> "done", 0, TimeUnit.MILLISECONDS);

            assertEquals("done", oneShot.get(30, TimeUnit.SECONDS));
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!failing.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(failing.isDone());

            final long shrinkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (pool.getCorePoolSize() > 1 && System.nanoTime() < shrinkDeadline) {
                Thread.sleep(10);
            }
            assertEquals(1, pool.getCorePoolSize());
            assertTrue(awaitRuns(runs, runs.get() + 20, 20));
            periodic.cancel(false);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    // Each task must release its worker exactly once, however its cancellation races with its runs.
    @Test
    void concurrentSubmissionsAndCancellationsKeepTheCountExact() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        final ExecutorService callers = Executors.newFixedThreadPool(4);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final List<Future<?>> results = new ArrayList<>();
            for (int c = 0; c < 4; c++) {
                results.add(callers.submit(() -> {
                    for (int i = 0; i < 300; i++) {
                        final ScheduledFuture<?> f = pool.scheduleWithFixedDelay(() -> {
                        }, 0, 1, TimeUnit.MILLISECONDS);
                        if (i % 3 == 0) {
                            Thread.yield();
                        }
                        f.cancel(i % 2 == 0);
                    }
                    return null;
                }));
            }
            for (final Future<?> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (pool.getCorePoolSize() > 1 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, pool.getCorePoolSize());

            // Not under-counted either: three blocked tasks still get three workers.
            final CountDownLatch threeRunning = new CountDownLatch(3);
            for (int i = 0; i < 3; i++) {
                pool.schedule(() -> {
                    threeRunning.countDown();
                    awaitUninterruptibly(release);
                }, 0, TimeUnit.MILLISECONDS);
            }
            assertTrue(threeRunning.await(30, TimeUnit.SECONDS));
            assertEquals(3, pool.getCorePoolSize());
        } finally {
            release.countDown();
            callers.shutdownNow();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    void reverseCancellationUsesNativeQueueEntriesAndRemovesEachImmediately() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        final ScheduledThreadPoolExecutor reference = new ScheduledThreadPoolExecutor(1);
        try {
            final Runnable unused = () -> {
                throw new AssertionError("not due");
            };
            final Class<?> nativeType = reference.scheduleWithFixedDelay(unused, 1, 1, TimeUnit.DAYS).getClass();
            final ScheduledFuture<?>[] tasks = new ScheduledFuture<?>[4096];
            for (int i = 0; i < tasks.length; i++) {
                tasks[i] = pool.scheduleWithFixedDelay(unused, 1, 1, TimeUnit.DAYS);
            }
            // Only the native task has the queue's heap index. Wrapping it makes this loop quadratic.
            assertSame(nativeType, pool.getQueue().element().getClass());
            for (int i = tasks.length - 1; i >= 0; i--) {
                assertTrue(tasks[i].cancel(false));
                assertEquals(i, pool.getQueue().size());
            }
            assertEquals(1, pool.getCorePoolSize());
        } finally {
            shutdown(reference);
            shutdown(pool);
        }
    }

    @Test
    void shutdownDuringWorkerCreationCancelsTheQueuedPeriodicSubmission() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        final ThreadFactory factory = pool.getThreadFactory();
        final AtomicInteger runs = new AtomicInteger();
        try {
            // A worker is requested after enqueue, while scheduleAtFixedRate still owns the reservation.
            pool.setThreadFactory(worker -> {
                pool.shutdown();
                return factory.newThread(worker);
            });
            final ScheduledFuture<?> task = pool.scheduleAtFixedRate(runs::incrementAndGet, 0, 1, TimeUnit.SECONDS);
            assertTrue(task.isCancelled());
            assertTrue(pool.getQueue().isEmpty());
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
            assertEquals(0, runs.get());
        } finally {
            shutdown(pool);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "delay", "rate", "runnable", "callable" })
    void failedWorkerStartLeavesNoTaskOrReservation(final String kind) throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(8);
        final ThreadFactory factory = pool.getThreadFactory();
        final RejectedExecutionException failure = new RejectedExecutionException("cannot start worker");
        final AtomicInteger rejectedRuns = new AtomicInteger();
        final Runnable command = rejectedRuns::incrementAndGet;
        try {
            pool.setThreadFactory(worker -> {
                throw failure;
            });
            assertSame(failure, assertThrows(RejectedExecutionException.class, () -> {
                switch (kind) {
                    case "delay" -> pool.scheduleWithFixedDelay(command, 0, 1, TimeUnit.SECONDS);
                    case "rate" -> pool.scheduleAtFixedRate(command, 0, 1, TimeUnit.SECONDS);
                    case "runnable" -> pool.schedule(command, 0, TimeUnit.SECONDS);
                    case "callable" -> pool.schedule(() -> rejectedRuns.incrementAndGet(), 0, TimeUnit.SECONDS);
                    default -> throw new AssertionError(kind);
                }
            }));
            assertTrue(pool.getQueue().isEmpty());
            pool.setThreadFactory(factory);
            final CountDownLatch accepted = new CountDownLatch(1);
            final ScheduledFuture<?> next = pool.scheduleWithFixedDelay(accepted::countDown, 0, 1, TimeUnit.SECONDS);
            assertTrue(accepted.await(30, TimeUnit.SECONDS));
            assertEquals(1, pool.getCorePoolSize());
            assertEquals(0, rejectedRuns.get());
            next.cancel(false);
        } finally {
            shutdown(pool);
        }
    }

    @Test
    void aFailedResizePreservesAnExistingReservationAndAllowsTheNextSubmission() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        final ThreadFactory factory = pool.getThreadFactory();
        final RejectedExecutionException failure = new RejectedExecutionException("second worker");
        try {
            final ScheduledFuture<?> first = pool.schedule(() -> 1, 1, TimeUnit.DAYS);
            pool.setThreadFactory(worker -> {
                throw failure;
            });
            assertSame(failure, assertThrows(RejectedExecutionException.class, () -> pool.schedule(() -> 2, 1, TimeUnit.DAYS)));
            assertEquals(1, pool.getQueue().size());
            assertEquals(1, pool.getCorePoolSize());
            assertEquals(1, pool.getMaximumPoolSize());

            pool.setThreadFactory(factory);
            final ScheduledFuture<?> next = pool.schedule(() -> 3, 1, TimeUnit.DAYS);
            assertEquals(2, pool.getCorePoolSize());
            assertTrue(first.cancel(false));
            assertEquals(1, pool.getCorePoolSize());
            assertTrue(next.cancel(false));
        } finally {
            shutdown(pool);
        }
    }

    @Test
    void postShutdownSubmissionDoesNotGrowPoolOrSpawnExtraWorker() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(4);
        try {
            final ScheduledFuture<?> existing = pool.schedule(() -> 1, 1, TimeUnit.DAYS);
            pool.shutdown();
            assertEquals(1, pool.getCorePoolSize());
            assertEquals(1, pool.getMaximumPoolSize());
            assertEquals(1, pool.getPoolSize());

            assertThrows(RejectedExecutionException.class, () -> pool.schedule(() -> 2, 1, TimeUnit.DAYS));
            assertEquals(1, pool.getCorePoolSize());
            assertEquals(1, pool.getMaximumPoolSize());
            assertEquals(1, pool.getPoolSize());
            existing.cancel(false);
        } finally {
            shutdown(pool);
        }
    }

    @Timeout(30)
    @Test
    void delayedTasksKeepNativeQueueOrderingAndCancellationState() throws InterruptedException {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        try {
            final ScheduledFuture<String> later = pool.schedule(() -> "later", 3, TimeUnit.DAYS);
            final ScheduledFuture<String> first = pool.schedule(() -> "first", 1, TimeUnit.DAYS);
            final Delayed head = (Delayed) pool.getQueue().peek();

            assertTrue(first.getDelay(TimeUnit.HOURS) > 0);
            assertTrue(first.compareTo(later) < 0);
            assertTrue(later.compareTo(first) > 0);
            assertEquals(0, first.compareTo(first));
            assertEquals(0, first.compareTo(head));
            assertEquals(head.toString(), first.toString());
            assertEquals(2, pool.getCorePoolSize());

            assertTrue(first.cancel(false));
            assertFalse(first.cancel(true));
            assertThrows(CancellationException.class, first::get);
            assertEquals(1, pool.getQueue().size());
            assertEquals(1, pool.getCorePoolSize());
            assertTrue(later.cancel(false));
            assertTrue(pool.getQueue().isEmpty());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    @Timeout(30)
    @Test
    void oneShotTasksExposeTheirResultOrOriginalFailure() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        try {
            final Object token = new Object();
            assertSame(token, pool.schedule(() -> token, 0, TimeUnit.MILLISECONDS).get());
            final IllegalStateException failure = new IllegalStateException("refresh");
            final ScheduledFuture<?> failed = pool.schedule(() -> {
                throw failure;
            }, 0, TimeUnit.MILLISECONDS);
            assertSame(failure, assertThrows(ExecutionException.class, failed::get).getCause());
            assertTrue(failed.isDone());
            assertFalse(failed.isCancelled());
            assertEquals(1, pool.getCorePoolSize());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    @Timeout(30)
    @Test
    void failedWorkerCreationRemovesTheRejectedTaskEvenWithoutAutomaticRemoval() throws InterruptedException {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        try {
            pool.setRemoveOnCancelPolicy(false);
            final RejectedExecutionException failure = new RejectedExecutionException("no worker");
            pool.setThreadFactory(worker -> {
                throw failure;
            });
            assertSame(failure, assertThrows(RejectedExecutionException.class, () -> pool.schedule(() -> "never", 1, TimeUnit.DAYS)));
            assertTrue(pool.getQueue().isEmpty());
            assertEquals(1, pool.getCorePoolSize());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    @Timeout(30)
    @Test
    void oneShotCallableSkippedWhenWorkerClaimsTaskBeforeFailedSubmissionRollbacks() throws Exception {
        final ScheduledThreadPoolExecutor pool = JdbcWorkerFactory.newLockSchedulerPool(2);
        final ThreadFactory delegate = pool.getThreadFactory();
        try {
            // Start and keep one idle worker thread alive in the pool.
            final Thread firstWorker = pool.schedule(Thread::currentThread, 0, TimeUnit.MILLISECONDS).get(10, TimeUnit.SECONDS);
            awaitWorkerState(firstWorker, Thread.State.TIMED_WAITING);

            // Hold one delayed task so the next schedule grows corePoolSize to 2.
            final ScheduledFuture<?> holder = pool.schedule(() -> "hold", 1, TimeUnit.DAYS);
            final AtomicInteger calls = new AtomicInteger();
            final AtomicInteger factoryCalls = new AtomicInteger();
            final RejectedExecutionException workerFailure = new RejectedExecutionException("second worker failed");

            pool.setThreadFactory(worker -> {
                if (factoryCalls.incrementAndGet() == 1) {
                    // First call happens inside resize(++liveTasks) -> setCorePoolSize(2) before super.schedule() enqueues
                    // our due Callable. Return null so corePoolSize stays 2 with poolSize == 1.
                    return null;
                }
                // Second call happens inside super.schedule() -> ensurePrestart() AFTER our due Callable is queued
                // while submit() still holds the reservation monitor. Wait until firstWorker claims the task and
                // blocks in reservation.start(), then fail worker creation so submit() rolls back and releases.
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (firstWorker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals(Thread.State.BLOCKED, firstWorker.getState(), "firstWorker should block in reservation.start()");
                throw workerFailure;
            });

            assertSame(workerFailure, assertThrows(RejectedExecutionException.class, () -> pool.schedule(calls::incrementAndGet, 0, TimeUnit.MILLISECONDS)));
            // Let firstWorker finish returning null from call() after reservation.start() returns false.
            awaitWorkerState(firstWorker, Thread.State.TIMED_WAITING);
            assertEquals(0, calls.get(), "rolled-back one-shot callable must not execute");
            holder.cancel(false);
            pool.setThreadFactory(delegate);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    // =========================================================================
    // Worker Isolation, Shutdown Hook & Shutdown Timeout
    // =========================================================================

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
            // A result is available just before its worker becomes idle; a task submitted in between gets a new thread.
            awaitIdle(pool);
            assertSame(worker, executor.execute((Callable<Thread>) Thread::currentThread).get(10, TimeUnit.SECONDS));
            awaitIdle(pool);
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
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void shutdownTimeout_trimsValuesClampsNegativesAndDefaultsOnMalformedInput() throws ReflectiveOperationException {
        final Method timeout = JdbcWorkerFactory.class.getDeclaredMethod("shutdownTimeoutMillis");
        timeout.setAccessible(true);
        final String key = "abacus.asyncExecutor.shutdownHookTimeoutMillis";
        final String previous = System.getProperty(key);
        try {
            System.setProperty(key, " 42 ");
            assertEquals(42L, timeout.invoke(null));
            System.setProperty(key, "-1");
            assertEquals(0L, timeout.invoke(null));
            System.setProperty(key, "invalid");
            assertEquals(120_000L, timeout.invoke(null));
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    // =========================================================================
    // Helpers & Fixtures
    // =========================================================================

    private static void awaitHandoff(final ReentrantLock handoff, final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!handoff.hasQueuedThread(thread)) {
            assertTrue(thread.isAlive() && System.nanoTime() < deadline, "thread bypassed the handoff lock");
            Thread.yield();
        }
    }

    private static void awaitSignal(final CountDownLatch signal) {
        try {
            assertTrue(signal.await(10, TimeUnit.SECONDS), "timed out awaiting worker handoff");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static JdbcWorkerFactory.ElasticTaskQueue queueRefusingForcedOffers() {
        return new JdbcWorkerFactory.ElasticTaskQueue() {
            private static final long serialVersionUID = 1L;

            @Override
            boolean forceOffer(final Runnable task) {
                return false; // A genuine rejection while the pool is still running.
            }
        };
    }

    private static void awaitWorkerState(final Thread worker, final Thread.State state) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != state) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Expected " + state + " but worker was " + worker.getState());
            }
            Thread.yield();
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
        return (Thread) field.get(originalThreadFactory(pool));
    }

    private static ThreadFactory originalThreadFactory(final ThreadPoolExecutor pool) {
        return pool instanceof final JdbcWorkerFactory.ElasticThreadPoolExecutor elastic ? elastic.originalThreadFactory() : pool.getThreadFactory();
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

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void shutdown(final ScheduledThreadPoolExecutor pool) throws InterruptedException {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertFalse(pool.isTerminating());
    }

    private static boolean awaitRuns(final AtomicInteger runs, final int expected, final long timeoutSeconds) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (runs.get() < expected) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    // Like a JDBC call that ignores interruption.
    private static void awaitUninterruptibly(final CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    latch.await(60, TimeUnit.SECONDS);
                    return;
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
