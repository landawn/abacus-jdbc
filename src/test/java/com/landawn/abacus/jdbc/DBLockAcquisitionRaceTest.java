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

    @Test
    void tryLockDuringBlockingCloseReleasesUnregisteredRowWithoutWaitingForCloseDelete() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:close_race_" + System.nanoTime());
        final CountDownLatch closeDeleteEntered = new CountDownLatch(1);
        final CountDownLatch releaseCloseDelete = new CountDownLatch(1);
        final CountDownLatch tryLockInsertReturned = new CountDownLatch(1);
        final CountDownLatch allowTryLockToRegister = new CountDownLatch(1);
        final AtomicReference<String> blockDeleteForTarget = new AtomicReference<>("a");
        final ExecutorService pool = Executors.newFixedThreadPool(2);

        final DataSource observed = mock(DataSource.class);
        when(observed.getConnection()).thenAnswer(call -> {
            final Connection raw = database.getConnection();
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                try {
                    final Object result = method.invoke(raw, args);
                    if (method.getName().equals("prepareStatement") && args != null && args.length > 0 && args[0] instanceof final String sql
                            && sql.toUpperCase(java.util.Locale.ROOT).startsWith("DELETE FROM ACQUISITION_LOCKS WHERE TARGET = ? AND CODE = ?")) {
                        final java.sql.PreparedStatement ps = (java.sql.PreparedStatement) result;
                        final AtomicReference<String> targetRef = new AtomicReference<>();
                        return Proxy.newProxyInstance(java.sql.PreparedStatement.class.getClassLoader(), new Class<?>[] { java.sql.PreparedStatement.class },
                                (psProxy, psMethod, psArgs) -> {
                                    if (psMethod.getName().equals("setString") && psArgs != null && psArgs.length == 2
                                            && Integer.valueOf(1).equals(psArgs[0])) {
                                        targetRef.set((String) psArgs[1]);
                                    }
                                    if (psMethod.getName().equals("executeUpdate") && blockDeleteForTarget.get().equals(targetRef.get())) {
                                        closeDeleteEntered.countDown();
                                        assertTrue(releaseCloseDelete.await(10, TimeUnit.SECONDS));
                                    }
                                    try {
                                        return psMethod.invoke(ps, psArgs);
                                    } catch (final InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
                    }
                    if (method.getName().equals("prepareStatement") && args != null && args.length > 0 && args[0] instanceof final String sql
                            && sql.toUpperCase(java.util.Locale.ROOT).startsWith("INSERT INTO ACQUISITION_LOCKS")) {
                        final java.sql.PreparedStatement ps = (java.sql.PreparedStatement) result;
                        final AtomicReference<String> targetRef = new AtomicReference<>();
                        return Proxy.newProxyInstance(java.sql.PreparedStatement.class.getClassLoader(), new Class<?>[] { java.sql.PreparedStatement.class },
                                (psProxy, psMethod, psArgs) -> {
                                    if (psMethod.getName().equals("setString") && psArgs != null && psArgs.length == 2
                                            && Integer.valueOf(2).equals(psArgs[0])) {
                                        targetRef.set((String) psArgs[1]);
                                    }
                                    try {
                                        final Object res = psMethod.invoke(ps, psArgs);
                                        if (psMethod.getName().equals("executeUpdate") && "b".equals(targetRef.get())) {
                                            tryLockInsertReturned.countDown();
                                            assertTrue(allowTryLockToRegister.await(10, TimeUnit.SECONDS));
                                        }
                                        return res;
                                    } catch (final InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
                    }
                    return result;
                } catch (final InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        });

        try (Connection observer = database.getConnection()) {
            final DBLock lock = new DBLock(observed, "acquisition_locks");
            final Field scheduled = DBLock.class.getDeclaredField("scheduledFuture");
            scheduled.setAccessible(true);
            ((ScheduledFuture<?>) scheduled.get(lock)).cancel(false);

            assertNotNull(lock.tryLock("a", 0L));

            // Start tryLock("b") and pause right after its INSERT succeeds, before registration.
            final Future<String> tryLockB = pool.submit(() -> lock.tryLock("b", 0L));
            assertTrue(tryLockInsertReturned.await(10, TimeUnit.SECONDS));

            // Start close(), which marks isClosed=true and then blocks inside DELETE for "a".
            final Future<?> closing = pool.submit(lock::close);
            assertTrue(closeDeleteEntered.await(10, TimeUnit.SECONDS));

            // Resume tryLock("b"): it must NOT stall behind close()'s DELETE for "a".
            allowTryLockToRegister.countDown();
            final ExecutionException ex = assertThrows(ExecutionException.class, () -> tryLockB.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, ex.getCause());
            assertFalse(closing.isDone(), "close() must still be blocked on deleting 'a' when tryLock('b') fails");
            assertNull(JdbcUtil.prepareQuery(observer, "SELECT code FROM acquisition_locks WHERE target = 'b'").queryForString().orElse(null),
                    "tryLock('b') must delete its unregistered row immediately");

            releaseCloseDelete.countDown();
            closing.get(10, TimeUnit.SECONDS);
            assertNull(JdbcUtil.prepareQuery(observer, "SELECT code FROM acquisition_locks WHERE target = 'a'").queryForString().orElse(null));
        } finally {
            releaseCloseDelete.countDown();
            allowTryLockToRegister.countDown();
            pool.shutdownNow();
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
