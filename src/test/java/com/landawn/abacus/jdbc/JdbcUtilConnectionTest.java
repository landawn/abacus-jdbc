package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.exception.UncheckedSQLException;

class JdbcUtilConnectionTest extends JdbcUtilTestSupport {

    @Test
    public void testHikariPoolSizesAreValidatedBeforePoolCreation() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createHikariDataSource("jdbc:unsupported:test", null, null, -1, 0)).getMessage()
                .contains("minIdle"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createHikariDataSource("jdbc:unsupported:test", null, null, 0, 0)).getMessage()
                .contains("maxPoolSize"));
    }

    @Test
    public void testCreateConnectionFailedRegistrationDoesNotPoisonDriverCache() {
        final String url = "jdbc:abacus-test-no-such-driver://localhost/db";

        // First attempt: the driver fails to instantiate (its constructor throws).
        final Exception first = assertThrows(Exception.class, () -> JdbcUtil.createConnection(CtorThrowingDriver.class, url, "u", "p"));
        assertTrue(causeChainContains(first, "ABACUS_TEST_DRIVER_CTOR_BOOM"));

        // Regression: a failed registration must NOT poison the driver-registration cache. The second attempt must
        // re-try registration (and fail in the constructor again), not silently skip registration and surface an
        // unrelated "No suitable driver" error.
        final Exception second = assertThrows(Exception.class, () -> JdbcUtil.createConnection(CtorThrowingDriver.class, url, "u", "p"));
        assertTrue(causeChainContains(second, "ABACUS_TEST_DRIVER_CTOR_BOOM"),
                "Second attempt should re-try driver registration, not skip it due to a poisoned cache");
    }

    // getDriverClassByUrl — unsupported URL throws IllegalArgumentException (lines 843-845).
    @Test
    public void testCreateConnection_UnsupportedUrl_Throws() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createConnection("jdbc:unknownDB://localhost", "u", "p"));
    }

    // Regression: getDriverClassByUrl used bare substring matching, so a SQL Server URL whose
    // connection string happened to contain "oracle" (e.g., a database name) was routed to the
    // Oracle driver. The fix anchors each check to the `:<vendor>:` scheme token.
    //
    // SQL Server / Oracle drivers may not be on the test classpath, so we assert routing via the
    // class name that getDriverClassByUrl tried to load (surfaced in the exception message).
    @Test
    public void testGetDriverClassByUrl_VendorNameInDatabaseDoesNotConfuseMatcher() throws Exception {
        final java.lang.reflect.Method m = JdbcUtil.class.getDeclaredMethod("getDriverClassByUrl", String.class);
        m.setAccessible(true);

        // jdbc:sqlserver URL with database "oracle_archive" — pre-fix would route to Oracle.
        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;Database=oracle_archive", "SQLServerDriver",
                "com.microsoft.sqlserver.jdbc.SQLServerDriver");

        // jdbc:sqlserver URL with database "mysql_audit" — pre-fix would route to MySQL.
        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;Database=mysql_audit", "SQLServerDriver", "com.microsoft.sqlserver.jdbc.SQLServerDriver");

        // A property value can contain a complete vendor token; only the leading JDBC scheme identifies the driver.
        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;applicationName=:mysql:", "SQLServerDriver",
                "com.microsoft.sqlserver.jdbc.SQLServerDriver");

        // Sanity: legitimate MySQL URL still resolves to the MySQL driver.
        assertResolvesToVendorDriver(m, "jdbc:mysql://host:3306/anything", "mysql", "com.mysql.cj.jdbc.Driver");

        // Sanity: legitimate PostgreSQL URL still resolves to the PostgreSQL driver.
        assertResolvesToVendorDriver(m, "jdbc:postgresql://host:5432/anything", "postgresql", "org.postgresql.Driver");

        assertResolvesToVendorDriver(m, "jdbc:oracle:thin:@localhost:1521:db", "oracle", "oracle.jdbc.driver.OracleDriver");
    }

    @ParameterizedTest
    @CsvSource({ "mysql, com.mysql.cj.jdbc.Driver", "mariadb, org.mariadb.jdbc.Driver", "postgresql, org.postgresql.Driver",
            "hsqldb, org.hsqldb.jdbc.JDBCDriver", "h2, org.h2.Driver", "oracle, oracle.jdbc.driver.OracleDriver",
            "sqlserver, com.microsoft.sqlserver.jdbc.SQLServerDriver", "db2, com.ibm.db2.jcc.DB2Driver" })
    void createConnection_resolvesTheVendorAndPreservesTheOriginalUrl(final String vendor, final String driverName) throws SQLException {
        final String url = "jdbc:" + vendor.toUpperCase(java.util.Locale.ROOT) + ":test";
        final RegistrationDriver driver = new RegistrationDriver();
        // The driver class is loaded without initialization: JdbcUtil's loader, then the context loader.
        try (MockedStatic<DriverManager> manager = mockStatic(DriverManager.class);
             MockedStatic<JdbcUtil> loading = mockStatic(JdbcUtil.class, invocation -> {
                 if (invocation.getMethod().getName().equals("loadDriverClassWithoutInit") && driverName.equals(invocation.getArgument(0))) {
                     return RegistrationDriver.class;
                 }
                 return invocation.callRealMethod();
             })) {
            manager.when(DriverManager::drivers).thenAnswer(invocation -> Stream.of(driver));
            manager.when(() -> DriverManager.getConnection(url, "user", "pass")).thenReturn(mockConnection);
            assertSame(mockConnection, JdbcUtil.createConnection(url, "user", "pass"));
            loading.verify(() -> JdbcUtil.loadDriverClassWithoutInit(org.mockito.ArgumentMatchers.eq(driverName), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any()));
            manager.verify(() -> DriverManager.getConnection(url, "user", "pass"));
        }
    }

    @Test
    void createConnection_driverClassNameUsesAnAlreadyRegisteredInstance() throws SQLException {
        final RegistrationDriver driver = new RegistrationDriver();
        DriverManager.registerDriver(driver);
        try (Connection connection = JdbcUtil.createConnection(RegistrationDriver.class.getName(), RegistrationDriver.URL, null, null)) {
            assertNotNull(connection);
            assertEquals(List.of(driver), registeredDrivers());
        } finally {
            DriverManager.deregisterDriver(driver);
        }
    }

    @Test
    void createConnection_driverVisibleOnlyToAChildLoaderWithoutNoArgConstructor_isNotRegistered() {
        final ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
        };
        final Driver driver = (Driver) Proxy.newProxyInstance(loader, new Class<?>[] { Driver.class }, (proxy, method, args) -> {
            throw new AssertionError("invisible driver must not be used");
        });
        // An invisible driver is used directly through an instance of its class; a proxy class has no no-arg constructor.
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createConnection(driver.getClass(), "jdbc:unavailable-child-driver:test", null, null));
        assertFalse(DriverManager.drivers().anyMatch(registered -> registered.getClass() == driver.getClass()));
    }

    @Test
    void hikariCreationFailuresPreserveTheirCauses() {
        final RuntimeException basic = assertThrows(RuntimeException.class, () -> JdbcUtil.createHikariDataSource("jdbc:abacus-no-driver:test", "u", "p"));
        assertNotNull(basic.getCause());

        final RuntimeException configured = assertThrows(RuntimeException.class,
                () -> JdbcUtil.createHikariDataSource("jdbc:abacus-no-driver:test", "u", "p", 0, 1));
        assertNotNull(configured.getCause());
    }

    @Test
    void createConnection_driverFailure_wrapsSqlException() {
        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> JdbcUtil.createConnection(org.h2.Driver.class, "jdbc:abacus-no-driver:test", "u", "p"));

        assertTrue(thrown.getCause() instanceof SQLException);
    }

    @Test
    void createConnection_loggerFails_keepsDriverFailure() {
        final SQLException failure = new SQLException("connection refused");
        final AssertionError log = new AssertionError("appender");
        final RegistrationDriver driver = new RegistrationDriver();
        try (MockedStatic<DriverManager> manager = mockStatic(DriverManager.class)) {
            manager.when(DriverManager::drivers).thenAnswer(invocation -> Stream.of(driver));
            manager.when(() -> DriverManager.getConnection(RegistrationDriver.URL, "user", "pass")).thenThrow(failure);

            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to create JDBC connection", new AtomicInteger(), () -> log, () -> assertSame(
                    failure,
                    assertThrows(UncheckedSQLException.class, () -> JdbcUtil.createConnection(RegistrationDriver.class, RegistrationDriver.URL, "user", "pass"))
                            .getCause()));
            assertEquals(List.of(log), List.of(failure.getSuppressed()));
        }
    }

    @Test
    public void testGetConnection() throws SQLException {
        Connection conn = JdbcUtil.getConnection(mockDataSource);
        assertNotNull(conn);
        assertEquals(mockConnection, conn);
    }

    @Test
    public void testReleaseConnection() throws SQLException {
        JdbcUtil.releaseConnection(mockConnection, mockDataSource);
        // Connection should be closed after release
        verify(mockConnection).close();

        // Releasing a null connection should be a safe no-op
        assertDoesNotThrow(() -> JdbcUtil.releaseConnection(null, mockDataSource));
    }

    @Test
    void closingMetadataRowsWithoutAStatementLeavesTheCallersConnectionOpen() throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             var rows = connection.getMetaData().getTables(null, null, "%", null)) {
            assertNull(rows.getStatement());
            JdbcUtil.closeQuietly(rows, true, true);
            assertTrue(rows.isClosed());
            assertFalse(connection.isClosed());
        }
    }

    @Test
    void driverRegistrationReusesExistingInstancesAndRecoversAfterDeregistration() throws Exception {
        final RegistrationDriver existing = new RegistrationDriver();
        DriverManager.registerDriver(existing);
        try {
            try (Connection connection = JdbcUtil.createConnection(RegistrationDriver.class, RegistrationDriver.URL, null, null)) {
                assertNotNull(connection);
                assertEquals(List.of(existing), registeredDrivers());
            }

            DriverManager.deregisterDriver(existing);
            try (var executor = Executors.newFixedThreadPool(4)) {
                final java.util.concurrent.Callable<Boolean> open = () -> {
                    try (Connection connection = JdbcUtil.createConnection(RegistrationDriver.class, RegistrationDriver.URL, null, null)) {
                        return connection != null;
                    }
                };
                for (final var future : executor.invokeAll(List.of(open, open, open, open))) {
                    assertTrue(future.get());
                }
            }

            assertEquals(1, registeredDrivers().size());
        } finally {
            for (final Driver driver : registeredDrivers()) {
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    public static class SelfRegisteringDriver extends RegistrationDriver {
        static int instances;
        static {
            try {
                DriverManager.registerDriver(new SelfRegisteringDriver());
            } catch (SQLException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        public SelfRegisteringDriver() {
            instances++;
        }
    }

    @Test
    void initializationRegistersOnlyOneDriver() throws SQLException {
        try (Connection connection = JdbcUtil.createConnection(SelfRegisteringDriver.class, RegistrationDriver.URL, null, null)) {
            assertNotNull(connection);
            assertEquals(1, SelfRegisteringDriver.instances);
        } finally {
            for (Driver driver : DriverManager.drivers().filter(d -> d.getClass() == SelfRegisteringDriver.class).toList()) {
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    public static class ChildDriver extends RegistrationDriver {
        public static int instances;

        public ChildDriver() {
            instances++;
        }
    }

    @Test
    void invisibleDriverIsNeverRegisteredPerCall() throws Exception {
        final String name = ChildDriver.class.getName();
        final byte[] bytes;
        try (var input = ChildDriver.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            bytes = input.readAllBytes();
        }
        final Class<? extends Driver> child = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(name, bytes, 0, bytes.length);
            }
        }.define().asSubclass(Driver.class);
        for (int i = 0; i < 2; i++) {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createConnection(child, "jdbc:unavailable-child-driver:test", null, null));
            assertTrue(failure.getCause().getMessage().contains("No suitable driver"));
            assertEquals("08001", ((SQLException) failure.getCause()).getSQLState());
        }
        try (Connection connection = JdbcUtil.createConnection(child, RegistrationDriver.URL, null, null)) {
            assertNotNull(connection);
        }
        // The invisible driver is used directly through one cached instance, never registered per call.
        assertEquals(1, child.getField("instances").getInt(null));
    }

    private static List<Driver> registeredDrivers() {
        return DriverManager.drivers().filter(driver -> driver.getClass() == RegistrationDriver.class).toList();
    }

    @Test
    public void testCreateDBLock() {
        try (DBLock lock = JdbcUtil.createDBLock(mockDataSource, "lock_table");
             DBLock otherLock = JdbcUtil.createDBLock(mockDataSource, "other_lock_table")) {
            assertNotNull(lock);
            assertTrue(lock instanceof AutoCloseable, "DBLock should support try-with-resources");
            assertNotNull(otherLock);
            assertFalse(lock == otherLock, "different table names should yield different instances");
        }
    }

    /** A {@link java.sql.Driver} whose constructor always fails, used to exercise the registration-failure path. */
    public static final class CtorThrowingDriver extends RegistrationDriver {
        public CtorThrowingDriver() {
            throw new RuntimeException("ABACUS_TEST_DRIVER_CTOR_BOOM");
        }
    }

    public static class RegistrationDriver implements Driver {
        static final String URL = "jdbc:abacus-registration-test:db";

        @Override
        public Connection connect(String url, java.util.Properties info) {
            return acceptsURL(url) ? org.mockito.Mockito.mock(Connection.class) : null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return URL.equals(url);
        }

        @Override
        public java.sql.DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties info) {
            return new java.sql.DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 0;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return null;
        }
    }

    private static boolean causeChainContains(final Throwable t, final String marker) {
        Throwable cur = t;
        while (cur != null) {
            if (cur.getMessage() != null && cur.getMessage().contains(marker)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static void assertResolvesToVendorDriver(final java.lang.reflect.Method m, final String url, final String expectedSubstring,
            final String fullClassName) throws Exception {
        try {
            Class<?> driverClass = (Class<?>) m.invoke(null, url);
            assertEquals(fullClassName, driverClass.getName(), "URL '" + url + "' should resolve to " + fullClassName);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            // Driver class not on test classpath — accept as long as the attempted class is the right vendor.
            final Throwable cause = ex.getCause();
            assertNotNull(cause);
            assertTrue(cause.getMessage() != null && cause.getMessage().contains(expectedSubstring),
                    "URL '" + url + "' should attempt to load a driver whose name contains '" + expectedSubstring + "' but got: " + cause.getMessage());
        }
    }
}
