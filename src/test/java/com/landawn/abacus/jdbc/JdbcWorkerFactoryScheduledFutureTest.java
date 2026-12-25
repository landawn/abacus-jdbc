package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.landawn.abacus.TestBase;

@Timeout(30)
class JdbcWorkerFactoryScheduledFutureTest extends TestBase {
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
}
