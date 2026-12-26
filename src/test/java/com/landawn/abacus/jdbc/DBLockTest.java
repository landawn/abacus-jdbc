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

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

@Tag("2025")
public class DBLockTest extends TestBase {

    private static final String LOCK_SQL = "INSERT INTO TEST_LOCK (host_name, target, code, status, expiry_time, update_time, create_time) VALUES (?, ?, ?, ?, ?, ?, ?)";

    private static final String UNLOCK_SQL = "DELETE FROM TEST_LOCK WHERE target = ? AND code = ?";

    private static final long CONNECTION_DELAY_MILLIS = 1500L;

    // =========================================================================
    // Constants & Static Executor
    // =========================================================================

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

    // Test scheduled executor is properly initialized and usable
    @Test
    public void testScheduledExecutorNotNull() {
        assertNotNull(DBLock.scheduledExecutor);
        assertInstanceOf(ScheduledExecutorService.class, DBLock.scheduledExecutor);
        // The shared executor should not be shut down during normal operation
        assertFalse(DBLock.scheduledExecutor.isShutdown(), "scheduledExecutor should not be shut down");
    }

    // A private copy of DBLock gives us a fresh executor. Both its worker and its hook must be
    // isolated from requests, and the hook must not keep an idle application deployment alive.
    @Test
    @SuppressWarnings("removal")
    public void testRefreshExecutorThreadsDoNotInheritCallerContextLoaderOrThreadLocals() throws Exception {
        final ClassLoader appLoader = DBLock.class.getClassLoader();
        // Load the shared thread factory in the same package and protection domain as the isolated DBLock.
        final Map<String, byte[]> classes = new LinkedHashMap<>();
        for (final Class<?> type : List.of(DBLock.class, JdbcWorkerFactory.class)) {
            try (java.io.InputStream in = appLoader.getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
                classes.put(type.getName(), in.readAllBytes());
            }
        }

        final ClassLoader isolatedLoader = new ClassLoader(appLoader) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                // Nested classes must share the runtime package of their isolated outer class to access its package-private members.
                byte[] bytes = classes.get(name);
                if (bytes == null && classes.keySet().stream().anyMatch(outer -> name.startsWith(outer + '$'))) {
                    bytes = readClassBytes(appLoader, name);
                }
                if (bytes == null) {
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
        final java.util.concurrent.atomic.AtomicBoolean hookBeforeFirstTask = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicReference<Thread> worker = new java.util.concurrent.atomic.AtomicReference<>();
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
                final Class<?> isolatedDBLock = Class.forName(DBLock.class.getName(), true, isolatedLoader);
                isolatedDBLockClass.set(isolatedDBLock);

                synchronized (hooksClass) {
                    hookBeforeFirstTask.set(hooks.keySet().stream().anyMatch(hook -> ((Thread) hook).getContextClassLoader() == isolatedLoader));
                }

                final Field executorField = isolatedDBLock.getDeclaredField("scheduledExecutor");
                executorField.setAccessible(true);
                final ScheduledExecutorService executor = (ScheduledExecutorService) executorField.get(null);

                try {
                    executor.schedule(() -> {
                        worker.set(Thread.currentThread());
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
                    synchronized (hooksClass) {
                        for (final Object hook : hooks.keySet()) {
                            final Thread thread = (Thread) hook;
                            if (thread.getContextClassLoader() == isolatedLoader) {
                                newHooks.add(thread);
                            }
                        }
                    }
                } finally {
                    executor.shutdownNow();
                }
                // Executor termination can be reported before the ThreadFactory wrapper has exited.
                worker.get().join(10_000);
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

            assertFalse(hookBeforeFirstTask.get(), "loading DBLock alone must not pin its class loader in the JVM hook registry");
            assertEquals(1, newHooks.size(), "the first refresh worker registers exactly one shutdown hook");
            assertFalse(worker.get().isAlive());
            synchronized (hooksClass) {
                assertFalse(hooks.containsKey(newHooks.get(0)), "the last refresh worker must remove the hook");
            }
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

    // =========================================================================
    // Construction, Table Initialization, Dialect & Host Name
    // =========================================================================

    @ParameterizedTest
    @ValueSource(strings = { "schema..locks", "\"locks\"", "select", "my-locks", "locks; DROP TABLE x" })
    public void testMalformedTableNameIsRejectedBeforeConnectionAcquisition(final String tableName) {
        final DataSource unusedSource = mock(DataSource.class);
        assertThrows(IllegalArgumentException.class, () -> new DBLock(unusedSource, tableName));
        org.mockito.Mockito.verifyNoInteractions(unusedSource);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void initializationSqlFailureWrapsAndClosesConnection(final boolean repeatedOnClose) throws Exception {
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
        if (repeatedOnClose) {
            // A connection failure can be reported both during identifier lookup and by close().
            when(connection.getMetaData()).thenThrow(failure);
            doThrow(failure).when(connection).close();
        }

        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> new DBLock(dataSource, "test_lock"));

        assertSame(failure, thrown.getCause());
        verify(connection).close();
    }

    @Test
    @Tag("integration")
    void initializationChecksTheTableAfterCreationAndReleasesTheConnection() throws SQLException {
        final DataSource source = mock(DataSource.class);
        try (Connection real = DriverManager.getConnection("jdbc:h2:mem:")) {
            final Connection connection = spy(real);
            when(source.getConnection()).thenReturn(connection);
            // The create call reports success, but the table is no longer present on the follow-up lookup.
            final PreparedStatement create = mock(PreparedStatement.class);
            org.mockito.Mockito.doReturn(create).when(connection).prepareStatement(startsWith("CREATE TABLE TEST_LOCK"));
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> new DBLock(source, "test_lock"));
            assertTrue(failure.getMessage().contains("test_lock"));
            verify(create).execute();
            verify(create).close();
            verify(connection).close();
            verify(connection, never()).prepareStatement(startsWith("DELETE"));
        }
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

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void dbLock_warningError_keepsOriginalSqlFailure(final boolean initialize) throws Exception {
        final SQLException failure = new SQLException("driver");
        final AssertionError diagnostic = new AssertionError("log");
        final Runnable operation;
        final String message;
        if (initialize) {
            final DataSource source = mock(DataSource.class);
            when(source.getConnection()).thenThrow(failure);
            message = "Failed to initialize";
            operation = () -> new DBLock(source, "locks");
        } else {
            final LockFixture fixture = newLockFixture();
            when(fixture.preparedStatement.executeUpdate()).thenThrow(failure);
            message = "Failed to release";
            operation = () -> {
                try (DBLock lock = fixture.lock) {
                    lock.unlock("target", "code");
                }
            };
        }
        withLoggerThrowingErrorOn(DBLock.class, message, new AtomicInteger(), () -> diagnostic,
                () -> assertSame(failure, assertThrows(UncheckedSQLException.class, operation::run).getCause()));
        assertEquals(List.of(diagnostic), List.of(failure.getSuppressed()));
    }

    // Logged before the SQL failure is thrown: an OutOfMemoryError of the appender propagates with that failure suppressed.
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void dbLock_warningVirtualMachineError_propagatesWithTheSqlFailureSuppressed(final boolean initialize) throws Exception {
        final SQLException failure = new SQLException("driver");
        final StackOverflowError diagnostic = new StackOverflowError("log");
        final Runnable operation;
        final String message;
        if (initialize) {
            final DataSource source = mock(DataSource.class);
            when(source.getConnection()).thenThrow(failure);
            message = "Failed to initialize";
            operation = () -> new DBLock(source, "locks");
        } else {
            final LockFixture fixture = newLockFixture();
            when(fixture.preparedStatement.executeUpdate()).thenThrow(failure);
            message = "Failed to release";
            operation = () -> {
                try (DBLock lock = fixture.lock) {
                    lock.unlock("target", "code");
                }
            };
        }
        withLoggerThrowingErrorOn(DBLock.class, message, new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(StackOverflowError.class, operation::run)));
        assertEquals(List.of(failure), List.of(diagnostic.getSuppressed()));
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    public void testDatetimeColumnTypeDialectSelectionAndFallback() throws SQLException {
        assertEquals("DATETIME2", DBLock.datetimeColumnType("Microsoft SQL Server"));
        assertEquals("DATETIME2", DBLock.datetimeColumnType("sql server"));
        assertEquals("DATETIME(3)", DBLock.datetimeColumnType("MySQL"));
        assertEquals("DATETIME(3)", DBLock.datetimeColumnType("MariaDB"));
        assertEquals("DATETIME", DBLock.datetimeColumnType("Adaptive Server Enterprise"));
        assertEquals("DATETIME", DBLock.datetimeColumnType("SAP ASE"));
        assertEquals("DATETIME", DBLock.datetimeColumnType("ASE"));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType("PostgreSQL"));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType("H2"));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType("Oracle"));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType((String) null));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType(""));

