package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * When the retry interval is at least the remaining timeout, the wait that uses up the timeout must be followed by one
 * more attempt; otherwise the caller sleeps out the whole timeout and gives up without checking the target again.
 */
@Tag("integration")
class DBLockFinalAttemptTest extends TestBase {

    @Test
    void waitThatExhaustsTheTimeoutIsFollowedByOneMoreAttempt() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:dblock_final_attempt_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch firstAttemptDone = new CountDownLatch(1);
        // Each acquisition attempt closes its own connection before waiting for the next attempt.
        final DataSource observed = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    final Object result = invoke(method, database, args);
                    if (!"getConnection".equals(method.getName())) {
                        return result;
                    }
                    final Connection conn = (Connection) result;
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (p, m, a) -> {
                        final Object value = invoke(m, conn, a);
                        if ("close".equals(m.getName()) && armed.get()) {
                            firstAttemptDone.countDown();
                        }
                        return value;
                    });
                });

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try (DBLock holder = new DBLock(database, "final_attempt_locks");
             DBLock contender = new DBLock(observed, "final_attempt_locks")) {
            final String held = holder.tryLock("resource", 60_000L, 0L);
            assertNotNull(held);

            armed.set(true);
            // The retry interval exceeds the timeout: the first wait consumes the whole budget.
            final Future<String> acquired = executor.submit(() -> contender.tryLock("resource", 60_000L, 3_000L, 60_000L));

            assertTrue(firstAttemptDone.await(10, TimeUnit.SECONDS), "the first attempt must finish");
            assertTrue(holder.unlock("resource", held));

            assertNotNull(acquired.get(30, TimeUnit.SECONDS), "the target was released long before the timeout ran out");
        } finally {
            executor.shutdownNow();
        }
    }

    private static Object invoke(final java.lang.reflect.Method method, final Object target, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getTargetException();
        }
    }
}
