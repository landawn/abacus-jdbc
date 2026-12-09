package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * {@link DBLock#tryLock(String, long, long, long)}: the timeout is measured as elapsed time, including slow acquisition
 * attempts, and an expired row is judged against the time its cleanup connection was obtained. Only lower bounds of
 * waits are relied on (a sleep never returns early); upper bounds are generous.
 */
class DBLockTimingTest extends TestBase {

    private static final long CONNECTION_DELAY_MILLIS = 1500L;

    /**
     * A DataSource over {@code database} whose {@code getConnection()}, called on the creating (test) thread, is counted and
     * waits {@code delayMillis} while armed; the lock's background refresh thread is neither counted nor delayed.
     */
    private static DataSource delayingDataSource(final JdbcDataSource database, final AtomicLong delayMillis, final AtomicInteger connections)
            throws Exception {
        final Thread testThread = Thread.currentThread();
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenAnswer(call -> {
            if (Thread.currentThread() == testThread) {
                connections.incrementAndGet();
                final long delay = delayMillis.get();

                if (delay > 0) {
                    Thread.sleep(delay);
                }
            }

            return database.getConnection();
        });
        return ds;
    }

    private static JdbcDataSource newDatabase(final String name) {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + name + "_" + System.nanoTime());
        return database;
    }

    private static void insertForeignLock(final Connection conn, final String table, final String target, final long expiryMillis)
            throws java.sql.SQLException {
        final Timestamp now = new Timestamp(System.currentTimeMillis());
        JdbcUtil.executeUpdate(conn,
                "INSERT INTO " + table + " (host_name, target, code, status, expiry_time, update_time, create_time) VALUES (?, ?, ?, ?, ?, ?, ?)", "other-host",
                target, "foreign-code", DBLock.LOCKED, new Timestamp(expiryMillis), now, now);
    }

    // A row that expires while the cleanup waits for its connection is removed by that cleanup: "now" is taken after the
    // connection is obtained, so the first and only attempt (timeout 0) acquires the lock.
    @Test
    void rowExpiringDuringConnectionWaitIsRemovedOnTheFirstAttempt() throws Exception {
        final JdbcDataSource database = newDatabase("expire_during_wait");
        final AtomicLong delay = new AtomicLong();
        final AtomicInteger connections = new AtomicInteger();

        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(delayingDataSource(database, delay, connections), "wait_locks")) {
            // Expires 500 ms from now, well before the 1500 ms connection wait ends (and, normally, after tryLock starts).
            insertForeignLock(keepAlive, "wait_locks", "resource", System.currentTimeMillis() + 500L);
            delay.set(CONNECTION_DELAY_MILLIS);
            connections.set(0);

            final String code = lock.tryLock("resource", 60_000L, 0L);
            delay.set(0);

            assertNotNull(code, "the row expired during the connection wait must be removed and the lock acquired");
            assertEquals(1, connections.get(), "the cleanup connection is reused for the insert, in one attempt");
            assertEquals(code,
                    JdbcUtil.prepareQuery(keepAlive, "SELECT code FROM wait_locks WHERE target = ?").setString(1, "resource").queryForString().orElse(null));
            lock.unlock("resource", code);
        }
    }

    // A live foreign lock is not removed, whatever the wait.
    @Test
    void liveRowIsNotRemovedAfterConnectionWait() throws Exception {
        final JdbcDataSource database = newDatabase("live_after_wait");
        final AtomicLong delay = new AtomicLong();
        final AtomicInteger connections = new AtomicInteger();

        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(delayingDataSource(database, delay, connections), "live_locks")) {
            insertForeignLock(keepAlive, "live_locks", "resource", System.currentTimeMillis() + 60_000L);
            delay.set(200L);

            assertNull(lock.tryLock("resource", 60_000L, 0L));
            delay.set(0);
            assertEquals("foreign-code",
                    JdbcUtil.prepareQuery(keepAlive, "SELECT code FROM live_locks WHERE target = ?").setString(1, "resource").queryForString().orElse(null));
        }
    }

    // The timeout is elapsed time: an attempt that alone takes longer than the timeout ends the loop after that attempt.
    @Test
    void slowAttemptLongerThanTimeoutIsTheOnlyAttempt() throws Exception {
        final JdbcDataSource database = newDatabase("slow_attempt");
        final AtomicLong delay = new AtomicLong();
        final AtomicInteger connections = new AtomicInteger();

        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(delayingDataSource(database, delay, connections), "slow_locks")) {
            insertForeignLock(keepAlive, "slow_locks", "resource", System.currentTimeMillis() + 60_000L);
            delay.set(400L);
            connections.set(0);

            assertNull(lock.tryLock("resource", 60_000L, 200L, 1L));
            delay.set(0);
            // One attempt: one cleanup connection, reused by the insert. Counted attempts (200 / 1 + buffer) would make hundreds.
            assertEquals(1, connections.get());
        }
    }

    // Retries continue until the timeout has elapsed: never returns before it, nor much later. WHY a 2 s timeout: the first
    // attempt must end well within it for a retry to be attempted (with 300 ms, a GC or scheduling pause failed the test).
    @Test
    void heldLockTimesOutAfterTheTimeoutHasElapsed() throws Exception {
        final JdbcDataSource database = newDatabase("held_timeout");
        final AtomicLong delay = new AtomicLong();
        final AtomicInteger connections = new AtomicInteger();

        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(delayingDataSource(database, delay, connections), "held_locks")) {
            insertForeignLock(keepAlive, "held_locks", "resource", System.currentTimeMillis() + 60_000L);
            connections.set(0);

            final long start = System.nanoTime();
            assertNull(lock.tryLock("resource", 60_000L, 2_000L, 50L));
            final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(elapsedMillis >= 2_000L, "returned before the timeout: " + elapsedMillis + " ms");
            assertTrue(elapsedMillis < 20_000L, "returned long after the timeout: " + elapsedMillis + " ms");
            assertTrue(connections.get() >= 2, "a held lock is retried: " + connections.get());
        }
    }
}
