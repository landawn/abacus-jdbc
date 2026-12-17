package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * A cancelled DBLock refresh task is done at once, but its current run may still be blocked in a JDBC call that ignores
 * interruption. Its worker stays busy, so the refresh pool must not shrink below the other locks' tasks until that run
 * returns: otherwise another lock's refresh waits behind the blocked worker and the lock expires.
 */
class JdbcWorkerFactoryLockSchedulerCancelledRunTest extends TestBase {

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