        final Connection sqlServerConn = mock(Connection.class);
        final DatabaseMetaData sqlServerMeta = mock(DatabaseMetaData.class);
        when(sqlServerConn.getMetaData()).thenReturn(sqlServerMeta);
        when(sqlServerMeta.getDatabaseProductName()).thenReturn("Microsoft SQL Server");
        assertEquals("DATETIME2", DBLock.datetimeColumnType(sqlServerConn));

        assertEquals("TIMESTAMP", DBLock.datetimeColumnType(mock(Connection.class)));

        final Connection failingConn = mock(Connection.class);
        when(failingConn.getMetaData()).thenThrow(new SQLException("metadata unavailable"));
        assertEquals("TIMESTAMP", DBLock.datetimeColumnType(failingConn));
    }

    @Test
    public void testInitializeTableUsesDialectDatetimeTypeAndWidenedHostNameColumn() throws Exception {
        for (final String[] dialect : new String[][] { { "Microsoft SQL Server", "DATETIME2" }, { "MySQL", "DATETIME(3)" }, { "PostgreSQL", "TIMESTAMP" } }) {
            final String productName = dialect[0];
            final String expectedDateType = dialect[1];
            final DataSource dataSource = mock(DataSource.class);
            final java.util.List<String> capturedDdl = new java.util.ArrayList<>();

            try (Connection real = DriverManager.getConnection("jdbc:h2:mem:")) {
                final DatabaseMetaData realMeta = real.getMetaData();
                final DatabaseMetaData overriddenMeta = (DatabaseMetaData) java.lang.reflect.Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(),
                        new Class<?>[] { DatabaseMetaData.class }, (proxy, method, args) -> {
                            if ("getDatabaseProductName".equals(method.getName())) {
                                return productName;
                            }
                            try {
                                return method.invoke(realMeta, args);
                            } catch (final java.lang.reflect.InvocationTargetException e) {
                                throw e.getTargetException();
                            }
                        });
                final Connection connection = spy(real);
                org.mockito.Mockito.doReturn(overriddenMeta).when(connection).getMetaData();
                final PreparedStatement createStmt = mock(PreparedStatement.class);
                org.mockito.Mockito.doAnswer(invocation -> {
                    capturedDdl.add(invocation.getArgument(0));
                    return createStmt;
                }).when(connection).prepareStatement(startsWith("CREATE TABLE"));
                when(dataSource.getConnection()).thenReturn(connection);

                assertThrows(IllegalStateException.class, () -> new DBLock(dataSource, "lock_table"));
            }

            assertEquals(1, capturedDdl.size(), productName);
            final String ddl = capturedDdl.get(0);
            assertTrue(ddl.contains("host_name VARCHAR(255)"), ddl);
            assertTrue(ddl.contains("expiry_time " + expectedDateType + " NOT NULL"), ddl);
            assertTrue(ddl.contains("update_time " + expectedDateType + " NOT NULL"), ddl);
            assertTrue(ddl.contains("create_time " + expectedDateType + " NOT NULL"), ddl);
        }
    }

    @Test
    public void testBoundHostNamePreservesShortAndDeterministicallyBoundsLongNames() {
        assertNull(DBLock.boundHostName(null));
        assertEquals("short-host", DBLock.boundHostName("short-host"));

        final String exact64 = "a".repeat(64);
        assertSame(exact64, DBLock.boundHostName(exact64));

        final String longHost1 = "pod-name-with-very-long-kubernetes-namespace-and-cluster-domain-node-01.internal";
        final String longHost2 = "pod-name-with-very-long-kubernetes-namespace-and-cluster-domain-node-02.internal";
        final String bounded1 = DBLock.boundHostName(longHost1);
        final String bounded2 = DBLock.boundHostName(longHost2);

        assertEquals(64, bounded1.length());
        assertEquals(64, bounded2.length());
        assertEquals(bounded1, DBLock.boundHostName(longHost1));
        assertNotEquals(bounded1, bounded2);
        assertTrue(bounded1.startsWith("pod-name-with-very-long-kubernetes-namespace-an-"));

        // Surrogate pair sitting across the 47-char prefix boundary must not be split into a lone high surrogate.
        final String withSurrogateAtBoundary = "a".repeat(46) + "\uD83D\uDE00" + "b".repeat(30);
        final String boundedSurrogate = DBLock.boundHostName(withSurrogateAtBoundary);
        assertTrue(boundedSurrogate.length() <= 64);
        final int dashIndex = boundedSurrogate.lastIndexOf('-');
        assertFalse(Character.isHighSurrogate(boundedSurrogate.charAt(dashIndex - 1)));
    }

    @Test
    void longerHostNamesEndWithAStableHash() {
        assertEquals("h".repeat(47) + "-17c0dab46c66cd1a", DBLock.boundHostName("h".repeat(100)));
    }

    @Test
    void theKeptPrefixNeverEndsInsideASurrogatePair() {
        assertEquals("h".repeat(46) + "-f617fa768fe1e3d1", DBLock.boundHostName("h".repeat(46) + "\uD83D\uDE00" + "h".repeat(40)));
    }

    @Test
    void boundHostName_keepsADeterministicSuffixWhenTheDigestIsUnavailable() {
        final String host = "worker-".repeat(12);
        try (var digests = mockStatic(MessageDigest.class)) {
            digests.when(() -> MessageDigest.getInstance("SHA-256")).thenThrow(new NoSuchAlgorithmException("unavailable"));
            final String bounded = DBLock.boundHostName(host);
            assertEquals(host.substring(0, 55) + "-" + String.format(java.util.Locale.ROOT, "%08x", host.hashCode()), bounded);
            assertEquals(64, bounded.length());
        }
    }

    // =========================================================================
    // RefreshTask & refreshLocks()
    // =========================================================================

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void refreshTaskWithAClosedOrReclaimedOwnerCancelsItselfWithoutDatabaseAccess(final boolean reclaimed) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1, 1);
        assertNotNull(fixture.lock.tryLock("abandoned", 0));

        final DBLock.RefreshTask task = new DBLock.RefreshTask(fixture.lock);
        clearInvocations(fixture.preparedStatement);
        task.run();
        verify(fixture.preparedStatement).executeUpdate();

        if (reclaimed) {
            task.clear(); // Model reclamation without depending on a GC or a scheduled delay.
        } else {
            fixture.lock.close();
        }
        clearInvocations(fixture.dataSource);

        // The scheduler can start a run before its future is published to the task.
        assertDoesNotThrow(task::run);
        final ScheduledFuture<?> scheduled = task.schedule();
        try {
            task.run();
            assertTrue(scheduled.isCancelled());
            verify(fixture.dataSource, never()).getConnection();
        } finally {
            scheduled.cancel(false);
        }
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

    @Test
    public void testRefreshLocks_RechecksOwnershipAfterWaitingForAConnection() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("released-while-waiting", 60_000L, 0L));
        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        clearInvocations(fixture.preparedStatement, fixture.connection);
        when(fixture.dataSource.getConnection()).thenAnswer(call -> {
            acquired.remove("released-while-waiting");
            return fixture.connection;
        });

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, never()).executeUpdate();
        verify(fixture.connection).close();
        assertTrue(acquired.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closeDuringRefreshBindingPreventsExecutionButStillReportsDriverErrors(final boolean driverFails) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("closing", 0));
        final LinkageError failure = new LinkageError("binding failed");
        clearInvocations(fixture.preparedStatement, fixture.connection);
        org.mockito.Mockito.doAnswer(call -> {
            setField(fixture.lock, "isClosed", true);
            if (driverFails) {
                throw failure;
            }
            return null;
        }).when(fixture.preparedStatement).setString(3, "closing");

        final var events = captureDBLockLogEvents(fixture.lock::refreshLocks);

        verify(fixture.preparedStatement).setString(3, "closing");
        verify(fixture.preparedStatement, never()).executeUpdate();
        verify(fixture.connection).close();
        assertEquals(driverFails, events.stream().anyMatch(event -> event.getThrown() == failure && event.getLevel() == org.apache.logging.log4j.Level.ERROR));
        assertEquals(driverFails, events.stream().anyMatch(event -> event.getMessage().getFormattedMessage().startsWith("Refreshed DB locks")));
    }

    @Test
    void refreshRechecksOwnershipWhileReusingTheStatement() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("first", 60_000L, 0L));
        assertNotNull(fixture.lock.tryLock("second", 60_000L, 0L));
        final Map<String, Object> acquired = targetCodePool(fixture.lock);
        final AtomicInteger bindings = new AtomicInteger();
        clearInvocations(fixture.preparedStatement);
        org.mockito.Mockito.doAnswer(call -> {
            if (bindings.incrementAndGet() == 2) {
                // A concurrent unlock removed the entry but its DELETE failed while the driver was binding the refresh.
                acquired.remove(call.getArgument(1));
            }
            return null;
        }).when(fixture.preparedStatement).setString(eq(3), anyString());

        fixture.lock.refreshLocks();

        assertEquals(2, bindings.get());
        assertEquals(1, acquired.size());
        verify(fixture.preparedStatement, times(1)).executeUpdate();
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

    // close() cancels the refresh task with interruption and releases the locks itself: a refresh failing meanwhile (such as a
    // pool failing the connection request of the interrupted thread) is not reported as a WARN "Failed to refresh DB lock"
    // for a lock that close() is releasing on purpose, and the run ends.
    @Test
    void interruptedRefreshAfterClosePreservesInterruptStatus() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("cancelled", 0));
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(call -> {
            setField(fixture.lock, "isClosed", true);
            throw new InterruptedException("cancelled by close");
        });
        try {
            fixture.lock.refreshLocks();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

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

    @Test
    void refreshLocks_respectsDisabledDebugAndWarnLogLevels() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("quiet-refresh", 60_000L, 50L));
        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(1);

        final org.apache.logging.log4j.core.Logger dbLockLogger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                .getLogger(DBLock.class);
        final org.apache.logging.log4j.Level originalLevel = dbLockLogger.getLevel();
        try {
            dbLockLogger.setLevel(org.apache.logging.log4j.Level.ERROR);
            // Hits logger.isDebugEnabled() == false after a successful refresh.
            assertDoesNotThrow(fixture.lock::refreshLocks);
            verify(fixture.preparedStatement, times(1)).executeUpdate();

            // Trigger an Exception in the outer try block of refreshLocks() with WARN disabled (logger.isWarnEnabled() == false).
            final Map<String, Object> failingPool = new LinkedHashMap<>() {
                private static final long serialVersionUID = 1L;

                @Override
                public boolean isEmpty() {
                    return false;
                }

                @Override
                public java.util.Set<Map.Entry<String, Object>> entrySet() {
                    throw new IllegalStateException("pool iteration failed");
                }
            };
            setField(fixture.lock, "targetCodePool", failingPool);
            assertDoesNotThrow(fixture.lock::refreshLocks);
        } finally {
            dbLockLogger.setLevel(originalLevel);
        }
    }

    @Test
    void refreshLocks_negativeUpdatedRowsDoesNotOverwriteRenewalTime() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("neg-count", 60_000L, 50L));
        final Object info = targetCodePool(fixture.lock).get("neg-count");
        final var updatedAtField = info.getClass().getDeclaredField("updatedAt");
        updatedAtField.setAccessible(true);
        final long beforeUpdatedAt = updatedAtField.getLong(info);

        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(-1);

        fixture.lock.refreshLocks();

        verify(fixture.preparedStatement, times(1)).executeUpdate();
        assertEquals(beforeUpdatedAt, updatedAtField.getLong(info), "negative update count must not overwrite updatedAt");
        assertTrue(targetCodePool(fixture.lock).containsKey("neg-count"));
    }

    @Test
    void tryLock_errorDuringAcquisitionPropagatesImmediatelyWithoutRetry() throws Exception {
        final LockFixture fixture = newLockFixture();
        final AssertionError driverError = new AssertionError("fatal driver error");
        when(fixture.dataSource.getConnection()).thenThrow(driverError);

        final AssertionError thrown = assertThrows(AssertionError.class, () -> fixture.lock.tryLock("err-target", 60_000L, 5_000L));
        assertSame(driverError, thrown);
        verify(fixture.dataSource, times(1)).getConnection();
    }

    @Tag("integration")
    @Test
    void refreshLocks_warningError_doesNotSkipTheNextRow() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        try (DBLock lock = fixture.lock) {
            assertNotNull(lock.tryLock("first", 0));
            assertNotNull(lock.tryLock("second", 0));
            clearInvocations(fixture.preparedStatement);
            when(fixture.preparedStatement.executeUpdate()).thenThrow(new SQLException("refresh")).thenReturn(1);
            final AtomicInteger failures = new AtomicInteger();
            withLoggerThrowingErrorOn(DBLock.class, "Failed to refresh DB lock", failures, () -> new AssertionError("log"), lock::refreshLocks);
            assertEquals(1, failures.get());
            verify(fixture.preparedStatement, times(2)).executeUpdate();
        }
    }

    @ParameterizedTest
    @CsvSource({ "Refreshed DB locks, 1", "DB lock, 2" })
    void failedRefreshLoggingDoesNotCancelLaterRefreshes(final String message, final int expectedFailures) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        final AtomicInteger failures = new AtomicInteger();
        try (DBLock lock = fixture.lock) {
            assertNotNull(lock.tryLock("logging", 0));
            clearInvocations(fixture.preparedStatement);
            // Fail the summary alone or both the summary and its warning. A leaked failure would cancel later refreshes.
            FailingLogAppender.withLoggerFailingOn(DBLock.class, message, failures, lock::refreshLocks);
            assertEquals(expectedFailures, failures.get());
            lock.refreshLocks();
            verify(fixture.preparedStatement, times(2)).executeUpdate();
            assertTrue(targetCodePool(lock).containsKey("logging"));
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loggingFailureOnOneRowDoesNotSkipTheNextRow(final boolean closing) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("first", 0));
        assertNotNull(fixture.lock.tryLock("second", 0));
        clearInvocations(fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenThrow(new SQLException("one row failed")).thenReturn(1);
        final AtomicInteger failures = new AtomicInteger();

        FailingLogAppender.withLoggerFailingOn(DBLock.class, closing ? "Failed to release DB lock" : "Failed to refresh DB lock", failures,
                closing ? fixture.lock::close : fixture.lock::refreshLocks);

        assertEquals(1, failures.get());
        verify(fixture.preparedStatement, times(2)).executeUpdate();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void undeclaredStatementFailureDiscardsTheConnectionBeforeTheNextRow(final boolean closing) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        assertNotNull(fixture.lock.tryLock("first", 0));
        assertNotNull(fixture.lock.tryLock("second", 0));
        clearInvocations(fixture.dataSource, fixture.connection, fixture.preparedStatement);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(call -> {
            throw new java.io.IOException("broken connection");
        }).thenReturn(1);

        if (closing) {
            fixture.lock.close();
        } else {
            fixture.lock.refreshLocks();
        }

        verify(fixture.dataSource, times(2)).getConnection();
        verify(fixture.preparedStatement, times(2)).close();
        verify(fixture.connection, times(2)).close();
    }

    // =========================================================================
    // tryLock() — Acquisition, Timeout, Expiry Clamp, Timing & Races
    // =========================================================================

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
        // Capped at a year-9999 instant that common date/time columns can store.
        assertEquals(DBLock.MAX_EXPIRY_TIME_MILLIS, expiryCaptor.getValue().getTime());
    }

    @Tag("integration")
    @Test
    void longMaxLiveTimeAcquiresOnDatabaseLimitedToYear9999() throws Exception {
        final DataSource database = hsqldb();

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(database, "expiry_locks")) {
            final String code = lock.tryLock("resource", Long.MAX_VALUE, 0L);
            assertNotNull(code, "A lease without a practical time limit must be stored, not rejected by the database");

            try (Statement stmt = observer.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT expiry_time FROM expiry_locks WHERE target = 'resource'")) {
                assertTrue(rows.next());
                final LocalDateTime expiry = rows.getTimestamp(1).toLocalDateTime();
                assertTrue(expiry.getYear() <= 9999, "expiry=" + expiry);
                assertTrue(expiry.getYear() >= 9999, "a clamped expiry must stay far in the future: " + expiry);
            }

            assertTrue(lock.unlock("resource", code));
        }
    }

    @Tag("integration")
    @Test
    void clampedLeaseIsRenewedAndStillReleasable() throws Exception {
        final DataSource database = hsqldb();

        try (Connection observer = database.getConnection();
             DBLock lock = new DBLock(database, "renew_locks")) {
            final String code = lock.tryLock("resource", Long.MAX_VALUE - 1, 0L);
            assertNotNull(code);

            // refreshLocks() logs and swallows a failed UPDATE, so the row surviving proves nothing: age the row first and
            // require the refresh to have rewritten both columns.
            try (PreparedStatement stmt = observer.prepareStatement(
                    "UPDATE renew_locks SET update_time = TIMESTAMP '2000-01-01 00:00:00', expiry_time = TIMESTAMP '2000-01-02 00:00:00' WHERE code = ?")) {
                stmt.setString(1, code);
                assertEquals(1, stmt.executeUpdate());
            }

            final long beforeRefresh = System.currentTimeMillis();
            lock.refreshLocks();

            try (PreparedStatement stmt = observer.prepareStatement("SELECT update_time, expiry_time FROM renew_locks WHERE code = ?")) {
                stmt.setString(1, code);

                try (ResultSet rows = stmt.executeQuery()) {
                    assertTrue(rows.next(), "the renewal must keep the row");
                    final Timestamp updateTime = rows.getTimestamp(1);
                    final Timestamp expiryTime = rows.getTimestamp(2);

                    // Allow for a coarse clock or column precision.
                    assertTrue(updateTime.getTime() >= beforeRefresh - 1_000L, "the refresh UPDATE must have run: update_time=" + updateTime);
                    assertEquals(DBLock.MAX_EXPIRY_TIME_MILLIS, expiryTime.getTime(), "the renewed expiry must be clamped to 9999-12-31: " + expiryTime);
                    assertFalse(rows.next());
                }
            }

            assertTrue(lock.unlock("resource", code));
        }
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

    @Tag("integration")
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

    // The unique constraint on target is how a held lock is detected, so the duplicate-key failure of the INSERT is the
    // ordinary outcome of contention, not a failed acquisition to report with a warning and a stack trace.
    @Test
    void tryLock_targetHeldByAnotherOwner_isNotReportedAsAFailure() throws Exception {
        final JdbcDataSource database = newDatabase("held_quiet");

        try (Connection keepAlive = database.getConnection();
             DBLock lock = new DBLock(database, "held_quiet_locks")) {
            insertForeignLock(keepAlive, "held_quiet_locks", "resource", System.currentTimeMillis() + 60_000L);

            final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(() -> assertNull(lock.tryLock("resource", 60_000L, 0L)));

            assertTrue(events.stream().noneMatch(e -> e.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)), events::toString);
            assertTrue(events.stream().noneMatch(e -> e.getThrown() != null), events::toString);
            assertTrue(events.stream()
                    .anyMatch(e -> e.getLevel() == org.apache.logging.log4j.Level.DEBUG
                            && e.getMessage().getFormattedMessage().startsWith("DB lock was not acquired(target=resource)")),
                    events::toString);
        }
    }

    // PostgreSQL and SQL Server report a duplicate key without a specific exception type. SQLState 23000 covers every kind of
    // constraint, so the vendor code decides: MySQL/MariaDB, SQL Server, Oracle, SAP HANA, Informix, Sybase, Firebird.
    @ParameterizedTest
    @CsvSource({ "23505, 0", "23505, 7", "23000, 1062", "23000, 1586", "23000, 2601", "23000, 2627", "23000, 1", "23000, 301", "23000, -239", "23000, -268",
            "23000, 1022", "23000, 2615", "23000, 2626", "23000, 335544665", "23000, 335544349" })
    void tryLock_duplicateKeyReportedBySqlStateOrVendorCode_isNotReportedAsAFailure(final String sqlState, final int vendorCode) throws Exception {
        final LockFixture fixture = newLockFixture();
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(new SQLException("duplicate key", sqlState, vendorCode));

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(() -> assertNull(fixture.lock.tryLock("held", 0L)));

        assertTrue(events.stream().noneMatch(e -> e.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)), events::toString);
        assertTrue(events.stream().noneMatch(e -> e.getThrown() != null), events::toString);
    }

    // Another constraint of a hand-made lock table rejects every acquisition; hiding that would leave the caller without a
    // hint. H2 reports it with the same exception type as a duplicate key, and a missing foreign-key parent as 23506. MySQL
    // (1048, 1452), SQL Server (515, 547) and Oracle (1400, 2290, 2291) also use the SQLState of a duplicate key.
    @ParameterizedTest
    @CsvSource(value = { "23502, 0", "23503, 0", "23506, 0", "23513, 0", "23514, 0", "23000, 1048", "23000, 1452", "23000, 515", "23000, 547", "23000, 1400",
            "23000, 2290", "23000, 2291", "23000, 0", "NULL, 0" }, nullValues = "NULL")
    void tryLock_insertRejectedByAnotherConstraint_isStillWarned(final String sqlState, final int vendorCode) throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException rejection = new java.sql.SQLIntegrityConstraintViolationException("rejected by another constraint", sqlState, vendorCode);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(rejection);

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(() -> assertNull(fixture.lock.tryLock("rejected", 0L)));

        assertTrue(events.stream().anyMatch(e -> e.getLevel() == org.apache.logging.log4j.Level.WARN && e.getThrown() == rejection), events::toString);
    }

    // The outcome is explained by the last attempt: once an attempt reaches the database and finds the target held, the
    // failure of an earlier attempt is not the reason the lock was not acquired.
    @Test
    void tryLock_targetHeldAfterAnEarlierFailure_isNotReportedAsAFailure() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException unavailable = new SQLException("connection reset", "08006");
        final AtomicInteger updates = new AtomicInteger();
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(call -> {
            final int update = updates.incrementAndGet();

            if (update % 2 == 1) {
                return 0; // the expired-row cleanup of each attempt
            }

            throw update == 2 ? unavailable : new SQLException("duplicate key", "23505");
        });

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(
                () -> assertNull(fixture.lock.tryLock("held-later", 60_000L, 200L, 1L)));

        assertTrue(updates.get() >= 4, "the held target is found on a later attempt: " + updates.get());
        assertTrue(events.stream().anyMatch(e -> e.getThrown() == unavailable && e.getLevel() == org.apache.logging.log4j.Level.DEBUG), events::toString);
        assertTrue(events.stream().noneMatch(e -> e.getLevel().isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)), events::toString);
    }

    // A failure that says nothing about the target being held is still reported.
    @Test
    void tryLock_failureOtherThanAHeldTarget_isStillWarned() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException unavailable = new SQLException("connection reset", "08006");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(unavailable);

        final List<org.apache.logging.log4j.core.LogEvent> events = captureDBLockLogEvents(() -> assertNull(fixture.lock.tryLock("unavailable", 0L)));

        assertTrue(events.stream()
                .anyMatch(e -> e.getLevel() == org.apache.logging.log4j.Level.WARN && e.getThrown() == unavailable
                        && e.getMessage().getFormattedMessage().startsWith("Failed to acquire DB lock(target=unavailable)")),
                events::toString);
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

    // removeExpiredLock throws â†’ catch at L450 entered, lock still proceeds (L450)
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

    @Tag("integration")
    @Test
    void lockTimestampsAreSampledAfterPreparingEachStatement() throws Exception {
        final long start = System.currentTimeMillis() - 2_000L;
        final AtomicInteger prepared = new AtomicInteger();
        final LockFixture fixture = newLockFixture(() -> start + prepared.get() * 1_000L, 0, 1);
        when(fixture.connection.prepareStatement(anyString())).thenAnswer(call -> {
            prepared.incrementAndGet();
            return fixture.preparedStatement;
        });

        // Advance a simulated clock during each prepare, without relying on sleep or the scheduler.
        try {
            assertNotNull(fixture.lock.tryLock("slow-prepare", 0));
        } finally {
            fixture.lock.close();
        }
        verify(fixture.preparedStatement).setTimestamp(2, new Timestamp(start + 1_000L));
        verify(fixture.preparedStatement).setTimestamp(6, new Timestamp(start + 2_000L));
    }

    // lockSQL throws on first attempt then succeeds on retry â†’ L474, L478, L482 (retryInterval > 0)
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

    // Lock: exception during acquire, timeout expires, covering L522-L523
    @Test
    public void testTryLock_ExceptionThenTimeoutReturnsNull() throws Exception {
        final LockFixture fixture = newLockFixture(0);
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(new RuntimeException("lock failed")).thenReturn(0);

        final String code = fixture.lock.tryLock("resource-exc-timeout", 200L, 1L, 0L);

        assertNull(code);
    }

    // Pre-interrupt the thread to exercise cancellation without relying on the timing of the retry wait.
    @Test
    public void testTryLock_InterruptedDuringSleep_ReturnsNullAndPreservesInterruptFlag() throws Exception {
        // Both statements update zero rows so the acquisition reaches the retry wait.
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

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void driverInterruptionCancelsAcquisitionWithoutAnotherInsert(final boolean duringCleanup) throws Exception {
        final LockFixture fixture = newLockFixture();
        final org.mockito.stubbing.Answer<Integer> interrupt = call -> {
            throw new InterruptedException("driver wait cancelled");
        };
        if (duringCleanup) {
            when(fixture.preparedStatement.executeUpdate()).thenAnswer(interrupt).thenReturn(1);
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenAnswer(interrupt).thenReturn(1);
        }

        try {
            assertNull(fixture.lock.tryLock("interrupted", 5_000));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(fixture.dataSource).getConnection();
        verify(fixture.connection).close();
        verify(fixture.preparedStatement, times(duringCleanup ? 1 : 2)).executeUpdate();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "true,true", "true,false", "false,true", "false,false" })
    void cancellationWhileBindingStopsBeforeTheUpdate(final boolean inserting, final boolean interrupt) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        org.mockito.Mockito.doAnswer(call -> {
            if (interrupt) {
                Thread.currentThread().interrupt();
            } else {
                fixture.lock.close();
            }
            return null;
        }).when(fixture.preparedStatement).setTimestamp(eq(inserting ? 7 : 3), any(Timestamp.class));

        try {
            if (interrupt) {
                assertNull(fixture.lock.tryLock("cancelled", 0));
                assertTrue(Thread.currentThread().isInterrupted());
            } else {
                assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("cancelled", 0));
            }
        } finally {
            Thread.interrupted();
            fixture.lock.close();
        }
        verify(fixture.preparedStatement, times(inserting ? 1 : 0)).executeUpdate();
        verify(fixture.preparedStatement, times(inserting ? 2 : 1)).close();
        verify(fixture.connection).close();
    }

    @Test
    void interruptionAfterInsertPreservesTheReleaseCode() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        org.mockito.Mockito.doAnswer(call -> {
            throw new InterruptedException("interrupted returning the connection");
        }).doNothing().when(fixture.connection).close();

        final String code;
        try {
            code = fixture.lock.tryLock("committed", 0);
            assertNotNull(code);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        assertTrue(fixture.lock.unlock("committed", code));
        verify(fixture.connection).prepareStatement(LOCK_SQL);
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

        // Holding the dedicated registrationLock monitor used by tryLock() registration and close()
        // lets the test deterministically pause a successful INSERT at the acquisition/close linearization point.
        final Field registrationLockField = DBLock.class.getDeclaredField("registrationLock");
        registrationLockField.setAccessible(true);
        final Object registrationLock = registrationLockField.get(fixture.lock);
        synchronized (registrationLock) {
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

    // A caller can be waiting for a pool connection or finishing cleanup when close() returns.
    @ParameterizedTest
    @ValueSource(strings = { "borrow", "delete", "failedDelete", "secondBorrow" })
    void closeBeforeInsertDoesNotCreateAnUnregisteredLease(final String stage) throws Exception {
        final LockFixture fixture = newLockFixture();
        if ("borrow".equals(stage) || "secondBorrow".equals(stage)) {
            final boolean retry = "secondBorrow".equals(stage);
            if (retry) {
                when(fixture.preparedStatement.executeUpdate()).thenThrow(new SQLException("cleanup failed")).thenReturn(1);
            }
            final AtomicInteger borrows = new AtomicInteger();
            when(fixture.dataSource.getConnection()).thenAnswer(call -> {
                if (borrows.incrementAndGet() == (retry ? 2 : 1)) {
                    fixture.lock.close();
                }
                return fixture.connection;
            });
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenAnswer(call -> {
                fixture.lock.close();
                if ("failedDelete".equals(stage)) {
                    throw new SQLException("cleanup failed");
                }
                return 0;
            }).thenReturn(1);
        }

        assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("closed", 0));
        verify(fixture.dataSource, times("secondBorrow".equals(stage) ? 2 : 1)).getConnection();
        verify(fixture.connection, times("secondBorrow".equals(stage) ? 2 : 1)).close();
        verify(fixture.connection, never()).prepareStatement(LOCK_SQL);
        verify(fixture.preparedStatement, times("borrow".equals(stage) ? 0 : 1)).executeUpdate();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    @Test
    void interruptedReleaseAfterConcurrentClosePreservesCancellation() throws Exception {
        final LockFixture fixture = newLockFixture();
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenAnswer(call -> {
            fixture.lock.close();
            return 1;
        }).thenAnswer(call -> {
            throw new InterruptedException("release interrupted");
        });

        try {
            assertThrows(IllegalStateException.class, () -> fixture.lock.tryLock("closed", 0));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(fixture.connection).prepareStatement(UNLOCK_SQL);
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    @Test
    void aFailedContenderCannotInvalidateACommittedLease() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            final Future<String> delayed = AcquisitionRaceFixture.pauseAfterInsert(60_000L);
            final String committed = AcquisitionRaceFixture.currentCode();
            assertNotNull(committed);
            assertNull(AcquisitionRaceFixture.lock.tryLock("resource", 0L));
            AcquisitionRaceFixture.resume.countDown();

            assertEquals(committed, delayed.get(10, TimeUnit.SECONDS));
            assertTrue(AcquisitionRaceFixture.lock.unlock("resource", committed));
        }
    }

    @Test
    void blockedAcquisitionLeavesOtherTargetsAndCloseIndependent() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            final Future<String> delayed = AcquisitionRaceFixture.pauseAttempt(AcquisitionRacePause.BEFORE_CONNECTION, 60_000L);
            assertNull(AcquisitionRaceFixture.lock.tryLock("resource", 0L));
            assertNotNull(AcquisitionRaceFixture.lock.tryLock("another", 0L));
            AcquisitionRaceFixture.lock.close();

            assertFalse(delayed.isDone());
            AcquisitionRaceFixture.resume.countDown();
            assertInstanceOf(IllegalStateException.class, assertThrows(ExecutionException.class, () -> delayed.get(10, TimeUnit.SECONDS)).getCause());
            assertNull(AcquisitionRaceFixture.currentCode());
        }
    }

    @Test
    void delayedConnectionReturnCannotOverwriteAReplacementLease() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            // Begin with a stale local owner. A successful acquisition must replace it.
            final String prior = AcquisitionRaceFixture.lock.tryLock("resource", 0L);
            assertNotNull(prior);
            AcquisitionRaceFixture.expireLease();

            final Future<String> delayed = AcquisitionRaceFixture.pauseAfterInsert(60_000L);
            final String first = AcquisitionRaceFixture.currentCode();
            assertNotNull(first);
            assertNotEquals(prior, first);
            AcquisitionRaceFixture.expireLease();

            // A second caller reclaims the committed row while the first is returning its connection.
            final String replacement = AcquisitionRaceFixture.lock.tryLock("resource", 0L);
            assertNotNull(replacement);
            assertNotEquals(first, replacement);

            AcquisitionRaceFixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS), "a caller that lost its lease must not receive an obsolete code");
            assertEquals(replacement, AcquisitionRaceFixture.currentCode());
            AcquisitionRaceFixture.expireLease();
            AcquisitionRaceFixture.lock.refreshLocks();
            assertEquals(1,
                    JdbcUtil.prepareQuery(AcquisitionRaceFixture.observer, "SELECT COUNT(*) FROM acquisition_locks WHERE expiry_time > CURRENT_TIMESTAMP")
                            .queryForInt()
                            .orElse(-1));

            AcquisitionRaceFixture.lock.close();
            assertNull(AcquisitionRaceFixture.currentCode(), "close must release the replacement lease");
        }
    }

    @Test
    void deletingAnExpiredLeaseInvalidatesItsCodeEvenWhenTheReplacementInsertFails() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            final Future<String> delayed = AcquisitionRaceFixture.pauseAfterInsert(60_000L);
            AcquisitionRaceFixture.expireLease();
            // The old row satisfies the constraint. The DELETE will succeed and the new INSERT will fail.
            JdbcUtil.executeUpdate(AcquisitionRaceFixture.observer,
                    "ALTER TABLE acquisition_locks ADD CONSTRAINT reject_new CHECK (expiry_time < TIMESTAMP '2001-01-01 00:00:00')");

            assertNull(AcquisitionRaceFixture.lock.tryLock("resource", 0L));
            assertNull(AcquisitionRaceFixture.currentCode());
            AcquisitionRaceFixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS), "the expired row is already gone");
        }
    }

    @Test
    void replacementReleasedBeforeFirstCallerReturnsStillInvalidatesItsCode() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            final Future<String> delayed = AcquisitionRaceFixture.pauseAfterInsert(60_000L);
            AcquisitionRaceFixture.expireLease();

            final String replacement = AcquisitionRaceFixture.lock.tryLock("resource", 0L);
            assertNotNull(replacement);
            assertTrue(AcquisitionRaceFixture.lock.unlock("resource", replacement));

            AcquisitionRaceFixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS));
            assertNull(AcquisitionRaceFixture.currentCode());
        }
    }

    @Test
    void leaseExpiredWhileReturningTheConnectionIsNotPublished() throws Exception {
        try (AcquisitionRaceFixture AcquisitionRaceFixture = new AcquisitionRaceFixture()) {
            final Future<String> delayed = AcquisitionRaceFixture.pauseAfterInsert(1L);
            // The row has already been inserted with a 1 ms lease. Only a lower bound matters here.
            Thread.sleep(25L);
            AcquisitionRaceFixture.resume.countDown();
            assertNull(delayed.get(10, TimeUnit.SECONDS));
            assertNull(AcquisitionRaceFixture.currentCode());
            assertNotNull(AcquisitionRaceFixture.lock.tryLock("resource", 0L));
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

            // Start tryLock("b") and AcquisitionRacePause right after its INSERT succeeds, before registration.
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

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void tryLock_undeliverableCode_stopsRenewalAndReleasesTheRow(final boolean releaseFails) throws Exception {
        final LockFixture fixture = newLockFixture();
        final AssertionError diagnostic = new AssertionError("acquired");
        final SQLException release = new SQLException("release");
        if (releaseFails) {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(release);
        }

        try (DBLock lock = fixture.lock) {
            withLoggerThrowingErrorOn(DBLock.class, "Acquired DB lock", new AtomicInteger(), () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> lock.tryLock("pending", 0))));
            assertTrue(targetCodePool(lock).isEmpty());
            verify(fixture.connection).prepareStatement(UNLOCK_SQL);
            assertEquals(releaseFails ? List.of(release) : List.of(), List.of(diagnostic.getSuppressed()));
            lock.refreshLocks();
            verify(fixture.preparedStatement, times(3)).executeUpdate();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void tryLock_vmErrorDuringCleanup_preservesTheEarlierError(final boolean insertCommitted) throws Exception {
        final LockFixture fixture = newLockFixture();
        final LinkageError earlier = new LinkageError("driver failure");
        final StackOverflowError fatal = new StackOverflowError("cleanup failure");
        if (insertCommitted) {
            // Returning the INSERT's connection fails, then deleting the undelivered lease fails.
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(fatal);
            doThrow(earlier).doNothing().when(fixture.connection).close();
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(earlier);
            doThrow(fatal).when(fixture.connection).close();
        }

        try (DBLock lock = fixture.lock) {
            assertSame(fatal, assertThrows(StackOverflowError.class, () -> lock.tryLock("resource", 0)));
            assertEquals(List.of(earlier), List.of(fatal.getSuppressed()));
            assertTrue(targetCodePool(lock).isEmpty());
            verify(fixture.connection, times(insertCommitted ? 2 : 1)).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void closeErrorIsNeverRetriedAfterAnOrdinaryLockFailure(final boolean duringInsert) throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException execution = new SQLException("failed update");
        final LinkageError closing = new LinkageError("connection close failed");
        if (duringInsert) {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(execution);
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(execution);
        }
        doThrow(closing).when(fixture.connection).close();

        assertSame(closing, assertThrows(LinkageError.class, () -> fixture.lock.tryLock("resource", 1_000)));
        assertEquals(List.of(execution), List.of(closing.getSuppressed()));
        verify(fixture.dataSource).getConnection();
        verify(fixture.connection).close();
    }

    @Test
    void closeErrorAfterFailedConnectionSetupStopsAcquisition() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException setup = new SQLException("setup failed");
        final LinkageError closing = new LinkageError("close failed");
        when(fixture.connection.getAutoCommit()).thenThrow(setup).thenReturn(true);
        doThrow(closing).doNothing().when(fixture.connection).close();

        assertSame(closing, assertThrows(LinkageError.class, () -> fixture.lock.tryLock("setup", 0)));
        assertEquals(List.of(setup), List.of(closing.getSuppressed()));
        verify(fixture.dataSource).getConnection();
        verify(fixture.connection).close();
        verify(fixture.connection, never()).prepareStatement(anyString());
    }

    @Test
    void failedConnectionCloseAfterCommittedInsertDoesNotBlockTheNextAttempt() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1, 0, 1, 1);
        final LinkageError closing = new LinkageError("connection close failed");
        doThrow(closing).doNothing().when(fixture.connection).close();

        assertSame(closing, assertThrows(LinkageError.class, () -> fixture.lock.tryLock("resource", 0)));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        verify(fixture.connection).prepareStatement(UNLOCK_SQL);
        final String code = fixture.lock.tryLock("resource", 0);
        assertNotNull(code);
        assertTrue(fixture.lock.unlock("resource", code));
        verify(fixture.connection, times(4)).close();
    }

    @Test
    void failureReleasingAnUndeliveredLockIsSuppressedOnTheCleanupError() throws Exception {
        final LockFixture fixture = newLockFixture();
        final LinkageError closing = new LinkageError("connection close failed");
        final SQLException release = new SQLException("could not release");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(release);
        doThrow(closing).doNothing().when(fixture.connection).close();

        assertSame(closing, assertThrows(LinkageError.class, () -> fixture.lock.tryLock("resource", 1_000L)));
        assertEquals(List.of(release), List.of(closing.getSuppressed()));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        verify(fixture.connection, times(2)).close();
    }

    // The INSERT is committed, then an ordinary exception (here from SQL logging) prevents delivery of the code. If deleting
    // that row fails with an Error, the Error is thrown with the exception suppressed, and the acquisition is not retried.
    @Test
    void releaseErrorAfterCommittedInsertReplacesAnOrdinaryFailureAndStopsRetrying() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException logging = new SQLException("SQL logging failed after the INSERT");
        final NoClassDefFoundError release = new NoClassDefFoundError("driver class unloaded");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(release);

        try (var jdbc = mockStatic(JdbcUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            jdbc.when(() -> JdbcUtil.executeUpdateWithCount(any(PreparedStatement.class), any())).thenAnswer(invocation -> {
                final Object result = invocation.callRealMethod();
                // Only the INSERT reports its execution to DBLock's InsertExecution.
                if ("InsertExecution".equals(invocation.getArgument(1).getClass().getSimpleName())) {
                    throw logging;
                }
                return result;
            });

            assertSame(release, assertThrows(NoClassDefFoundError.class, () -> fixture.lock.tryLock("resource", 60_000L, 1_000L, 0L)));
        }

        assertEquals(List.of(logging), List.of(release.getSuppressed()));
        assertEquals(0, logging.getSuppressed().length);
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        // Expired-row cleanup, INSERT and the failed release only: no second attempt.
        verify(fixture.preparedStatement, times(3)).executeUpdate();
        verify(fixture.connection, times(2)).close();
    }

    // The code is registered, then an ordinary exception prevents its delivery. A release Error is thrown in its place as well.
    @Test
    void releaseErrorAfterRegistrationReplacesAnOrdinaryDeliveryFailure() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<DBLock> lockRef = new java.util.concurrent.atomic.AtomicReference<>();
        final IllegalStateException delivery = new IllegalStateException("clock failed after registration");
        // Fail the clock read that rechecks the registered lease before the code is returned.
        final LockFixture fixture = newLockFixture(() -> {
            final DBLock lock = lockRef.get();
            final boolean registered;
            try {
                registered = lock != null && !targetCodePool(lock).isEmpty();
            } catch (final Exception e) {
                throw new AssertionError(e);
            }
            if (registered) {
                throw delivery;
            }
            return System.currentTimeMillis();
        });
        lockRef.set(fixture.lock);
        final NoClassDefFoundError release = new NoClassDefFoundError("driver class unloaded");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(release);

        assertSame(release, assertThrows(NoClassDefFoundError.class, () -> fixture.lock.tryLock("resource", 60_000L, 1_000L, 0L)));
        assertEquals(List.of(delivery), List.of(release.getSuppressed()));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        verify(fixture.preparedStatement, times(3)).executeUpdate();
    }

    @Test
    void removeExpiredLock_appenderError_keepsOriginalSqlFailure() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException expiredFailure = new SQLException("expired delete failed");
        final AssertionError diagnostic = new AssertionError("log");
        when(fixture.preparedStatement.executeUpdate()).thenThrow(expiredFailure).thenReturn(1);

        try (DBLock lock = fixture.lock) {
            withLoggerThrowingErrorOn(DBLock.class, "Failed to remove expired DB lock", new AtomicInteger(), () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> lock.tryLock("expired", 0))));
        }
        assertEquals(List.of(expiredFailure), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void tryLock_attemptDebugAppenderError_keepsOriginalSqlFailure() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException insertFailure = new SQLException("insert failed");
        final AssertionError diagnostic = new AssertionError("log");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(insertFailure);

        try (DBLock lock = fixture.lock) {
            withLoggerThrowingErrorOn(DBLock.class, "attempt=", new AtomicInteger(), () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> lock.tryLock("retry", 0))));
        }
        assertEquals(List.of(insertFailure), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void tryLock_timeoutWarnAppenderError_keepsOriginalSqlFailure() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException insertFailure = new SQLException("timeout insert failed");
        final AssertionError diagnostic = new AssertionError("log");
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(insertFailure);

        try (DBLock lock = fixture.lock) {
            withLoggerThrowingErrorOn(DBLock.class, "within timeout=", new AtomicInteger(), () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> lock.tryLock("timeout", 0))));
        }
        assertEquals(List.of(insertFailure), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void tryLock_unregisteredCleanupAppenderError_keepsOriginalSqlFailure() throws Exception {
        final long[] clock = { 10_000L, 10_000L, 10_000L, 50_000L };
        final AtomicInteger clockIndex = new AtomicInteger();
        final SQLException cleanupFailure = new SQLException("unregistered delete failed");
        final AssertionError diagnostic = new AssertionError("log");

        final LockFixture fixture = newLockFixture(() -> {
            final int idx = clockIndex.getAndIncrement();
            return idx < clock.length ? clock[idx] : clock[clock.length - 1];
        });
        // 1) expired-row delete, 2) insert succeeds, 3) release unregistered row fails
        when(fixture.preparedStatement.executeUpdate()).thenReturn(0, 1).thenThrow(cleanupFailure);

        try (DBLock lock = fixture.lock) {
            withLoggerThrowingErrorOn(DBLock.class, "Failed to remove unregistered DB lock", new AtomicInteger(), () -> diagnostic,
                    () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> lock.tryLock("expired-before-register", 5_000L, 0L))));
        }
        assertEquals(List.of(cleanupFailure), List.of(diagnostic.getSuppressed()));
    }

    @ParameterizedTest(name = "error during {0}")
    @ValueSource(strings = { "expire", "insert", "release" })
    void lockStatementErrorSurvivesConnectionCloseError(final String operation) throws Exception {
        final LockFixture fixture = newLockFixture();
        final LinkageError execution = new LinkageError("statement failed");
        final LinkageError closing = new LinkageError("connection close failed");
        final boolean release = "release".equals(operation);

        if ("insert".equals(operation)) {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(execution);
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(execution);
        }
        doThrow(closing).when(fixture.connection).close();

        final LinkageError thrown = assertThrows(LinkageError.class, () -> {
            if (release) {
                fixture.lock.unlock("resource", "code");
            } else {
                fixture.lock.tryLock("resource", 0);
            }
        });
        assertSame(execution, thrown);
        assertEquals(List.of(closing), List.of(thrown.getSuppressed()));
        verify(fixture.connection).close();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cleanupDiagnosticCannotMaskLockExecutionFailure(final boolean release) throws Exception {
        final LockFixture fixture = newLockFixture();
        final InternalError execution = new InternalError("execution");
        final SQLException close = new SQLException("close");
        final Throwable diagnostic = new Throwable("undeclared appender failure");
        if (release) {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(execution);
        } else {
            when(fixture.preparedStatement.executeUpdate()).thenReturn(0).thenThrow(execution);
        }
        doThrow(close).when(fixture.connection).close();

        try (DBLock lock = fixture.lock;
             var jdbc = mockStatic(JdbcUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            // Deliver the appender's throwable at the logging boundary, before Log4j can wrap it.
            final AtomicInteger failures = new AtomicInteger();
            jdbc.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenAnswer(invocation -> {
                invocation.callRealMethod();
                if (failures.getAndSet(0) > 0) {
                    throw diagnostic;
                }
                return null;
            });
            FailingLogAppender.withAppender(JdbcUtil.class, "Failed to close Connection", failures, () -> {
            }, () -> assertSame(execution, assertThrows(InternalError.class, () -> {
                if (release) {
                    lock.unlock("resource", "code");
                } else {
                    lock.tryLock("resource", 0);
                }
            })));
        }
        assertEquals(List.of(diagnostic), List.of(execution.getSuppressed()));
        assertEquals(List.of(close), List.of(diagnostic.getSuppressed()));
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

    @ParameterizedTest
    @ValueSource(strings = { "Acquired DB lock", "Released DB lock", "Closing DBLock", "Closed DBLock" })
    void loggingFailureCannotHideOwnershipOrPreventClose(final String message) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1, 0, 1, 1);
        final AtomicInteger failures = new AtomicInteger();

        FailingLogAppender.withLoggerFailingOn(DBLock.class, message, failures, () -> {
            try (DBLock lock = fixture.lock) {
                final String code = lock.tryLock("explicit-release", 0);
                assertNotNull(code);
                assertTrue(lock.unlock("explicit-release", code));
                assertNotNull(lock.tryLock("release-on-close", 0));
            }
        });

        assertTrue(failures.get() > 0);
        verify(fixture.scheduledFuture).cancel(true);
        verify(fixture.connection, times(2)).prepareStatement(UNLOCK_SQL);
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    // =========================================================================
    // unlock()
    // =========================================================================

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

    // Unlock: wrong code â€” lockInfo exists but code mismatch, covering L576 branch, L580 false, L593
    @Test
    public void testUnlock_WrongCode() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0);
        final String code = fixture.lock.tryLock("resource-wrong-code", 200L, 50L, 0L);

        assertNotNull(code);
        final boolean unlocked = fixture.lock.unlock("resource-wrong-code", "wrong-code");

        assertFalse(unlocked);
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
    void loggingFailureCannotReplaceTheReleaseFailure() throws Exception {
        final LockFixture fixture = newLockFixture();
        final SQLException failure = new SQLException("delete failed");
        when(fixture.preparedStatement.executeUpdate()).thenThrow(failure);
        final AtomicInteger failures = new AtomicInteger();

        FailingLogAppender.withLoggerFailingOn(DBLock.class, "Failed to release DB lock", failures,
                () -> assertSame(failure, assertThrows(UncheckedSQLException.class, () -> fixture.lock.unlock("target", "code")).getCause()));

        assertEquals(1, failures.get());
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
    void undeclaredSetupFailureClosesTheConnectionAndPreservesBothFailures() throws Exception {
        final LockFixture fixture = newLockFixture();
        final java.io.IOException failure = new java.io.IOException("pool setup failed");
        final InterruptedException closeFailure = new InterruptedException("pool close interrupted");
        when(fixture.connection.getAutoCommit()).thenAnswer(call -> {
            throw failure;
        });
        org.mockito.Mockito.doAnswer(call -> {
            throw closeFailure;
        }).when(fixture.connection).close();

        try {
            assertSame(failure, assertThrows(java.io.IOException.class, () -> fixture.lock.unlock("target", "code")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(fixture.connection).close();
        assertEquals(List.of(closeFailure), List.of(failure.getSuppressed()));
    }

    // =========================================================================
    // close()
    // =========================================================================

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
    public void testClose_AlreadyClosed() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        setField(fixture.lock, "isClosed", true);

        fixture.lock.close();

        verify(fixture.scheduledFuture, never()).cancel(true);
        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // Close with null scheduledFuture, covering the null branch at L640
    @Test
    public void testClose_ScheduledFutureNull() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        setField(fixture.lock, "scheduledFuture", null);

        assertDoesNotThrow(() -> fixture.lock.close());
        assertEquals(0, targetCodePool(fixture.lock).size());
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

    // Close: scheduledFuture.get() throws exception, covering L644-L645
    @Test
    public void testClose_ScheduledFutureGetThrowsException() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        when(fixture.scheduledFuture.get()).thenThrow(new java.util.concurrent.ExecutionException(new RuntimeException("test")));

        fixture.lock.close();

        assertEquals(0, targetCodePool(fixture.lock).size());
    }

    // Close: when scheduledFuture.get() throws InterruptedException, the thread's interrupt
    // flag must be re-set so callers up the stack can detect cancellation. Before the fix the
    // exception was caught by a generic catch(Exception) that silently swallowed it.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void testClose_ScheduledFutureGetThrowsInterruptedException_PreservesInterruptFlag(final boolean wrapped) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        final InterruptedException interrupted = new InterruptedException("interrupted during close");
        when(fixture.scheduledFuture.get()).thenThrow(wrapped ? new com.landawn.abacus.exception.UncheckedInterruptedException(interrupted) : interrupted);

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

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void cancellationErrorIsRethrownAfterReleasingLocks(final boolean releaseFails) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        assertNotNull(fixture.lock.tryLock("cancel-failure", 0));
        final LinkageError cancellation = new LinkageError("failed to stop task");
        final LinkageError release = new LinkageError("failed to release lock");
        when(fixture.scheduledFuture.cancel(true)).thenThrow(cancellation);
        if (releaseFails) {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(release);
        }

        assertSame(cancellation, assertThrows(LinkageError.class, fixture.lock::close));
        assertEquals(releaseFails ? List.of(release) : List.of(), List.of(cancellation.getSuppressed()));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        assertDoesNotThrow(fixture.lock::close);
        verify(fixture.connection).prepareStatement(UNLOCK_SQL);
        verify(fixture.scheduledFuture).cancel(true);
    }

    @Tag("integration")
    @Test
    void close_cancellationAndLoggingErrors_releasesLocksAndKeepsCancellationPrimary() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 1);
        assertNotNull(fixture.lock.tryLock("owned", 0));
        final AssertionError diagnostic = new AssertionError("log");
        final LinkageError cancel = new LinkageError("cancel");
        when(fixture.scheduledFuture.cancel(true)).thenThrow(cancel);

        withLoggerThrowingErrorOn(DBLock.class, "Closing DBLock", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(cancel, assertThrows(LinkageError.class, fixture.lock::close)));
        assertEquals(List.of(diagnostic), List.of(cancel.getSuppressed()));
        verify(fixture.connection).prepareStatement(UNLOCK_SQL);
        assertTrue(targetCodePool(fixture.lock).isEmpty());
    }

    // close() releases the held locks one by one on one shared connection. When no connection can be obtained, the
    // remaining locks are not attempted (an unavailable pool must cost one acquisition timeout, not one per held lock: the
    // "Stopped releasing DB locks during close" path), the instance is closed anyway and the rows stay until their leases expire.
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void testClose_StopsReleasingLocksWhenNoConnectionCanBeObtained(final int heldLocks) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        for (int i = 0; i < heldLocks; i++) {
            assertNotNull(fixture.lock.tryLock("close-" + i, 60_000L, 50L));
        }
        assertEquals(heldLocks, targetCodePool(fixture.lock).size());

        clearInvocations(fixture.dataSource, fixture.connection, fixture.preparedStatement);
        when(fixture.dataSource.getConnection()).thenThrow(new java.sql.SQLException("pool exhausted"));

        assertDoesNotThrow(fixture.lock::close);

        // A failed acquisition ends the release loop even when another lock is still held.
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

    @Test
    void closeDiscardsLocalOwnershipEvenWhenADriverErrorPropagates() throws Exception {
        final LockFixture fixture = newLockFixture(0, 1);
        assertNotNull(fixture.lock.tryLock("resource", 0));
        final LinkageError failure = new LinkageError("driver stopped");
        when(fixture.preparedStatement.executeUpdate()).thenThrow(failure);

        assertSame(failure, assertThrows(LinkageError.class, fixture.lock::close));

        assertTrue(isClosed(fixture.lock));
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        verify(fixture.scheduledFuture).cancel(true);
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "Closing DBLock", "Released DB lock", "Failed to release DB lock", "refresh task stopped" })
    void close_appenderError_isDeferredUntilAllRowsHaveBeenAttempted(final String message) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        final AssertionError diagnostic = new AssertionError(message);
        assertNotNull(fixture.lock.tryLock("first", 0));
        assertNotNull(fixture.lock.tryLock("second", 0));
        clearInvocations(fixture.preparedStatement);
        if (message.startsWith("Failed")) {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(new SQLException("release")).thenReturn(1);
        } else if (message.startsWith("refresh")) {
            when(fixture.scheduledFuture.cancel(true)).thenThrow(new IllegalStateException("cancel"));
        }

        withLoggerThrowingErrorOn(DBLock.class, message, new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, fixture.lock::close)));
        verify(fixture.scheduledFuture).cancel(true);
        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        assertDoesNotThrow(fixture.lock::close);
    }

    // An OutOfMemoryError of the appender during close was suppressed under the failure to stop the refresh task (or under an
    // earlier appender Error) and reported as that ordinary failure. It propagates once every row has been attempted.
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "Released DB lock", "Failed to release DB lock" })
    void close_virtualMachineErrorOfTheAppenderWinsAfterAllRowsHaveBeenAttempted(final String message) throws Exception {
        final LockFixture fixture = newLockFixture(0, 1, 0, 1);
        final OutOfMemoryError diagnostic = new OutOfMemoryError(message);
        final LinkageError cancel = new LinkageError("cancel");
        assertNotNull(fixture.lock.tryLock("first", 0));
        assertNotNull(fixture.lock.tryLock("second", 0));
        clearInvocations(fixture.preparedStatement);
        when(fixture.scheduledFuture.cancel(true)).thenThrow(cancel);
        if (message.startsWith("Failed")) {
            when(fixture.preparedStatement.executeUpdate()).thenThrow(new SQLException("release")).thenReturn(1);
        }

        withLoggerThrowingErrorOn(DBLock.class, message, new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(OutOfMemoryError.class, fixture.lock::close)));
        assertTrue(List.of(diagnostic.getSuppressed()).contains(cancel), () -> List.of(diagnostic.getSuppressed()).toString());
        assertFalse(List.of(cancel.getSuppressed()).contains(diagnostic));
        verify(fixture.preparedStatement, times(2)).executeUpdate();
        assertTrue(targetCodePool(fixture.lock).isEmpty());
        assertDoesNotThrow(fixture.lock::close);
    }

    @Test
    void closeWakesAllPendingAcquisitionsWithoutAnotherDatabaseAttempt() throws Exception {
        final LockFixture fixture = newLockFixture(0, 0);
        final java.util.concurrent.CountDownLatch attempted = new java.util.concurrent.CountDownLatch(4);
        when(fixture.preparedStatement.executeUpdate()).thenAnswer(invocation -> {
            attempted.countDown();
            return 0;
        });

        final var workers = new java.util.concurrent.CopyOnWriteArrayList<Thread>();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2, task -> {
            final Thread worker = new Thread(task);
            workers.add(worker);
            return worker;
        })) {
            final var first = executor.submit(() -> fixture.lock.tryLock("busy1", 60_000, 60_000, 60_000));
            final var second = executor.submit(() -> fixture.lock.tryLock("busy2", 60_000, 60_000, 60_000));
            try {
                assertTrue(attempted.await(5, TimeUnit.SECONDS));
                // Wait until both callers are sleeping so the test actually exercises the close signal.
                final long start = System.nanoTime();
                while (workers.stream().anyMatch(t -> t.getState() != Thread.State.TIMED_WAITING)) {
                    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "callers did not reach the retry wait");
                    Thread.sleep(1);
                }
                fixture.lock.close();
                for (final var result : java.util.List.of(first, second)) {
                    final var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                    assertInstanceOf(IllegalStateException.class, failure.getCause());
                }
                verify(fixture.preparedStatement, times(4)).executeUpdate();
            } finally {
                first.cancel(true);
                second.cancel(true);
            }
        }
    }

    // =========================================================================
    // Helpers & Fixtures
    // =========================================================================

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

    private static LockFixture newLockFixture(final int... executeUpdateResults) throws Exception {
        return newLockFixture(System::currentTimeMillis, executeUpdateResults);
    }

    private static LockFixture newLockFixture(final LongSupplier leaseTimeMillis, final int... executeUpdateResults) throws Exception {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final PreparedStatement preparedStatement = mock(PreparedStatement.class);
        final ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
        // Construct a real DBLock against a private database so every field is initialized. All subsequent
        // operations use the scripted connection, with renewals controlled by the test.
        when(dataSource.getConnection()).thenReturn(DriverManager.getConnection("jdbc:h2:mem:"), connection);
        final DBLock dbLock = new DBLock(dataSource, "test_lock", leaseTimeMillis);
        final Field scheduled = DBLock.class.getDeclaredField("scheduledFuture");
        scheduled.setAccessible(true);
        ((ScheduledFuture<?>) scheduled.get(dbLock)).cancel(false);
        setField(dbLock, "scheduledFuture", scheduledFuture);
        clearInvocations(dataSource);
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

    private static byte[] readClassBytes(final ClassLoader loader, final String className) {
        try (java.io.InputStream in = loader.getResourceAsStream(className.replace('.', '/') + ".class")) {
            return in == null ? null : in.readAllBytes();
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = DBLock.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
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

    private static DataSource hsqldb() {
        final org.hsqldb.jdbc.JDBCDataSource source = new org.hsqldb.jdbc.JDBCDataSource();
        source.setUrl("jdbc:hsqldb:mem:dblock_expiry_" + UUID.randomUUID() + ";shutdown=true");
        source.setUser("SA");
        source.setPassword("");
        return source;
    }

    private static Object invoke(final java.lang.reflect.Method method, final Object target, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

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

    private enum AcquisitionRacePause {
        BEFORE_CONNECTION, AFTER_INSERT
    }

    private static final class AcquisitionRaceFixture implements AutoCloseable {
        private final AtomicReference<AcquisitionRacePause> pause = new AtomicReference<>();
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Connection observer;
        private final DBLock lock;

        private AcquisitionRaceFixture() throws Exception {
            final JdbcDataSource database = new JdbcDataSource();
            database.setURL("jdbc:h2:mem:acquisition_race_" + System.nanoTime());
            final DataSource observed = mock(DataSource.class);
            when(observed.getConnection()).thenAnswer(call -> {
                final AcquisitionRacePause requested = pause.getAndSet(null);
                if (requested == AcquisitionRacePause.BEFORE_CONNECTION) {
                    waitForResume();
                }
                final Connection connection = database.getConnection();
                return requested == AcquisitionRacePause.AFTER_INSERT ? pauseOnClose(connection) : connection;
            });

            observer = database.getConnection();
            lock = new DBLock(observed, "acquisition_locks");
            // Run renewals explicitly so the scheduler cannot undo a forced expiration in the test.
            final Field scheduled = DBLock.class.getDeclaredField("scheduledFuture");
            scheduled.setAccessible(true);
            ((ScheduledFuture<?>) scheduled.get(lock)).cancel(false);
        }

        private Future<String> pauseAfterInsert(final long liveTime) throws Exception {
            return pauseAttempt(AcquisitionRacePause.AFTER_INSERT, liveTime);
        }

        private Future<String> pauseAttempt(final AcquisitionRacePause requested, final long liveTime) throws Exception {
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
