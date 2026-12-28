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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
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
import org.h2.util.DateTimeUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Throwables;

@Tag("integration")
@Tag("2025")
class DBLockIntegrationTest extends TestBase {

    // =========================================================================
    // Connection & Transaction Independence
    // =========================================================================

    @Test
    public void testLockLifecycleIsIndependentOfAmbientTransaction() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:independent_lock_" + System.nanoTime());

        try (Connection observer = ds.getConnection();
             DBLock lock = new DBLock(ds, "independent_locks")) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE business_data(id INT)");
            final String code;

            try (SqlTransaction transaction = JdbcUtil.beginTransaction(ds)) {
                JdbcUtil.executeUpdate(ds, "INSERT INTO business_data VALUES (1)");
                code = lock.tryLock("resource", 60_000, 0);
                assertNotNull(code);
                assertEquals(1, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM independent_locks").queryForInt().orElse(-1));
                assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM business_data").queryForInt().orElse(-1));
            }

            assertEquals(1, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM independent_locks").queryForInt().orElse(-1));
            assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM business_data").queryForInt().orElse(-1));

            try (SqlTransaction transaction = JdbcUtil.beginTransaction(ds)) {
                assertTrue(lock.unlock("resource", code));
                assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM independent_locks").queryForInt().orElse(-1));
            }

            assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM independent_locks").queryForInt().orElse(-1));
            assertNotNull(lock.tryLock("close-resource", 60_000, 0));

            try (SqlTransaction transaction = JdbcUtil.beginTransaction(ds)) {
                lock.close();
                assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM independent_locks").queryForInt().orElse(-1));
            }
        }
    }

