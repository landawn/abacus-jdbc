package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class JdbcWorkerFactoryLockSchedulerTest extends TestBase {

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
}
