package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
class DBLockPerformanceTest {
    @Test
    void acquisitionAndContentionUseOneConnectionPerAttempt() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            final String code = fixture.lock.tryLock("new-resource", 60_000L, 0L);
            assertNotNull(code);
            assertEquals(1, fixture.connections.get());
            assertEquals(2, fixture.prepares.get());
            assertEquals(2, fixture.updates.get());
            assertEquals(1, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(21, fixture.rowCount(), "The insertion must already be committed on another connection");

            fixture.resetCounts();
            assertNull(fixture.lock.tryLock("new-resource", 60_000L, 0L));
            assertEquals(1, fixture.connections.get());
            assertEquals(2, fixture.prepares.get());
            assertEquals(2, fixture.updates.get());
            assertEquals(1, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(21, fixture.rowCount());
            assertTrue(fixture.lock.unlock("new-resource", code), "A failed contending attempt must preserve the original ownership");
        }
    }

    @Test
    void cleanupFailureDiscardsConnectionBeforeIndependentInsertion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            assertNotNull(fixture.lock.tryLock("cleanup-failure", 60_000L, 0L));
            assertEquals(2, fixture.connections.get(), "The INSERT must obtain a fresh connection after cleanup fails");
            assertEquals(2, fixture.prepares.get());
            assertEquals(2, fixture.updates.get());
            assertEquals(2, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(21, fixture.rowCount());
        }
    }

    @Test
    void cleanupConnectionFailureStillAllowsIndependentInsertion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextConnection.set(true);
            assertNotNull(fixture.lock.tryLock("cleanup-connection-failure", 60_000L, 0L));
            assertEquals(2, fixture.connections.get());
            assertEquals(1, fixture.prepares.get());
            assertEquals(1, fixture.updates.get());
            assertEquals(1, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(21, fixture.rowCount());
        }
    }

    @Test
    void acquisitionClosesConnectionWhenCleanupRaisesError() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextStatementClose.set(true);
            assertThrows(AssertionError.class, () -> fixture.lock.tryLock("cleanup-error", 60_000L, 0L));
            assertEquals(1, fixture.connections.get());
            assertEquals(1, fixture.updates.get(), "An Error must propagate without attempting the INSERT");
            assertEquals(1, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(20, fixture.rowCount());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "clearParameters", "close" })
    void insertCleanupErrorReleasesTheCommittedRowBeforePropagating(final String method) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.failInsertCleanup = method;
            final AssertionError failure = assertThrows(AssertionError.class, () -> fixture.lock.tryLock("unpublished", 60_000L, 0L));
            assertEquals("injected INSERT " + method, failure.getMessage());
            assertEquals(0, fixture.activeConnections.get());
            assertEquals(20, fixture.rowCount(), "The caller received no code, so it cannot release the committed row");
            assertNotNull(fixture.lock.tryLock("unpublished", 60_000L, 0L));
        }
    }

    @Test
    void closingDuringTheAcquisitionMessageCannotDeliverAReleasedCode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final AtomicInteger callbacks = new AtomicInteger();
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, fixture.lock::close,
                    () -> assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("closed", 60_000L, 0L)));
            assertEquals(1, callbacks.get());
            assertEquals(0, fixture.rowCount());
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aReplacementDuringTheAcquisitionMessageKeepsOnlyItsOwnCode(final boolean loggingFails) throws Exception {
        try (Fixture fixture = new Fixture(0, System::currentTimeMillis)) {
            final AtomicReference<String> replacement = new AtomicReference<>();
            final AtomicInteger callbacks = new AtomicInteger();
            final Runnable replace = () -> {
                if (callbacks.get() == 1) {
                    try {
                        JdbcUtil.executeUpdate(fixture.observer,
                                "UPDATE maintenance_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'replaced'");
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                    replacement.set(fixture.lock.tryLock("replaced", 60_000L, 0L));
                }
            };
            if (loggingFails) {
                final AssertionError diagnostic = new AssertionError("logging failed after replacement");
                FailingLogAppender.withLoggerThrowingErrorOn(DBLock.class, "Acquired DB lock", callbacks, () -> {
                    if (callbacks.get() != 1) {
                        return null;
                    }
                    replace.run();
                    return diagnostic;
                }, () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> fixture.lock.tryLock("replaced", 60_000L, 0L))));
            } else {
                FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, replace,
                        () -> assertNull(fixture.lock.tryLock("replaced", 60_000L, 0L)));
            }
            assertNotNull(replacement.get());
            // A DELETE guarded by the old code would preserve the row even if local renewal was lost.
            fixture.resetCounts();
            fixture.lock.refreshLocks();
            assertEquals(1, fixture.updates.get());
            assertTrue(fixture.lock.unlock("replaced", replacement.get()));
            assertEquals(0, fixture.rowCount());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(longs = { 10_000L, 90_000L })
    void aSlowAcquisitionMessageCannotHandOutALeaseReclaimedByAnotherInstance(final long liveTime) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (Fixture fixture = new Fixture(20, now::get);
             DBLock other = new DBLock(fixture.database, "maintenance_locks", now::get)) {
            final AtomicReference<String> replacement = new AtomicReference<>();
            final AtomicInteger callbacks = new AtomicInteger();
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, () -> {
                if (callbacks.get() == 1) {
                    // A different instance can reclaim the row without updating the first instance's local pool.
                    now.addAndGet(Math.min(liveTime, 60_000L) + 1L);
                    replacement.set(other.tryLock("slow-log", 60_000L, 0L));
                }
            }, () -> assertNull(fixture.lock.tryLock("slow-log", liveTime, 0L)));
            assertNotNull(replacement.get());
            assertTrue(other.unlock("slow-log", replacement.get()));
            fixture.resetCounts();
            fixture.lock.refreshLocks();
            assertEquals(20, fixture.updates.get(), "Only the original fixture rows should remain registered");
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "false, 2000, true", "false, 2001, false", "true, 4000, true", "true, 10000, true", "true, 10001, false" })
    void handoffUsesTheExpiryBoundaryOfTheLastConfirmedWrite(final boolean renew, final long remainingDelay, final boolean current) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (Fixture fixture = new Fixture(20, now::get)) {
            final AtomicReference<String> code = new AtomicReference<>();
            final AtomicInteger callbacks = new AtomicInteger();
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, () -> {
                now.addAndGet(8_000L);
                if (renew) {
                    fixture.lock.refreshLocks();
                }
                now.addAndGet(remainingDelay);
            }, () -> code.set(fixture.lock.tryLock("slow-log", 10_000L, 0L)));
            assertEquals(1, callbacks.get());
            if (current) {
                assertNotNull(code.get());
                assertTrue(fixture.lock.unlock("slow-log", code.get()));
            } else {
                assertNull(code.get());
            }
            assertEquals(20, fixture.rowCount());
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    @Test
    @Tag("integration")
    void aRetryCannotReuseTheCodeOfAnExpiredHandoff() throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (Fixture fixture = new Fixture(20, now::get)) {
            final AtomicReference<String> first = new AtomicReference<>();
            final AtomicReference<String> delivered = new AtomicReference<>();
            final AtomicInteger callbacks = new AtomicInteger();
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, () -> {
                if (callbacks.get() == 1) {
                    try {
                        first.set(JdbcUtil.prepareQuery(fixture.observer, "SELECT code FROM maintenance_locks WHERE target = 'retry'").queryForString().get());
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                    now.addAndGet(10_001L);
                }
            }, () -> delivered.set(fixture.lock.tryLock("retry", 10_000L, 10_000L)));
            assertEquals(2, callbacks.get());
            assertNotNull(first.get());
            assertNotNull(delivered.get());
            assertNotEquals(first.get(), delivered.get());
            assertFalse(fixture.lock.unlock("retry", first.get()));
            assertTrue(fixture.lock.unlock("retry", delivered.get()));
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "true, 4000", "false, 4000", "false, 0" })
    void aRefreshCleanupErrorCannotHideTheCommittedUpdateCountAtHandoff(final boolean rowExists, final long delay) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (Fixture fixture = new Fixture(0, now::get)) {
            final AtomicReference<String> code = new AtomicReference<>();
            final AtomicInteger callbacks = new AtomicInteger();
            fixture.failRefreshClear = true;
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, () -> {
                now.addAndGet(8_000L);
                if (!rowExists) {
                    try {
                        JdbcUtil.executeUpdate(fixture.observer, "DELETE FROM maintenance_locks WHERE target = 'handoff'");
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                }
                fixture.lock.refreshLocks();
                // A missing row invalidates even an unexpired lease. A confirmed renewal outlasts the initial expiry.
                now.addAndGet(delay);
            }, () -> code.set(fixture.lock.tryLock("handoff", 10_000L, 0L)));

            assertEquals(1, callbacks.get());
            assertFalse(fixture.failRefreshClear, "The driver must fail after the UPDATE returns");
            assertEquals(0, fixture.activeConnections.get());
            if (rowExists) {
                assertNotNull(code.get());
                assertTrue(fixture.lock.unlock("handoff", code.get()));
            } else {
                assertNull(code.get());
            }
            assertEquals(0, fixture.rowCount());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void deleteCleanupErrorRetiresOnlyAnActuallyRemovedLease(final boolean expired) throws Exception {
        try (Fixture fixture = new Fixture()) {
            if (expired) {
                JdbcUtil.executeUpdate(fixture.observer,
                        "UPDATE maintenance_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'resource-0'");
            }
            fixture.failDeleteClear = true;
            final AssertionError failure = assertThrows(AssertionError.class, () -> fixture.lock.tryLock("resource-0", 60_000L, 0L));
            assertEquals("injected DELETE clearParameters", failure.getMessage());
            assertEquals(0, fixture.activeConnections.get());
            final int held = expired ? 19 : 20;
            assertEquals(held, fixture.rowCount());
            fixture.resetCounts();
            fixture.lock.refreshLocks();
            assertEquals(held, fixture.updates.get(), "Only rows that survived the committed DELETE should be renewed");
        }
    }

    @Test
    void insertCleanupErrorDoesNotReleaseAReplacementLease() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            final AtomicReference<String> replacement = new AtomicReference<>();
            fixture.failInsertCleanup = "close";
            fixture.beforeInsertCleanupFailure = () -> {
                // Reclaim the committed row while the original caller is still closing its INSERT.
                assertEquals(1, JdbcUtil.executeUpdate(fixture.observer,
                        "UPDATE maintenance_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'reclaimed'"));
                replacement.set(fixture.lock.tryLock("reclaimed", 60_000L, 0L));
            };

            final AssertionError failure = assertThrows(AssertionError.class, () -> fixture.lock.tryLock("reclaimed", 60_000L, 0L));
            assertEquals("injected INSERT close", failure.getMessage());
            assertNotNull(replacement.get());
            assertEquals(5, fixture.updates.get(), "Both attempts clean up and insert, then the original caller tries to release its own code");
            assertEquals(0, fixture.activeConnections.get());
            assertTrue(fixture.lock.unlock("reclaimed", replacement.get()), "The compensating DELETE must preserve the newer lease");
            assertEquals(20, fixture.rowCount());
        }
    }

    @Test
    void acquisitionReleasesConnectionBeforeRetrySleepAndPreservesInterruption() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.connectionClosed = new CountDownLatch(1);
            final AtomicReference<String> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean interrupted = new AtomicBoolean();
            final Thread contender = new Thread(() -> {
                try {
                    result.set(fixture.lock.tryLock("resource-0", 60_000L, 30_000L, 30_000L));
                    interrupted.set(Thread.currentThread().isInterrupted());
                } catch (final Throwable e) {
                    failure.set(e);
                }
            }, "dblock-retry-resource-release");
            contender.start();

            try {
                assertTrue(fixture.connectionClosed.await(5, TimeUnit.SECONDS), "The first failed attempt must release its connection");
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (contender.isAlive() && contender.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }

                assertEquals(Thread.State.TIMED_WAITING, contender.getState(), "The contender should be sleeping between attempts");
                assertEquals(1, fixture.connections.get());
                assertEquals(1, fixture.connectionCloses.get());
                assertEquals(0, fixture.activeConnections.get(), "Retry sleep must not retain a connection");
            } finally {
                contender.interrupt();
                contender.join(5_000L);
            }

            assertFalse(contender.isAlive());
            assertNull(failure.get());
            assertNull(result.get());
            assertTrue(interrupted.get(), "Cancellation must preserve the interrupt flag");
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    @Test
    void acquisitionStillReclaimsEitherExpiredOrStaleRows() throws Exception {
        try (Fixture fixture = new Fixture()) {
            final String expiredCode = fixture.lock.tryLock("expired-resource", 60_000L, 0L);
            final String staleCode = fixture.lock.tryLock("stale-resource", 60_000L, 0L);
            assertNotNull(expiredCode);
            assertNotNull(staleCode);
            JdbcUtil.executeUpdate(fixture.observer,
                    "UPDATE maintenance_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'expired-resource'");
            JdbcUtil.executeUpdate(fixture.observer,
                    "UPDATE maintenance_locks SET update_time = TIMESTAMP '2000-01-01 00:00:00' WHERE target = 'stale-resource'");

            fixture.resetCounts();
            final String renewedExpiredCode = fixture.lock.tryLock("expired-resource", 60_000L, 0L);
            final String renewedStaleCode = fixture.lock.tryLock("stale-resource", 60_000L, 0L);
            assertNotNull(renewedExpiredCode);
            assertNotNull(renewedStaleCode);
            assertEquals(2, fixture.connections.get());
            assertEquals(2, fixture.connectionCloses.get());
            assertEquals(0, fixture.activeConnections.get());
            assertFalse(fixture.lock.unlock("expired-resource", expiredCode));
            assertFalse(fixture.lock.unlock("stale-resource", staleCode));
            assertTrue(fixture.lock.unlock("expired-resource", renewedExpiredCode));
            assertTrue(fixture.lock.unlock("stale-resource", renewedStaleCode));
        }
    }

    @Test
    void refreshAndCloseReuseOneConnectionAndStatement() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.lock.refreshLocks();
            assertEquals(1, fixture.connections.get());
            assertEquals(1, fixture.prepares.get());
            assertEquals(20, fixture.updates.get());
            assertEquals(20, fixture.rowCount());

            fixture.resetCounts();
            fixture.lock.close();
            assertEquals(1, fixture.connections.get());
            assertEquals(1, fixture.prepares.get());
            assertEquals(20, fixture.updates.get());
            assertEquals(0, fixture.rowCount());
            fixture.lock.close();
            assertEquals(1, fixture.connections.get());
        }
    }

    @Test
    void refreshFailureReopensResourcesAndContinuesLaterLocks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            JdbcUtil.executeUpdate(fixture.observer, "UPDATE maintenance_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00'");
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.lock.refreshLocks();
            assertEquals(2, fixture.connections.get());
            assertEquals(2, fixture.prepares.get());
            assertEquals(20, fixture.updates.get());
            assertEquals(19,
                    JdbcUtil.prepareQuery(fixture.observer, "SELECT COUNT(*) FROM maintenance_locks WHERE expiry_time > CURRENT_TIMESTAMP")
                            .queryForInt()
                            .orElse(-1));

            // The failed entry remains locally owned and can be renewed on the next cycle.
            fixture.lock.refreshLocks();
            assertEquals(20,
                    JdbcUtil.prepareQuery(fixture.observer, "SELECT COUNT(*) FROM maintenance_locks WHERE expiry_time > CURRENT_TIMESTAMP")
                            .queryForInt()
                            .orElse(-1));
        }
    }

    @Test
    void closeFailureStillAttemptsEveryLaterLock() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.lock.close();
            assertEquals(2, fixture.connections.get());
            assertEquals(2, fixture.prepares.get());
            assertEquals(20, fixture.updates.get());
            assertEquals(1, fixture.rowCount());
        }
    }

    @Test
    void unavailableConnectionDoesNotRetryForEveryHeldLockInOneRefresh() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextConnection.set(true);
            fixture.lock.refreshLocks();
            assertEquals(1, fixture.connections.get());
            assertEquals(0, fixture.prepares.get());
            assertEquals(0, fixture.updates.get());
            assertEquals(20, fixture.rowCount());
        }
    }

    @Test
    void unavailableConnectionDoesNotRetryForEveryHeldLockInClose() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextConnection.set(true);
            fixture.lock.close();
            assertEquals(1, fixture.connections.get());
            assertEquals(0, fixture.prepares.get());
            assertEquals(0, fixture.updates.get());
            // The rows that were not released stay until their leases expire.
            assertEquals(20, fixture.rowCount());
        }
    }

    @Test
    void closeErrorTakesPrecedenceOverAnUpdateException() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.failNextStatementClose.set(true);
            final AssertionError error = assertThrows(AssertionError.class, fixture.lock::close);
            assertEquals("injected statement close error", error.getMessage());
            assertEquals("injected maintenance failure", error.getSuppressed()[0].getMessage());
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    @Test
    void statementCleanupErrorStillClosesConnectionAndPreservesExecutionFailure() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.failNextStatementClose.set(true);
            fixture.lock.refreshLocks();
            assertEquals(20, fixture.updates.get());
            assertEquals(2, fixture.connections.get());
            assertEquals(2, fixture.connectionCloses.get());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicInteger prepares = new AtomicInteger();
        private final AtomicInteger updates = new AtomicInteger();
        private final AtomicInteger connectionCloses = new AtomicInteger();
        private final AtomicInteger activeConnections = new AtomicInteger();
        private final AtomicBoolean failNextUpdate = new AtomicBoolean();
        private final AtomicBoolean failNextConnection = new AtomicBoolean();
        private final AtomicBoolean failNextStatementClose = new AtomicBoolean();
        private String failInsertCleanup;
        private boolean failDeleteClear;
        private boolean failRefreshClear;
        private Executable beforeInsertCleanupFailure;
        private final JdbcDataSource database = new JdbcDataSource();
        private final Connection observer;
        private final DBLock lock;
        private volatile CountDownLatch connectionClosed;

        private Fixture() throws Exception {
            this(20, System::currentTimeMillis);
        }

        private Fixture(final int initialLocks, final LongSupplier leaseTimeMillis) throws Exception {
            database.setURL("jdbc:h2:mem:lock_maintenance_" + System.nanoTime());
            observer = database.getConnection();
            final DataSource observed = mock(DataSource.class);
            when(observed.getConnection()).thenAnswer(call -> {
                connections.incrementAndGet();
                if (failNextConnection.compareAndSet(true, false)) {
                    throw new SQLException("injected acquisition failure");
                }
                final Connection connection = database.getConnection();
                activeConnections.incrementAndGet();
                final AtomicBoolean closed = new AtomicBoolean();
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                    try {
                        if (method.getName().equals("close")) {
                            connectionCloses.incrementAndGet();
                            try {
                                return method.invoke(connection, args);
                            } finally {
                                if (closed.compareAndSet(false, true)) {
                                    activeConnections.decrementAndGet();
                                }
                                final CountDownLatch signal = connectionClosed;
                                if (signal != null) {
                                    signal.countDown();
                                }
                            }
                        }
                        final Object result = method.invoke(connection, args);
                        if (method.getName().equals("prepareStatement")) {
                            prepares.incrementAndGet();
                            final PreparedStatement statement = (PreparedStatement) result;
                            return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                                    (statementProxy, statementMethod, statementArgs) -> {
                                        try {
                                            if (statementMethod.getName().equals("executeUpdate")) {
                                                updates.incrementAndGet();
                                                if (failNextUpdate.compareAndSet(true, false)) {
                                                    throw new SQLException("injected maintenance failure");
                                                }
                                            }
                                            final Object value = statementMethod.invoke(statement, statementArgs);
                                            if (failDeleteClear && statementMethod.getName().equals("clearParameters")
                                                    && ((String) args[0]).startsWith("DELETE")) {
                                                failDeleteClear = false;
                                                throw new AssertionError("injected DELETE clearParameters");
                                            }
                                            if (failRefreshClear && statementMethod.getName().equals("clearParameters")
                                                    && ((String) args[0]).startsWith("UPDATE")) {
                                                failRefreshClear = false;
                                                throw new AssertionError("injected UPDATE clearParameters");
                                            }
                                            if (statementMethod.getName().equals(failInsertCleanup) && ((String) args[0]).startsWith("INSERT")) {
                                                failInsertCleanup = null;
                                                if (beforeInsertCleanupFailure != null) {
                                                    beforeInsertCleanupFailure.execute();
                                                }
                                                throw new AssertionError("injected INSERT " + statementMethod.getName());
                                            }
                                            if (statementMethod.getName().equals("close") && failNextStatementClose.compareAndSet(true, false)) {
                                                throw new AssertionError("injected statement close error");
                                            }
                                            return value;
                                        } catch (final InvocationTargetException failure) {
                                            throw failure.getCause();
                                        }
                                    });
                        }
                        return result;
                    } catch (final InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            });
            lock = new DBLock(observed, "maintenance_locks", leaseTimeMillis);
            final Field scheduled = DBLock.class.getDeclaredField("scheduledFuture");
            scheduled.setAccessible(true);
            ((ScheduledFuture<?>) scheduled.get(lock)).cancel(false);
            for (int i = 0; i < initialLocks; i++) {
                assertNotNull(lock.tryLock("resource-" + i, 60_000L, 0L));
            }
        }

        private void resetCounts() {
            connections.set(0);
            prepares.set(0);
            updates.set(0);
            connectionCloses.set(0);
        }

        private int rowCount() throws SQLException {
            return JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM maintenance_locks").queryForInt().orElse(-1);
        }

        @Override
        public void close() throws SQLException {
            try {
                lock.close();
            } finally {
                observer.close();
            }
        }
    }
}