    @Test
    public void testLockConnectionsEnableAutoCommitAndRefreshIndependently() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:manual_lock_" + System.nanoTime());
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenAnswer(invocation -> {
            final Connection conn = database.getConnection();
            conn.setAutoCommit(false);
            return conn;
        });

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(ds, "manual_locks")) {
            ((ScheduledFuture<?>) field(lock, "scheduledFuture")).cancel(false);
            final String code = lock.tryLock("resource", 60_000, 0);
            assertNotNull(code);
            assertEquals(1, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM manual_locks").queryForInt().orElse(-1));

            JdbcUtil.executeUpdate(observer, "UPDATE manual_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00'");
            try (SqlTransaction transaction = JdbcUtil.beginTransaction(ds)) {
                lock.refreshLocks();
                assertEquals(1,
                        JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM manual_locks WHERE expiry_time > CURRENT_TIMESTAMP").queryForInt().orElse(-1));
            }

            assertTrue(lock.unlock("resource", code));
            assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM manual_locks").queryForInt().orElse(-1));
        }
    }

    // =========================================================================
    // RefreshTask & refreshLocks()
    // =========================================================================

    @Test
    void renewalStartsAfterWaitingForAConnection() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:renewal_after_wait_" + System.nanoTime());
        final DataSource observed = mock(DataSource.class);
        final AtomicLong availableAt = new AtomicLong();
        when(observed.getConnection()).thenAnswer(call -> {
            Thread.sleep(40L);
            availableAt.set(System.currentTimeMillis());
            return database.getConnection();
        });

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(observed, "refresh_locks")) {
            ((ScheduledFuture<?>) field(lock, "scheduledFuture")).cancel(false);
            assertNotNull(lock.tryLock("resource", 60_000L, 0L));
            lock.refreshLocks();

            try (Statement stmt = observer.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT update_time, expiry_time FROM refresh_locks")) {
                assertTrue(rows.next());
                final long refreshedAt = rows.getTimestamp(1).getTime();
                assertTrue(refreshedAt >= availableAt.get(), "Waiting for a connection must not shorten the renewed lease");
                assertEquals(refreshedAt + 60_000L, rows.getTimestamp(2).getTime());
            }
        }
    }

    @Test
    void refreshTask_liveDatabase_renewsLeaseAndEvictsMissingRows() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:scheduled_lock_" + System.nanoTime());
        final CountDownLatch refreshed = new CountDownLatch(1);
        final DataSource observed = mock(DataSource.class);
        when(observed.getConnection()).thenAnswer(call -> observeRefreshes(database.getConnection(), refreshed));

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(observed, "refresh_locks")) {
            assertNotNull(lock.tryLock("resource", 60_000L, 0L));
            JdbcUtil.executeUpdate(observer, "UPDATE refresh_locks SET expiry_time = TIMESTAMP '2000-01-01 00:00:00'");

            assertTrue(refreshed.await(5, TimeUnit.SECONDS), "The scheduled task must refresh the lock");
            assertEquals(1,
                    JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM refresh_locks WHERE expiry_time > CURRENT_TIMESTAMP").queryForInt().orElse(-1));

            // Observe the scheduler once, then exercise eviction without racing another scheduled refresh.
            ((ScheduledFuture<?>) field(lock, "scheduledFuture")).cancel(false);
            JdbcUtil.executeUpdate(observer, "DELETE FROM refresh_locks WHERE target = ?", "resource");
            lock.refreshLocks();
            assertTrue(((Map<?, ?>) field(lock, "targetCodePool")).isEmpty());
        }
    }

    @Test
    void refreshTask_survivesAnErrorAndRenewsOnALaterCycle() throws Exception {
        final JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:error_refresh_lock_" + System.nanoTime());
        final AtomicInteger refreshAttempts = new AtomicInteger();
        final CountDownLatch refreshedAfterError = new CountDownLatch(1);
        final DataSource failingOnce = mock(DataSource.class);
        when(failingOnce.getConnection()).thenAnswer(call -> failFirstRefresh(database.getConnection(), refreshAttempts, refreshedAfterError));

        // The open connection keeps the in-memory database alive between the lock's short-lived connections.
        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(failingOnce, "error_refresh_locks")) {
            assertNotNull(lock.tryLock("resource", 60_000L, 0L));

            // The first scheduled refresh throws an Error; before it was contained, it cancelled every later run.
            assertTrue(refreshedAfterError.await(10, TimeUnit.SECONDS), "A refresh cycle after the Error must still renew the lock");
            assertFalse(((ScheduledFuture<?>) field(lock, "scheduledFuture")).isDone());
            assertEquals(1, ((Map<?, ?>) field(lock, "targetCodePool")).size());
        }
    }

    @Test
    void refreshAndCloseReuseOneConnectionAndStatement() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
    void unavailableConnectionDoesNotRetryForEveryHeldLockInOneRefresh() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
    void statementCleanupErrorStillClosesConnectionAndPreservesExecutionFailure() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.failNextStatementClose.set(true);
            fixture.lock.refreshLocks();
            assertEquals(20, fixture.updates.get());
            assertEquals(2, fixture.connections.get());
            assertEquals(2, fixture.connectionCloses.get());
        }
    }

    // =========================================================================
    // tryLock() Contention, Resource Reuse, Handoff & Cleanup
    // =========================================================================

    @Test
    void acquisitionAndContentionUseOneConnectionPerAttempt() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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

    @ParameterizedTest
    @ValueSource(strings = { "clearParameters", "close" })
    void insertCleanupErrorReleasesTheCommittedRowBeforePropagating(final String method) throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
            final AtomicInteger callbacks = new AtomicInteger();
            FailingLogAppender.withAppender(DBLock.class, "Acquired DB lock", callbacks, fixture.lock::close,
                    () -> assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("closed", 60_000L, 0L)));
            assertEquals(1, callbacks.get());
            assertEquals(0, fixture.rowCount());
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aReplacementDuringTheAcquisitionMessageKeepsOnlyItsOwnCode(final boolean loggingFails) throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture(0, System::currentTimeMillis)) {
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

    @ParameterizedTest
    @ValueSource(longs = { 10_000L, 90_000L })
    void aSlowAcquisitionMessageCannotHandOutALeaseReclaimedByAnotherInstance(final long liveTime) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (MaintenanceFixture fixture = new MaintenanceFixture(20, now::get);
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

    @ParameterizedTest
    @CsvSource({ "false, 2000, true", "false, 2001, false", "true, 4000, true", "true, 10000, true", "true, 10001, false" })
    void handoffUsesTheExpiryBoundaryOfTheLastConfirmedWrite(final boolean renew, final long remainingDelay, final boolean current) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (MaintenanceFixture fixture = new MaintenanceFixture(20, now::get)) {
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
    void aRetryCannotReuseTheCodeOfAnExpiredHandoff() throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (MaintenanceFixture fixture = new MaintenanceFixture(20, now::get)) {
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

    @ParameterizedTest
    @CsvSource({ "true, 4000", "false, 4000", "false, 0" })
    void aRefreshCleanupErrorCannotHideTheCommittedUpdateCountAtHandoff(final boolean rowExists, final long delay) throws Exception {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        try (MaintenanceFixture fixture = new MaintenanceFixture(0, now::get)) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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

    // The date/time columns hold the wall clock of the JVM's time zone, which repeats an hour when daylight saving time ends.
    // America/New_York went back from 02:00 to 01:00 at 2024-11-03T06:00:00Z.
    private static final long CLOCK_SET_BACK_AT = Instant.parse("2024-11-03T06:00:00Z").toEpochMilli();

    @ParameterizedTest
    @CsvSource({ "-120, , -119, tryLock", // the lease ends after the change, at a lower wall-clock time than now
            "-150, -100, -50, tryLock", // the same after a renewal
            "-30, 1, 2, tryLock", // refreshed after the change, at a lower wall-clock time than one minute ago
            "-30, 0, 59, tryLock", //
            "-30, 1, 2, newInstance" })
    void aRenewedLeaseIsNotReclaimedWhenDaylightSavingTimeEnds(final long acquired, final Long refreshed, final long contended, final String contender)
            throws Exception {
        inNewYork((database, now) -> {
            try (DBLock holder = unscheduledLock(database, now)) {
                now.set(CLOCK_SET_BACK_AT + acquired * 1000L);
                final String code = holder.tryLock("resource", 180_000L, 0L);
                assertNotNull(code);

                if (refreshed != null) {
                    now.set(CLOCK_SET_BACK_AT + refreshed * 1000L);
                    holder.refreshLocks();
                }

                now.set(CLOCK_SET_BACK_AT + contended * 1000L);
                try (DBLock other = unscheduledLock(database, now)) { // also removes stale rows of this host
                    if (contender.equals("tryLock")) {
                        assertNull(other.tryLock("resource", 60_000L, 0L));
                    }
                }

                assertTrue(holder.unlock("resource", code), "The live lease was reclaimed");
            }
        });
    }

    @ParameterizedTest
    @CsvSource({ "-7200, 10, 11", // before the repeated hour, an expired lease can be reclaimed at once
            "-1800, 180, 61", // within its first pass, once it has not been refreshed for a minute
            "-1800, 10, 61", //
            "600, 10, 11", // within its second pass, and afterwards, at once
            "7200, 10, 11", //
            "7200, 180, 61" })
    void anAbandonedLeaseIsStillReclaimedAroundTheEndOfDaylightSavingTime(final long acquired, final long liveSeconds, final long elapsedSeconds)
            throws Exception {
        inNewYork((database, now) -> {
            now.set(CLOCK_SET_BACK_AT + acquired * 1000L);
            try (DBLock abandoned = unscheduledLock(database, now);
                 DBLock other = unscheduledLock(database, now)) {
                assertNotNull(abandoned.tryLock("resource", liveSeconds * 1000L, 0L));
                assertNull(other.tryLock("resource", 60_000L, 0L));

                now.addAndGet(elapsedSeconds * 1000L);
                assertNotNull(other.tryLock("resource", 60_000L, 0L));
            }
        });
    }

    // The holder's clock is two seconds ahead, or it refreshed the row after the contender had read the clock.
    @Test
    void aLeaseRefreshedJustAfterTheClockWasSetBackIsNotReclaimedByAContenderStillBeforeIt() throws Exception {
        inNewYork((database, holderNow) -> {
            final AtomicLong contenderNow = new AtomicLong(CLOCK_SET_BACK_AT - 1000L);
            holderNow.set(CLOCK_SET_BACK_AT - 30_000L);
            try (DBLock holder = unscheduledLock(database, holderNow)) {
                final String code = holder.tryLock("resource", 180_000L, 0L);
                assertNotNull(code);
                holderNow.set(CLOCK_SET_BACK_AT + 1000L);
                holder.refreshLocks();

                try (DBLock other = unscheduledLock(database, contenderNow)) {
                    assertNull(other.tryLock("resource", 60_000L, 0L));
                }
                assertTrue(holder.unlock("resource", code), "The live lease was reclaimed");
            }
        });
    }

    // Such a zone has no java.time rules to look up. Creating a DBLock failed, and expired rows were never removed.
    @Test
    void anExpiredLeaseIsReclaimedInACustomDefaultTimeZone() throws Exception {
        inTimeZone(new SimpleTimeZone(0, "Plant-1"), "UTC", (database, now) -> {
            try (DBLock abandoned = unscheduledLock(database, now);
                 DBLock other = unscheduledLock(database, now)) {
                assertNotNull(abandoned.tryLock("resource", 10_000L, 0L));
                assertNull(other.tryLock("resource", 60_000L, 0L));

                now.addAndGet(11_000L);
                assertNotNull(other.tryLock("resource", 60_000L, 0L));
            }
        });
    }

    private static void inNewYork(final Throwables.BiConsumer<JdbcDataSource, AtomicLong, Exception> test) throws Exception {
        inTimeZone(TimeZone.getTimeZone("America/New_York"), "America/New_York", test);
    }

    private static void inTimeZone(final TimeZone zone, final String sessionZone, final Throwables.BiConsumer<JdbcDataSource, AtomicLong, Exception> test)
            throws Exception {
        final TimeZone original = TimeZone.getDefault();
        TimeZone.setDefault(zone);
        try {
            final JdbcDataSource database = new JdbcDataSource();
            // H2 caches the JVM's default time zone, so the session's has to be set too.
            database.setURL("jdbc:h2:mem:lock_dst_" + System.nanoTime() + ";TIME ZONE=" + sessionZone);
            try (Connection keepOpen = database.getConnection()) {
                test.accept(database, new AtomicLong(CLOCK_SET_BACK_AT));
            }
        } finally {
            TimeZone.setDefault(original);
            // Otherwise H2 would keep New York for all later tests if this one is the first in the JVM to use it.
            DateTimeUtils.resetCalendar();
        }
    }

    private static DBLock unscheduledLock(final DataSource ds, final AtomicLong now) throws Exception {
        final DBLock lock = new DBLock(ds, "dst_locks", now::get);
        ((ScheduledFuture<?>) field(lock, "scheduledFuture")).cancel(false);
        return lock;
    }

    // =========================================================================
    // close() Resource Reuse & Failure Handling
    // =========================================================================

    @Test
    void closeFailureStillAttemptsEveryLaterLock() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
    void unavailableConnectionDoesNotRetryForEveryHeldLockInClose() throws Exception {
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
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
        try (MaintenanceFixture fixture = new MaintenanceFixture()) {
            fixture.resetCounts();
            fixture.failNextUpdate.set(true);
            fixture.failNextStatementClose.set(true);
            final AssertionError error = assertThrows(AssertionError.class, fixture.lock::close);
            assertEquals("injected statement close error", error.getMessage());
            assertEquals("injected maintenance failure", error.getSuppressed()[0].getMessage());
            assertEquals(0, fixture.activeConnections.get());
        }
    }

    // =========================================================================
    // Helpers & Fixtures
    // =========================================================================

    private static Connection observeRefreshes(final Connection connection, final CountDownLatch refreshed) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            try {
                final Object result = method.invoke(connection, args);
                if (method.getName().equals("prepareStatement") && ((String) args[0]).startsWith("UPDATE ")) {
                    final PreparedStatement statement = (PreparedStatement) result;
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                            (statementProxy, statementMethod, statementArgs) -> {
                                try {
                                    final Object value = statementMethod.invoke(statement, statementArgs);
                                    if (statementMethod.getName().equals("executeUpdate") && Integer.valueOf(1).equals(value)) {
                                        refreshed.countDown();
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
    }

    // Only the refresh task issues UPDATE statements through the lock's DataSource: the first one throws an Error,
    // and every later successful one counts down the latch.
    private static Connection failFirstRefresh(final Connection connection, final AtomicInteger refreshAttempts, final CountDownLatch refreshed) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            try {
                final Object result = method.invoke(connection, args);
                if (method.getName().equals("prepareStatement") && ((String) args[0]).startsWith("UPDATE ")) {
                    final PreparedStatement statement = (PreparedStatement) result;
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                            (statementProxy, statementMethod, statementArgs) -> {
                                if (statementMethod.getName().equals("executeUpdate") && refreshAttempts.getAndIncrement() == 0) {
                                    throw new NoClassDefFoundError("driver class unavailable for one refresh");
                                }
                                try {
                                    final Object value = statementMethod.invoke(statement, statementArgs);
                                    if (statementMethod.getName().equals("executeUpdate") && Integer.valueOf(1).equals(value)) {
                                        refreshed.countDown();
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
    }

    private static Object field(final Object target, final String name) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static final class MaintenanceFixture implements AutoCloseable {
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

        private MaintenanceFixture() throws Exception {
            this(20, System::currentTimeMillis);
        }

        private MaintenanceFixture(final int initialLocks, final LongSupplier leaseTimeMillis) throws Exception {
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
