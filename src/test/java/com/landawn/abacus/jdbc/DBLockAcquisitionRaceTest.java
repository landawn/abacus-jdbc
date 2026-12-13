package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

class DBLockAcquisitionRaceTest extends TestBase {

    @Test
    void aFailedContenderCannotInvalidateACommittedLease() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final Future<String> delayed = fixture.pauseAfterInsert(60_000L);
            final String committed = fixture.currentCode();
            assertNotNull(committed);
            assertNull(fixture.lock.tryLock("resource", 0L));
            fixture.resume.countDown();

            assertEquals(committed, delayed.get(10, TimeUnit.SECONDS));
            assertTrue(fixture.lock.unlock("resource", committed));
        }
    }

    @Test
    void blockedAcquisitionLeavesOtherTargetsAndCloseIndependent() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final Future<String> delayed = fixture.pauseAttempt(Pause.BEFORE_CONNECTION, 60_000L);
            assertNull(fixture.lock.tryLock("resource", 0L));
            assertNotNull(fixture.lock.tryLock("another", 0L));
            fixture.lock.close();

            assertFalse(delayed.isDone());
            fixture.resume.countDown();
            assertInstanceOf(IllegalStateException.class, assertThrows(ExecutionException.class, () -> delayed.get(10, TimeUnit.SECONDS)).getCause());
            assertNull(fixture.currentCode());
        }
    }

    @Test
    void delayedConnectionReturnCannotOverwriteAReplacementLease() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // Begin with a stale local owner. A successful acquisition must replace it.
            final String prior = fixture.lock.tryLock("resource", 0L);
            assertNotNull(prior);
            fixture.expireLease();

            final Future<String> delayed = fixture.pauseAfterInsert(60_000L);
            final String first = fixture.currentCode();
            assertNotNull(first);
            assertNotEquals(prior, first);
            fixture.expireLease();

            // A second caller reclaims the committed row while the first is returning its connection.
            final String replacement = fixture.lock.tryLock("resource", 0L);
            assertNotNull(replacement);
            assertNotEquals(first, replacement);

            fixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS), "a caller that lost its lease must not receive an obsolete code");
            assertEquals(replacement, fixture.currentCode());
            fixture.expireLease();
            fixture.lock.refreshLocks();
            assertEquals(1,
                    JdbcUtil.prepareQuery(fixture.observer, "SELECT COUNT(*) FROM acquisition_locks WHERE expiry_time > CURRENT_TIMESTAMP")
                            .queryForInt()
                            .orElse(-1));

            fixture.lock.close();
            assertNull(fixture.currentCode(), "close must release the replacement lease");
        }
    }

    @Test
    void deletingAnExpiredLeaseInvalidatesItsCodeEvenWhenTheReplacementInsertFails() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final Future<String> delayed = fixture.pauseAfterInsert(60_000L);
            fixture.expireLease();
            // The old row satisfies the constraint. The DELETE will succeed and the new INSERT will fail.
            JdbcUtil.executeUpdate(fixture.observer,
                    "ALTER TABLE acquisition_locks ADD CONSTRAINT reject_new CHECK (expiry_time < TIMESTAMP '2001-01-01 00:00:00')");

            assertNull(fixture.lock.tryLock("resource", 0L));
            assertNull(fixture.currentCode());
            fixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS), "the expired row is already gone");
        }
    }

    @Test
    void replacementReleasedBeforeFirstCallerReturnsStillInvalidatesItsCode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final Future<String> delayed = fixture.pauseAfterInsert(60_000L);
            fixture.expireLease();

            final String replacement = fixture.lock.tryLock("resource", 0L);
            assertNotNull(replacement);
            assertTrue(fixture.lock.unlock("resource", replacement));

            fixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS));
            assertNull(fixture.currentCode());
        }
    }

    @Test
    void leaseExpiredWhileReturningTheConnectionIsNotPublished() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final Future<String> delayed = fixture.pauseAfterInsert(1L);
            // The row has already been inserted with a 1 ms lease. Only a lower bound matters here.
            Thread.sleep(25L);
            fixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS));
            assertNull(fixture.currentCode());
            assertNotNull(fixture.lock.tryLock("resource", 0L));
        }
    }

    private enum Pause {
        BEFORE_CONNECTION, AFTER_INSERT
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicReference<Pause> pause = new AtomicReference<>();
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Connection observer;
        private final DBLock lock;

        private Fixture() throws Exception {
            final JdbcDataSource database = new JdbcDataSource();
            database.setURL("jdbc:h2:mem:acquisition_race_" + System.nanoTime());
            final DataSource observed = mock(DataSource.class);
            when(observed.getConnection()).thenAnswer(call -> {
                final Pause requested = pause.getAndSet(null);
                if (requested == Pause.BEFORE_CONNECTION) {
                    waitForResume();
                }
                final Connection connection = database.getConnection();
                return requested == Pause.AFTER_INSERT ? pauseOnClose(connection) : connection;
            });

            observer = database.getConnection();
            lock = new DBLock(observed, "acquisition_locks");
            // Run renewals explicitly so the scheduler cannot undo a forced expiration in the test.
            final Field scheduled = DBLock.class.getDeclaredField("scheduledFuture");
            scheduled.setAccessible(true);
            ((ScheduledFuture<?>) scheduled.get(lock)).cancel(false);
        }

        private Future<String> pauseAfterInsert(final long liveTime) throws Exception {
            return pauseAttempt(Pause.AFTER_INSERT, liveTime);
        }

        private Future<String> pauseAttempt(final Pause requested, final long liveTime) throws Exception {
            pause.set(requested);
            final Future<String> delayed = executor.submit(() -> lock.tryLock("resource", liveTime, 0L));
            assertTrue(paused.await(10, TimeUnit.SECONDS));
            return delayed;
        }

        private void waitForResume() throws InterruptedException {
            paused.countDown();
            assertTrue(resume.await(15, TimeUnit.SECONDS));
        }

        private Connection pauseOnClose(final Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                try {
                    final Object result = method.invoke(connection, args);
                    if (method.getName().equals("close")) {
                        waitForResume();
                    }
                    return result;
                } catch (final InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        private void expireLease() throws SQLException {
            assertEquals(1,
                    JdbcUtil.executeUpdate(observer, "UPDATE acquisition_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'resource'"));
        }

        private String currentCode() throws SQLException {
            return JdbcUtil.prepareQuery(observer, "SELECT code FROM acquisition_locks WHERE target = 'resource'").queryForString().orElse(null);
        }

        @Override
        public void close() throws SQLException {
            resume.countDown();
            try (observer;
                 lock;
                 executor) {
                // The connection keeps the in-memory database alive until the lock is closed.
            }
        }
    }
}
