package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The DBLock refresh pool grows with the open locks; after a burst of locks closes, the workers started for it must retire
 * while a remaining lock keeps refreshing (periodic runs rotate among the workers, so none of them would ever time out).
 */
class JdbcWorkerFactoryLockSchedulerShrinkTest extends TestBase {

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

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
