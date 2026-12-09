/*
 * Copyright (c) 2025, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

import sun.misc.Unsafe;

@Tag("2025")
public class DBLockTest extends TestBase {

    @Test
    public void testMalformedTableNameIsRejectedBeforeConnectionAcquisition() {
        final DataSource unusedSource = mock(DataSource.class);
        assertThrows(IllegalArgumentException.class, () -> new DBLock(unusedSource, "schema..locks"));
        org.mockito.Mockito.verifyNoInteractions(unusedSource);
    }

    private static final String REMOVE_SQL = "DELETE FROM test_lock WHERE target = ?";
    private static final String LOCK_SQL = "INSERT INTO test_lock(host_name, target, code, status, expiry_time, update_time, create_time) VALUES (?, ?, ?, ?, ?, ?, ?)";
    private static final String UNLOCK_SQL = "DELETE FROM test_lock WHERE target = ? AND code = ?";

    private static final class LockFixture {
        final DBLock lock;
        final DataSource dataSource;
        final Connection connection;
        final PreparedStatement preparedStatement;
        final ScheduledFuture<?> scheduledFuture;

        LockFixture(final DBLock lock, final DataSource dataSource, final Connection connection, final PreparedStatement preparedStatement,
                final ScheduledFuture<?> scheduledFuture) {
            this.lock = lock;
            this.dataSource = dataSource;
            this.connection = connection;
            this.preparedStatement = preparedStatement;
            this.scheduledFuture = scheduledFuture;
        }
    }

    // Verifies all lock overloads populate the in-memory lock pool after a successful JDBC insert.
    @Test
    public void testTryLock() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-1");

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
        verify(fixture.connection, times(2)).prepareStatement(anyString());
    }

    @Test
    public void testTryLock_Timeout() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-2", 50L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_LiveTimeAndTimeout() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-3", 200L, 50L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_RetryInterval() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-4", 200L, 50L, 1L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_TimeoutReturnsNull() throws Exception {
        final LockFixture fixture = newLockFixture(0, 0, 0);

        final String code = fixture.lock.tryLock("resource-timeout", 200L, 1L, 0L);

        assertNull(code);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_DoesNotSleepPastTimeoutBudget() throws Exception {
        final LockFixture fixture = newLockFixture(0, 0);

        final long start = System.nanoTime();
        final String code = fixture.lock.tryLock("resource-timeout-budget", 200L, 20L, 250L);
        final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertNull(code);
        assertTrue(elapsedMillis < 150L, "lock() slept past timeout budget; elapsedMillis=" + elapsedMillis);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_LiveTimeOverflowSaturatesExpiryTimestamp() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-expiry-overflow", Long.MAX_VALUE, 50L, 0L);

        assertNotNull(code);
        final ArgumentCaptor<java.sql.Timestamp> expiryCaptor = ArgumentCaptor.forClass(java.sql.Timestamp.class);
        verify(fixture.preparedStatement, atLeastOnce()).setTimestamp(eq(5), expiryCaptor.capture());
        assertEquals(Long.MAX_VALUE, expiryCaptor.getValue().getTime());
    }

    @Test
    public void testTryLockRejectsEmptyTarget() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        assertThrows(IllegalArgumentException.class, () -> fixture.lock.tryLock("", 200L, 50L, 1L));
    }

    @Test
    public void testTryLockRejectsNonPositiveLiveTime() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        assertThrows(IllegalArgumentException.class, () -> fixture.lock.tryLock("resource-live-time", 0L, 50L, 1L));
        assertThrows(IllegalArgumentException.class, () -> fixture.lock.tryLock("resource-live-time", -1L, 50L, 1L));
    }

    @Test
    public void testTryLockRejectsNegativeTimeoutAndRetryInterval() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        assertThrows(IllegalArgumentException.class, () -> fixture.lock.tryLock("resource-timeout", 200L, -1L, 1L));
        assertThrows(IllegalArgumentException.class, () -> fixture.lock.tryLock("resource-retry", 200L, 50L, -1L));
    }

    @Test
    public void testUnlock() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        final String code = fixture.lock.tryLock("resource-5", 200L, 50L, 1L);

        final boolean unlocked = fixture.lock.unlock("resource-5", code);

        assertTrue(unlocked);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testUnlockRejectsInvalidArguments() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        assertThrows(IllegalArgumentException.class, () -> fixture.lock.unlock("", "code"));
        assertThrows(IllegalArgumentException.class, () -> fixture.lock.unlock("resource-5", ""));
    }

    @Test
    public void testUnlock_WrapsSQLException() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        when(fixture.connection.prepareStatement(anyString())).thenThrow(new java.sql.SQLException("broken"));

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> fixture.lock.unlock("resource-6", "code"));
    }

    // A failed release stops this instance from refreshing the lock: its holder has released it, and the refresh task kept the
    // row left by the failure alive, so the target stayed locked for every other caller until close(). A retried unlock still
    // deletes the row.
    @Test
    public void testUnlock_FailedDeletionStopsRefreshingTheReleasedLock() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        final String code = fixture.lock.tryLock("resource-unlock-fails", 60_000L, 50L);
        assertNotNull(code);

        org.mockito.Mockito.doThrow(new java.sql.SQLException("delete failed")).when(fixture.preparedStatement).executeUpdate();
        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> fixture.lock.unlock("resource-unlock-fails", code));

        assertTrue(targetCodePool(fixture.lock).isEmpty());
        clearInvocations(fixture.dataSource);
        fixture.lock.refreshLocks();
        verify(fixture.dataSource, never()).getConnection();

        org.mockito.Mockito.doReturn(1).when(fixture.preparedStatement).executeUpdate();
        assertTrue(fixture.lock.unlock("resource-unlock-fails", code));
    }

    @Test
    public void testClose() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        fixture.lock.tryLock("resource-6");

        fixture.lock.close();

        verify(fixture.scheduledFuture).cancel(true);
        assertEquals(0, targetCodePool(fixture.lock).size());
        assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("resource-6"));
    }

    @Test
    public void testSuccessfulLockAcquisitionIsLinearizedWithClose() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        final java.util.concurrent.CountDownLatch insertCompleted = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger executeCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<Object> outcome = new java.util.concurrent.atomic.AtomicReference<>();

        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            final int call = executeCount.incrementAndGet();

            if (call == 2) {
                insertCompleted.countDown();
            }

            return call == 1 ? 0 : 1;
        });

        final Thread locker = new Thread(() -> {
            try {
                outcome.set(fixture.lock.tryLock("resource-close-race", 5_000L, 1_000L, 1L));
            } catch (final Throwable e) {
                outcome.set(e);
            }
        }, "dblock-close-race");

        // Holding the same monitor used by close() lets the test deterministically pause a
        // successful INSERT at the acquisition/close linearization point.
        synchronized (fixture.lock) {
            locker.start();
            assertTrue(insertCompleted.await(2, TimeUnit.SECONDS));

            final long deadline = System.currentTimeMillis() + 2_000L;
            while (locker.getState() != Thread.State.BLOCKED && locker.isAlive() && System.currentTimeMillis() < deadline) {
                Thread.yield();
            }

            assertEquals(Thread.State.BLOCKED, locker.getState(), "lock() must synchronize successful publication with close()");
            fixture.lock.close();
        }

        locker.join(2_000L);
        assertTrue(outcome.get() instanceof IllegalStateException);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testClose_AlreadyClosed() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        setField(fixture.lock, "isClosed", true);

        fixture.lock.close();

        verify(fixture.scheduledFuture, never()).cancel(true);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // Test public constants

    @Test
    public void testLockedConstant() {
        assertEquals("locked", DBLock.LOCKED);
        assertNotNull(DBLock.LOCKED);
    }

    @Test
    public void testUnlockedConstant() {
        assertEquals("unlocked", DBLock.UNLOCKED);
        assertNotNull(DBLock.UNLOCKED);
    }

    // Test scheduled executor is properly initialized and usable
    @Test
    public void testScheduledExecutorNotNull() {
        assertNotNull(DBLock.scheduledExecutor);
        assertInstanceOf(ScheduledExecutorService.class, DBLock.scheduledExecutor);
        // The shared executor should not be shut down during normal operation
        assertFalse(DBLock.scheduledExecutor.isShutdown(), "scheduledExecutor should not be shut down");
    }

    // The JVM-wide refresh pool creates its threads lazily on whichever thread schedules work while it has fewer than
    // eight, and the shutdown hook thread on the thread initializing DBLock. Neither may inherit that caller's context
    // class loader, inheritable thread-locals or (before JDK 24) the access control context of its stack, which holds the
    // protection domain of every class on it: with this library shared by several applications, they would pin the
    // caller's (e.g. a web application's) class loader in the pool, and in the hook until JVM exit. A private copy of
    // DBLock gives a fresh executor, so the first scheduled task deterministically creates a new pool thread.
    @Test
    @SuppressWarnings("removal")
    public void testRefreshExecutorThreadsDoNotInheritCallerContextLoaderOrThreadLocals() throws Exception {
        final ClassLoader appLoader = DBLock.class.getClassLoader();
        final byte[] bytes;

        try (java.io.InputStream in = appLoader.getResourceAsStream("com/landawn/abacus/jdbc/DBLock.class")) {
            bytes = in.readAllBytes();
        }

        final ClassLoader isolatedLoader = new ClassLoader(appLoader) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (!DBLock.class.getName().equals(name)) {
                    return super.loadClass(name, resolve);
                }

                synchronized (getClassLoadingLock(name)) {
                    final Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
                }
            }
        };

        final ClassLoader callerLoader = new java.net.URLClassLoader(new java.net.URL[0], appLoader);
        final InheritableThreadLocal<String> inherited = new InheritableThreadLocal<>();
        final Class<?> hooksClass = Class.forName("java.lang.ApplicationShutdownHooks");
        final Field hooksField = hooksClass.getDeclaredField("hooks");
        final Field inheritableThreadLocalsField = Thread.class.getDeclaredField("inheritableThreadLocals");
        // Both are JDK internals: readable only with --add-opens java.base/java.lang, which the Maven build passes but an IDE
        // runner may not.
        org.junit.jupiter.api.Assumptions.assumeTrue(hooksField.trySetAccessible() && inheritableThreadLocalsField.trySetAccessible(),
                "requires --add-opens java.base/java.lang=ALL-UNNAMED");
        final Map<?, ?> hooks = (Map<?, ?>) hooksField.get(null);

        final java.util.List<Thread> newHooks = new java.util.ArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<ClassLoader> poolThreadLoader = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Object> poolThreadAccessContext = new java.util.concurrent.atomic.AtomicReference<>();
        // Before JDK 24 every thread keeps the access control context of its creator's stack; JDK 21 clears it when the
        // thread exits, so the pool thread's is read while its task runs.
        final Field accessContextField = Runtime.version().feature() < 24 ? Thread.class.getDeclaredField("inheritedAccessControlContext") : null;

        if (accessContextField != null) {
            accessContextField.setAccessible(true);
        }
        final java.util.concurrent.atomic.AtomicReference<Class<?>> isolatedDBLockClass = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> poolThreadValue = new java.util.concurrent.atomic.AtomicReference<>("unset");
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();

        final Thread caller = new Thread(() -> {
            inherited.set("caller value");
            Thread.currentThread().setContextClassLoader(callerLoader);

            try {
                final java.util.Set<Object> hooksBefore;
                synchronized (hooksClass) {
                    hooksBefore = new java.util.HashSet<>(hooks.keySet());
                }

                final Class<?> isolatedDBLock = Class.forName(DBLock.class.getName(), true, isolatedLoader);
                isolatedDBLockClass.set(isolatedDBLock);

                for (final Object hook : new java.util.ArrayList<>(hooks.keySet())) {
                    if (!hooksBefore.contains(hook)) {
                        newHooks.add((Thread) hook);
                    }
                }

                final Field executorField = isolatedDBLock.getDeclaredField("scheduledExecutor");
                executorField.setAccessible(true);
                final ScheduledExecutorService executor = (ScheduledExecutorService) executorField.get(null);

                try {
                    executor.schedule(() -> {
                        poolThreadLoader.set(Thread.currentThread().getContextClassLoader());

                        if (accessContextField != null) {
                            try {
                                poolThreadAccessContext.set(accessContextField.get(Thread.currentThread()));
                            } catch (final IllegalAccessException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                        poolThreadValue.set(inherited.get());
                    }, 0, TimeUnit.MILLISECONDS).get(30, TimeUnit.SECONDS);
                } finally {
                    executor.shutdownNow();
                }
            } catch (final Throwable e) {
                failure.set(e);
            }
        });

        caller.start();
        caller.join(60_000);

        try {
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }

            assertSame(isolatedLoader, poolThreadLoader.get(), "pool thread must use DBLock's own class loader as context loader");
            assertNull(poolThreadValue.get(), "pool thread must not inherit the caller's inheritable thread-locals");

            assertEquals(1, newHooks.size(), "initializing DBLock registers exactly one shutdown hook");
            assertSame(isolatedLoader, newHooks.get(0).getContextClassLoader(), "shutdown hook must not pin the caller's context loader");
            assertNull(inheritableThreadLocalsField.get(newHooks.get(0)), "shutdown hook must not inherit the caller's inheritable thread-locals");

            if (accessContextField != null) {
                // Created in a privileged block, each thread keeps only DBLock's own protection domain, not that of this test
                // class, which was on the creating stack.
                final java.security.AccessControlContext expected = new java.security.AccessControlContext(
                        new java.security.ProtectionDomain[] { isolatedDBLockClass.get().getProtectionDomain() });

                assertEquals(expected, poolThreadAccessContext.get(), "pool thread must not keep the caller's protection domains");
                assertEquals(expected, accessContextField.get(newHooks.get(0)), "shutdown hook must not keep the caller's protection domains");
            }
        } finally {
            for (final Thread hook : newHooks) {
                Runtime.getRuntime().removeShutdownHook(hook);
            }
        }
    }

    // Test constant values are appropriate
    @Test
    public void testDefaultLockLiveTimeIsThreeMinutes() {
        final int threeMinutes = 3 * 60 * 1000;
        assertEquals(threeMinutes, DBLock.DEFAULT_LOCK_LIVE_TIME);
    }

    @Test
    public void testDefaultTimeoutIsThreeSeconds() {
        final int threeSeconds = 3 * 1000;
        assertEquals(threeSeconds, DBLock.DEFAULT_TIMEOUT);
    }

    @Test
    public void testStatusStringsAreLowercase() {
        assertEquals("locked", DBLock.LOCKED.toLowerCase());
        assertEquals("unlocked", DBLock.UNLOCKED.toLowerCase());
    }

    @Test
    public void testStatusStringsAreDistinct() {
        assertNotNull(DBLock.LOCKED);
        assertNotNull(DBLock.UNLOCKED);
        assertEquals(false, DBLock.LOCKED.equals(DBLock.UNLOCKED));
    }

    private static LockFixture newLockFixture(final int... executeUpdateResults) throws Exception {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final PreparedStatement preparedStatement = mock(PreparedStatement.class);
        final ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
        final DBLock dbLock = (DBLock) unsafe().allocateInstance(DBLock.class);

        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        if (executeUpdateResults.length == 0) {
            when(preparedStatement.executeUpdate()).thenReturn(1);
        } else {
            final Integer[] boxed = new Integer[executeUpdateResults.length];

            for (int i = 0; i < executeUpdateResults.length; i++) {
                boxed[i] = executeUpdateResults[i];
            }

            when(preparedStatement.executeUpdate()).thenReturn(boxed[0], java.util.Arrays.copyOfRange(boxed, 1, boxed.length));
        }

        setField(dbLock, "ds", dataSource);
        setField(dbLock, "scheduledFuture", scheduledFuture);
        setField(dbLock, "targetCodePool", new ConcurrentHashMap<>());
        setField(dbLock, "removeExpiredLockSQL", REMOVE_SQL);
        setField(dbLock, "lockSQL", LOCK_SQL);
        setField(dbLock, "unlockSQL", UNLOCK_SQL);
        setField(dbLock, "refreshSQL", "UPDATE test_lock SET expiry_time = ? WHERE target = ? AND code = ?");
        setField(dbLock, "isClosed", false);

        return new LockFixture(dbLock, dataSource, connection, preparedStatement, scheduledFuture);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> targetCodePool(final DBLock dbLock) throws Exception {
        final Field field = DBLock.class.getDeclaredField("targetCodePool");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(dbLock);
    }

    private static boolean isClosed(final DBLock dbLock) throws Exception {
        final Field field = DBLock.class.getDeclaredField("isClosed");
        field.setAccessible(true);
        return field.getBoolean(dbLock);
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = DBLock.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // removeExpiredLock throws → catch at L450 entered, lock still proceeds (L450)
    @Test
    public void testTryLock_RemoveExpiredLock_ThrowsException_LockStillSucceeds() throws Exception {
        final LockFixture fixture = newLockFixture(1);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new RuntimeException("remove expired failed")).thenReturn(1); // lockSQL succeeds on retry
        final String code = fixture.lock.tryLock("resource-exc-remove", 200L, 100L, 0L);
        assertNotNull(code);
    }

    // The lease of a new row starts once the INSERT's connection is in hand. Taken before a slow acquisition (here after the
    // expired-row cleanup could get no connection), the timestamps shortened the lease by the wait.
    @Test
    public void testTryLock_LeaseStartsOnceTheInsertConnectionIsObtained() throws Exception {
        final LockFixture fixture = newLockFixture(1);
        final java.util.concurrent.atomic.AtomicLong obtainedAt = new java.util.concurrent.atomic.AtomicLong();
        when(fixture.dataSource.getConnection()).thenThrow(new java.sql.SQLException("no connection for the cleanup")).thenAnswer(invocation -> {
            Thread.sleep(50L);
            obtainedAt.set(System.currentTimeMillis());
            return fixture.connection;
        });

        assertNotNull(fixture.lock.tryLock("resource-lease-start", 60_000L, 0L));

        final ArgumentCaptor<java.sql.Timestamp> updateTime = ArgumentCaptor.forClass(java.sql.Timestamp.class);
        verify(fixture.preparedStatement).setTimestamp(eq(6), updateTime.capture());
        assertTrue(updateTime.getValue().getTime() >= obtainedAt.get(),
                "lease started " + (obtainedAt.get() - updateTime.getValue().getTime()) + " ms before the connection was obtained");
    }

    // lockSQL throws on first attempt then succeeds on retry → L474, L478, L482 (retryInterval > 0)
    @Test
    public void testTryLock_LockAcquire_ExceptionThenSuccess_WithRetryInterval() throws Exception {
        final LockFixture fixture = newLockFixture(1);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0) // removeExpiredLock: no expired
                .thenThrow(new RuntimeException("lock failed")) // lockSQL first attempt: throws
                .thenReturn(1); // lockSQL second attempt: succeeds
        final String code = fixture.lock.tryLock("resource-exc-retry", 200L, 100L, 1L);
        assertNotNull(code);
    }

    @Test
    public void testTryLockRetriesDriverIllegalStateException() throws Exception {
        final LockFixture fixture = newLockFixture();
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(new IllegalStateException("transient driver failure")).thenReturn(0, 1);

        final String code = fixture.lock.tryLock("driver-state-retry", 60_000, 5_000, 1);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
        verify(fixture.connection, times(2)).prepareStatement(LOCK_SQL);
    }

    @Test
    public void testTryLockDriverIllegalStateExceptionReturnsNullAtTimeout() throws Exception {
        final LockFixture fixture = newLockFixture();
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(new IllegalStateException("driver unavailable"));

        assertNull(fixture.lock.tryLock("driver-state-timeout", 60_000, 0));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    // Passing Long.MAX_VALUE as timeout must not overflow endTime to a negative value.
    // Before the fix, now.getTime() + Long.MAX_VALUE overflowed to a large negative number,
    // making the do-while condition false immediately so the lock was never acquired.
    @Test
    public void testTryLock_MaxValueTimeout_DoesNotOverflow_LockAcquired() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);

        final String code = fixture.lock.tryLock("resource-maxvalue-timeout", 200L, Long.MAX_VALUE, 0L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    // Lock: removeExpiredLockSQL returns > 0, covering L465 info log
    @Test
    public void testTryLock_ExpiredLockRemoved() throws Exception {
        final LockFixture fixture = newLockFixture(1, 1);

        final String code = fixture.lock.tryLock("resource-expired", 200L, 50L, 0L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testTryLock_RemovesExpiredLockOnRetry() throws Exception {
        final LockFixture fixture = newLockFixture(0, 0, 1, 1);

        final String code = fixture.lock.tryLock("resource-expired-on-retry", 200L, 100L, 1L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
        verify(fixture.connection, times(4)).prepareStatement(anyString());
    }

    // Lock: exception during acquire, timeout expires, covering L522-L523
    @Test
    public void testTryLock_ExceptionThenTimeoutReturnsNull() throws Exception {
        final LockFixture fixture = newLockFixture(0);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(new RuntimeException("lock failed")).thenReturn(0);

        final String code = fixture.lock.tryLock("resource-exc-timeout", 200L, 1L, 0L);

        assertNull(code);
    }

    // Unlock: wrong code — lockInfo exists but code mismatch, covering L576 branch, L580 false, L593
    @Test
    public void testUnlock_WrongCode() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0);
        final String code = fixture.lock.tryLock("resource-wrong-code", 200L, 50L, 0L);

        assertNotNull(code);
        final boolean unlocked = fixture.lock.unlock("resource-wrong-code", "wrong-code");

        assertFalse(unlocked);
    }

    // Close: scheduledFuture.get() throws exception, covering L644-L645
    @Test
    public void testClose_ScheduledFutureGetThrowsException() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        when(fixture.scheduledFuture.get()).thenThrow(new java.util.concurrent.ExecutionException(new RuntimeException("test")));

        fixture.lock.close();

        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testCloseReleasesLocksWhenRefreshCancellationFails() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        assertNotNull(fixture.lock.tryLock("cancel-failure", 60_000, 0));
        when(fixture.scheduledFuture.cancel(true)).thenThrow(new SecurityException("interrupt denied"));

        assertDoesNotThrow(fixture.lock::close);

        verify(fixture.connection).prepareStatement(UNLOCK_SQL);
        verify(fixture.scheduledFuture, never()).get();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        assertDoesNotThrow(fixture.lock::close);
        verify(fixture.scheduledFuture).cancel(true);
    }

    // TX-6: close() releases the held locks one by one on one shared connection. When no connection can be obtained, the
    // remaining locks are not attempted (an unavailable pool must cost one acquisition timeout, not one per held lock: the
    // "Stopped releasing DB locks during close" path), the instance is closed anyway and the rows stay until their leases expire.
    @Test
    public void testClose_StopsReleasingLocksWhenNoConnectionCanBeObtained() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("close-a", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("close-b", 60_000L, 50L));
        assertEquals(2, targetCodePool(fixture.lock).size());

        clearInvocations(fixture.dataSource, fixture.connection, fixture.preparedStatement);
        when(fixture.dataSource.getConnection()).thenThrow(new java.sql.SQLException("pool exhausted"));

        assertDoesNotThrow(fixture.lock::close);

        // One acquisition attempt, for the first lock; the second lock was skipped rather than retried.
        verify(fixture.dataSource, times(1)).getConnection();
        verify(fixture.connection, never()).prepareStatement(anyString());
        verify(fixture.preparedStatement, never()).executeUpdate();
        assertTrue(isClosed(fixture.lock));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("after-close", 60_000L, 50L));

        // A second close() is a no-op: no further acquisition attempt.
        assertDoesNotThrow(fixture.lock::close);
        verify(fixture.dataSource, times(1)).getConnection();
    }

    // The contrast: a failed statement only costs that lock. The statement's resources are dropped, and the next lock
    // makes an independent attempt with a fresh connection, so every held lock is still attempted.
    @Test
    public void testClose_KeepsReleasingTheRemainingLocksWhenAStatementFails() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("close-c", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("close-d", 60_000L, 50L));

        clearInvocations(fixture.dataSource, fixture.connection, fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new java.sql.SQLException("unlock failed during close"));

        assertDoesNotThrow(fixture.lock::close);

        verify(fixture.dataSource, times(2)).getConnection();
        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertTrue(isClosed(fixture.lock));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    // Close: unlockSQL throws during close loop, covering L654-L656
    @Test
    public void testClose_UnlockThrowsExceptionDuringClose() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        fixture.lock.tryLock("resource-close-exc", 200L, 50L, 0L);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new RuntimeException("unlock failed during close"));

        fixture.lock.close();

        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // Close: when scheduledFuture.get() throws InterruptedException, the thread's interrupt
    // flag must be re-set so callers up the stack can detect cancellation. Before the fix the
    // exception was caught by a generic catch(Exception) that silently swallowed it.
    @Test
    public void testClose_ScheduledFutureGetThrowsInterruptedException_PreservesInterruptFlag() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        when(fixture.scheduledFuture.get()).thenThrow(new InterruptedException("interrupted during close"));

        // Make sure the flag is clear before calling close().
        assertFalse(Thread.interrupted(), "precondition: interrupt flag must be clear");

        try {
            fixture.lock.close();
            assertTrue(Thread.currentThread().isInterrupted(), "close() must restore interrupt flag when scheduledFuture.get() throws InterruptedException");
        } finally {
            // Always clear the interrupt flag for subsequent tests, regardless of assertion outcome.
            Thread.interrupted();
        }
    }

    // Close with null scheduledFuture, covering the null branch at L640
    @Test
    public void testClose_ScheduledFutureNull() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        setField(fixture.lock, "scheduledFuture", null);

        assertDoesNotThrow(() -> fixture.lock.close());
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // A zero-row delete means the database lock has already expired or was removed. When the code
    // matches this instance's lock, it must stop refreshing that stale local ownership record.
    @Test
    public void testUnlock_CodeMatchesButDBAffectReturnsZero() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0);
        final String code = fixture.lock.tryLock("resource-no-db", 200L, 50L, 0L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());

        final boolean unlocked = fixture.lock.unlock("resource-no-db", code);

        assertFalse(unlocked);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // Interrupt-flag preservation in lock(): an interrupt that arrives while the retry loop is blocked in
    // N.sleep must NOT escape lock() as a RuntimeException. N.sleep restores the interrupt flag and rethrows
    // an UncheckedInterruptedException on interruption; lock() now catches it and routes it through the same
    // clean-cancellation path that returns null with the flag preserved. Before the fix this exception escaped
    // lock() uncaught, so the deliberate Thread.interrupted() handling block was dead code for that (dominant)
    // timing. This is made deterministic by pre-setting the interrupt flag so the first N.sleep throws at once.
    @Test
    public void testTryLock_InterruptedDuringSleep_ReturnsNullAndPreservesInterruptFlag() throws Exception {
        // removeExpiredLock -> 0, lockSQL -> 0 so the lock is never acquired and the loop reaches N.sleep.
        final LockFixture fixture = newLockFixture(0, 0);

        assertFalse(Thread.interrupted(), "precondition: interrupt flag must be clear");
        Thread.currentThread().interrupt();

        try {
            final String code = fixture.lock.tryLock("resource-interrupt", 10_000L, 5_000L, 1_000L);

            assertNull(code, "lock() must return null when interrupted during the retry sleep, not throw");
            assertTrue(Thread.currentThread().isInterrupted(), "lock() must preserve the interrupt flag on cancellation");
            assertEquals(0, targetCodePool(fixture.lock).size());
        } finally {
            // Always clear the interrupt flag for subsequent tests, regardless of assertion outcome.
            Thread.interrupted();
        }
    }

    @Test
    public void testRefreshLocks_RuntimeFailureForOneTargetDoesNotSkipLaterTargets() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-fails", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-succeeds", 60_000L, 50L));

        // Force deterministic iteration order. A RuntimeException on the first target used to
        // escape the per-entry SQLException catch and abort the refresh cycle before the second
        // target was processed.
        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-fails", acquired.get("refresh-fails"));
        ordered.put("refresh-succeeds", acquired.get("refresh-succeeds"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new IllegalStateException("transient driver failure")).thenReturn(1);

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size());
    }

    // An Error escaping refreshLocks() would end the scheduleWithFixedDelay task for good, after which every
    // lock of the instance silently expires while its holder still believes it owns it.
    @Test
    public void testRefreshLocks_ErrorForOneTargetIsContainedAndDoesNotSkipLaterTargets() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-errors", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-succeeds", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-errors", acquired.get("refresh-errors"));
        ordered.put("refresh-succeeds", acquired.get("refresh-succeeds"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new NoClassDefFoundError("driver class unavailable")).thenReturn(1);

        assertDoesNotThrow(fixture.lock::refreshLocks);

        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testRefreshLocks_ErrorFromConnectionAcquisitionEndsOnlyTheCurrentCycle() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-a", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-b", 60_000L, 50L));

        clearInvocations(fixture.dataSource, fixture.preparedStatement);
        when(fixture.dataSource.getConnection()).thenThrow(new LinkageError("driver unavailable")).thenReturn(fixture.connection);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(1);

        // Like an unavailable pool, a DataSource Error costs one attempt per cycle instead of one per held lock.
        assertDoesNotThrow(fixture.lock::refreshLocks);
        verify(fixture.dataSource, times(1)).getConnection();
        verify(fixture.preparedStatement, never()).executeUpdate();

        // The next cycle refreshes every lock that is still held.
        fixture.lock.refreshLocks();
        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size());
    }

    @Test
    void initializationSqlFailureWrapsAndClosesConnection() throws Exception {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final java.sql.DatabaseMetaData metadata = mock(java.sql.DatabaseMetaData.class);
        final java.sql.SQLException failure = new java.sql.SQLException("create lock table failed");
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(metadata.getIdentifierQuoteString()).thenReturn("\"");
        when(connection.prepareStatement(anyString())).thenThrow(failure);

        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> new DBLock(dataSource, "test_lock"));

        assertEquals(failure, thrown.getCause());
        verify(connection).close();
    }

    @Test
    @Tag("integration")
    void initialization_staleLockCleanupFails_closesConnectionAndReportsSqlFailure() throws SQLException {
        final String url = "jdbc:h2:mem:lock_initialization_cleanup";
        final DataSource source = mock(DataSource.class);
        final SQLException failure = new SQLException("cannot delete stale locks");

        try (Connection anchor = DriverManager.getConnection(url);
             Statement setup = anchor.createStatement();
             Connection connection = DriverManager.getConnection(url)) {
            setup.execute("CREATE TABLE test_lock (host_name VARCHAR(64), create_time TIMESTAMP, update_time TIMESTAMP)");
            final Connection intercepted = spy(connection);
            when(source.getConnection()).thenReturn(intercepted);
            doThrow(failure).when(intercepted).prepareStatement(startsWith("DELETE FROM TEST_LOCK WHERE host_name"));

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> new DBLock(source, "test_lock")).getCause());
            assertTrue(intercepted.isClosed());
            verify(intercepted).close();
        }
    }

    @ParameterizedTest(name = "both resources fail to close: {0}")
    @ValueSource(booleans = { false, true })
    void refreshLocks_closeError_preservesFailuresAndAllowsAnotherCycle(final boolean statementAlsoFails) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-close", 60_000L, 50L));
        clearInvocations(fixture.connection, fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(1);
        final LinkageError statementError = new LinkageError("statement close failed");
        final LinkageError connectionError = new LinkageError("connection close failed");
        if (statementAlsoFails) {
            doThrow(statementError).doNothing().when(fixture.preparedStatement).close();
        }
        doThrow(connectionError).doNothing().when(fixture.connection).close();

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(fixture.lock::refreshLocks);

        final Throwable expected = statementAlsoFails ? statementError : connectionError;
        final Throwable logged = events.stream()
                .filter(event -> event.getMessage().getFormattedMessage().contains("Error occurred in DB lock refresh task"))
                .findFirst()
                .orElseThrow()
                .getThrown();
        assertSame(expected, logged);
        assertEquals(statementAlsoFails ? List.of(connectionError) : List.of(), List.of(logged.getSuppressed()));
        verify(fixture.preparedStatement).close();
        verify(fixture.connection).close();

        assertDoesNotThrow(fixture.lock::refreshLocks);
        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertEquals(1, targetCodePool(fixture.lock).size());
    }

    @Test
    void lockConnectionConfigurationAndCloseFailuresAreSuppressed() throws Exception {
        final LockFixture fixture = newLockFixture();
        final java.sql.SQLException setupFailure = new java.sql.SQLException("auto-commit setup failed");
        final java.sql.SQLException closeFailure = new java.sql.SQLException("close failed");
        org.mockito.Mockito.doThrow(setupFailure).when(fixture.connection).setAutoCommit(true);
        org.mockito.Mockito.doThrow(closeFailure).when(fixture.connection).close();

        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> fixture.lock.unlock("resource", "code"));

        assertEquals(setupFailure, thrown.getCause());
        assertEquals(1, setupFailure.getSuppressed().length);
        assertEquals(closeFailure, setupFailure.getSuppressed()[0]);
    }

    @Test
    public void testLockConnectionConfigurationFailureClosesConnection() throws Exception {
        final LockFixture fixture = newLockFixture();
        final java.sql.SQLException failure = new java.sql.SQLException("auto-commit setup failed");
        org.mockito.Mockito.doThrow(failure).when(fixture.connection).setAutoCommit(true);

        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> fixture.lock.unlock("resource", "code"));

        assertEquals(failure, thrown.getCause());
        verify(fixture.connection).close();
        verify(fixture.connection, never()).prepareStatement(anyString());
    }

    @Test
    public void testLockAndUnlockPreserveSuccessfulUpdatesWhenConnectionCloseFails() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        org.mockito.Mockito.doThrow(new java.sql.SQLException("close failed")).when(fixture.connection).close();

        final String code = fixture.lock.tryLock("close-failure", 60_000, 0);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());
        assertTrue(fixture.lock.unlock("close-failure", code));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        verify(fixture.connection, times(2)).close();
    }

    @Test
    public void testUnlock_RemovesLocalEntryBeforeExecutingDeleteSoConcurrentRefreshSkipsTarget() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        final String code = fixture.lock.tryLock("concurrent-unlock-refresh", 60_000L, 0L);

        assertNotNull(code);
        assertEquals(1, targetCodePool(fixture.lock).size());

        clearInvocations(fixture.dataSource, fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            assertTrue(targetCodePool(fixture.lock).isEmpty(), "local lock entry must already be removed before DELETE executes");
            fixture.lock.refreshLocks();
            return 1;
        });

        assertTrue(fixture.lock.unlock("concurrent-unlock-refresh", code));
        // Only the unlock DELETE statement ran; refreshLocks() saw an empty pool and skipped opening a connection.
        verify(fixture.dataSource, times(1)).getConnection();
        verify(fixture.preparedStatement, times(1)).executeUpdate();
    }

    @Test
    public void testRefreshLocks_SkipsExecutionWhenClosed() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("closed-refresh", 60_000L, 0L));

        setField(fixture.lock, "isClosed", true);
        clearInvocations(fixture.dataSource, fixture.preparedStatement);

        fixture.lock.refreshLocks();

        verify(fixture.dataSource, never()).getConnection();
        verify(fixture.preparedStatement, never()).executeUpdate();
    }

    // The iteration of the pool is weakly consistent: it can hand out an entry that was unlocked, or unlocked and locked again
    // with a new code, after the cycle began. Only the current mapping is refreshed; a stale one would run an UPDATE with the old
    // code that matches no row.
    @Test
    public void testRefreshLocks_SkipsAnEntryRemovedOrReplacedAfterTheCycleBegan() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1, 0, 1, 0, 1);
        setField(fixture.lock, "refreshSQL", "UPDATE test_lock SET update_time = ?, expiry_time = ? WHERE target = ? AND code = ?");
        assertNotNull(fixture.lock.tryLock("refresh-first", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-replaced", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-removed", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-other", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Object relockedInfo = acquired.get("refresh-other");
        final Map<String, Object> pool = new SnapshotIterationMap();
        pool.put("refresh-first", acquired.get("refresh-first"));
        pool.put("refresh-replaced", acquired.get("refresh-replaced"));
        pool.put("refresh-removed", acquired.get("refresh-removed"));
        setField(fixture.lock, "targetCodePool", pool);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            // While the first lock is refreshed: one target is locked again with a new code, another one is unlocked.
            pool.put("refresh-replaced", relockedInfo);
            pool.remove("refresh-removed");
            return 1;
        });

        fixture.lock.refreshLocks();

        // Only "refresh-first" was refreshed: the replaced and the removed entries were skipped.
        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertSame(relockedInfo, pool.get("refresh-replaced"));
        assertEquals(2, pool.size());
    }

    // close() can run while a cycle is in progress: the cycle stops at the next entry instead of refreshing locks that are no
    // longer this instance's to keep alive.
    @Test
    public void testRefreshLocks_StopsMidCycleOnceClosed() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-before-close", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-after-close", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-before-close", acquired.get("refresh-before-close"));
        ordered.put("refresh-after-close", acquired.get("refresh-after-close"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            setField(fixture.lock, "isClosed", true);
            return 1;
        });

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size());
    }

    // close() can delete a lock's row while a cycle refreshes it (after the closed and current-mapping checks): the UPDATE then
    // matches no row. That is close()'s release, not a stale lock: the entry is not removed as stale (with a false "Removed
    // stale lock" warning), and the cycle stops.
    @Test
    public void testRefreshLocks_ZeroUpdateAfterConcurrentCloseIsNotTreatedAsStale() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-released-by-close", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-not-reached", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-released-by-close", acquired.get("refresh-released-by-close"));
        ordered.put("refresh-not-reached", acquired.get("refresh-not-reached"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            // close() runs during this UPDATE and deletes the row first: nothing is updated.
            setField(fixture.lock, "isClosed", true);
            return 0;
        });

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size(), "close() clears the pool; the refresh must not remove the entry as stale");
    }

    // close() cancels the refresh task with interruption and releases the locks itself: a refresh failing meanwhile (such as a
    // pool failing the connection request of the interrupted thread) is not reported as a WARN "Failed to refresh DB lock"
    // for a lock that close() is releasing on purpose, and the run ends.
    @Test
    public void testRefreshLocks_FailureAfterConcurrentCloseIsNotWarned() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-failing-on-close", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-not-reached-after-close", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-failing-on-close", acquired.get("refresh-failing-on-close"));
        ordered.put("refresh-not-reached-after-close", acquired.get("refresh-not-reached-after-close"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            setField(fixture.lock, "isClosed", true);
            throw new java.sql.SQLException("interrupted by close()");
        });

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(fixture.lock::refreshLocks);

        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertEquals(2, targetCodePool(fixture.lock).size());
        assertTrue(events.stream().noneMatch(e -> e.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)), events::toString);
        assertTrue(
                events.stream()
                        .anyMatch(e -> e.getLevel() == org.apache.logging.log4j.Level.DEBUG
                                && e.getMessage().getFormattedMessage().contains("DBLock closed during refresh(target=refresh-failing-on-close)")),
                events::toString);
    }

    // While open, a failed refresh is still warned, and the cycle goes on with the next lock.
    @Test
    public void testRefreshLocks_FailureWhileOpenIsWarned() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("refresh-failing-open", 60_000L, 50L));
        assertNotNull(fixture.lock.tryLock("refresh-next-open", 60_000L, 50L));

        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("refresh-failing-open", acquired.get("refresh-failing-open"));
        ordered.put("refresh-next-open", acquired.get("refresh-next-open"));
        setField(fixture.lock, "targetCodePool", ordered);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new java.sql.SQLException("transient")).thenReturn(1);

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(fixture.lock::refreshLocks);

        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertTrue(events.stream()
                .anyMatch(e -> e.getLevel() == org.apache.logging.log4j.Level.WARN
                        && e.getMessage().getFormattedMessage().contains("Failed to refresh DB lock(target=refresh-failing-open)")),
                events::toString);
    }

    private static List<org.apache.logging.log4j.core.LogEvent> captureDBLockLogEvents(final Runnable action) {
        final List<org.apache.logging.log4j.core.LogEvent> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        final org.apache.logging.log4j.core.appender.AbstractAppender appender = new org.apache.logging.log4j.core.appender.AbstractAppender(
                "dblock-refresh-log-capture", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
            @Override
            public void append(final org.apache.logging.log4j.core.LogEvent event) {
                events.add(event.toImmutable());
            }
        };
        final org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                .getLogger(DBLock.class.getName());
        final org.apache.logging.log4j.Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(org.apache.logging.log4j.Level.DEBUG);

        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        return events;
    }

    // Without a concurrent close, a refresh that updates no row still removes the stale lock.
    @Test
    public void testRefreshLocks_ZeroUpdateRemovesStaleLockWhileOpen() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0);
        assertNotNull(fixture.lock.tryLock("refresh-stale", 60_000L, 50L));

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0);

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    // A cancelled refresh task (not yet running, or interrupted by cancel(true)) is not awaited: get() would only throw
    // CancellationException.
    @Test
    public void testClose_DoesNotAwaitACancelledRefreshTask() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        assertNotNull(fixture.lock.tryLock("resource-cancelled-refresh", 60_000L, 50L));
        when(fixture.scheduledFuture.isCancelled()).thenReturn(true);

        fixture.lock.close();

        verify(fixture.scheduledFuture).cancel(true);
        verify(fixture.scheduledFuture, never()).get();
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    @Test
    public void testClose_AwaitsARefreshTaskThatCouldNotBeCancelled() throws Exception {
        final LockFixture fixture = newLockFixture();
        when(fixture.scheduledFuture.isCancelled()).thenReturn(false);

        fixture.lock.close();

        verify(fixture.scheduledFuture).cancel(true);
        verify(fixture.scheduledFuture).get();
    }

    // Not tested: tryLock's Math.max(1L, toMillis(remaining)) sleep floor applies only while less than one millisecond of the
    // timeout is left, a window that cannot be hit deterministically (and whose only effect is avoiding a zero-length sleep).

    /** A pool whose iteration sees the mappings as of its start, as a weakly consistent ConcurrentHashMap iteration can. */
    private static final class SnapshotIterationMap extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public java.util.Set<Map.Entry<String, Object>> entrySet() {
            final java.util.Set<Map.Entry<String, Object>> snapshot = new java.util.LinkedHashSet<>();

            for (final Map.Entry<String, Object> entry : super.entrySet()) {
                snapshot.add(new java.util.AbstractMap.SimpleImmutableEntry<>(entry));
            }

            return snapshot;
        }
    }

    // TODO: L207 — tableExists returns false after creation (defensive; createTableIfNotExists +
    //       tableExists make it practically unreachable)
    // TODO: L217-L218 — SQLException in constructor catch (requires a DataSource that connects but
    //       fails the CREATE TABLE / metadata calls)
    // TODO: L263-266 / L270-273 — refresh-task SQLException / generic catch branches (require the
    //       refresh connection to fail mid-cycle)
    // TODO: L516 — attempts >= maxAttempts loop exit (requires impractical number of iterations)

    private static Unsafe unsafe() throws Exception {
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }
}
