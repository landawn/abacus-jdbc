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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.exception.UncheckedSQLException;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.modifier.Ownership;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.implementation.MethodCall;
import net.bytebuddy.matcher.ElementMatchers;

class JdbcUtilConnectionTest extends JdbcUtilTestSupport {

    private static final String H2_DRIVER = "org.h2.Driver";
    private static final String USERS_SCHEMA = "CREATE TABLE users (id INT)";

    private final List<Savepoint> savepoints = new ArrayList<>();

    // ---- Pool Creation & Connection Acquisition ----

    @Test
    public void testHikariPoolSizesAreValidatedBeforePoolCreation() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createHikariDataSource("jdbc:unsupported:test", null, null, -1, 0)).getMessage()
                .contains("minIdle"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createHikariDataSource("jdbc:unsupported:test", null, null, 0, 0)).getMessage()
                .contains("maxPoolSize"));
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
    public void testCreateConnectionFailedRegistrationDoesNotPoisonDriverCache() {
        final String url = "jdbc:abacus-test-no-such-driver://localhost/db";

        final Exception first = assertThrows(Exception.class, () -> JdbcUtil.createConnection(CtorThrowingDriver.class, url, "u", "p"));
        assertTrue(causeChainContains(first, "ABACUS_TEST_DRIVER_CTOR_BOOM"));

        final Exception second = assertThrows(Exception.class, () -> JdbcUtil.createConnection(CtorThrowingDriver.class, url, "u", "p"));
        assertTrue(causeChainContains(second, "ABACUS_TEST_DRIVER_CTOR_BOOM"),
                "Second attempt should re-try driver registration, not skip it due to a poisoned cache");
    }

    @Test
    public void testCreateConnection_UnsupportedUrl_Throws() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createConnection("jdbc:unknownDB://localhost", "u", "p"));
    }

    private static final AtomicBoolean STRING_NON_DRIVER_INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean CLASS_NON_DRIVER_INITIALIZED = new AtomicBoolean(false);

    public static final class NonDriverForStringTest {
        static {
            STRING_NON_DRIVER_INITIALIZED.set(true);
        }
    }

    public static final class NonDriverForClassTest {
        static {
            CLASS_NON_DRIVER_INITIALIZED.set(true);
        }
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void createConnection_rejectsNonDriverBeforeStaticInitialization() {
        assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection(NonDriverForStringTest.class.getName(), "jdbc:h2:mem:ignored", "sa", ""));
        assertFalse(STRING_NON_DRIVER_INITIALIZED.get(), "createConnection(String, ...) must not run <clinit> on a non-Driver");

        final Class rawClass = NonDriverForClassTest.class;
        assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection((Class<? extends Driver>) rawClass, "jdbc:h2:mem:ignored", "sa", ""));
        assertFalse(CLASS_NON_DRIVER_INITIALIZED.get(), "createConnection(Class, ...) must not run <clinit> on a non-Driver");
    }

    @Test
    void getDriverClassByUrl_oracleUrlSelectsPublicOracleDriverSubclass() throws Exception {
        final Method method = JdbcUtil.class.getDeclaredMethod("getDriverClassByUrl", String.class);
        method.setAccessible(true);
        final Class<?> driverClass = (Class<?>) method.invoke(null, "jdbc:oracle:thin:@localhost:1521/orcl");
        assertEquals("oracle.jdbc.OracleDriver", driverClass.getName());
    }

    @Test
    public void testGetDriverClassByUrl_VendorNameInDatabaseDoesNotConfuseMatcher() throws Exception {
        final Method m = JdbcUtil.class.getDeclaredMethod("getDriverClassByUrl", String.class);
        m.setAccessible(true);

        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;Database=oracle_archive", "SQLServerDriver",
                "com.microsoft.sqlserver.jdbc.SQLServerDriver");
        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;Database=mysql_audit", "SQLServerDriver", "com.microsoft.sqlserver.jdbc.SQLServerDriver");
        assertResolvesToVendorDriver(m, "jdbc:sqlserver://host:1433;applicationName=:mysql:", "SQLServerDriver",
                "com.microsoft.sqlserver.jdbc.SQLServerDriver");
        assertResolvesToVendorDriver(m, "jdbc:mysql://host:3306/anything", "mysql", "com.mysql.cj.jdbc.Driver");
        assertResolvesToVendorDriver(m, "jdbc:postgresql://host:5432/anything", "postgresql", "org.postgresql.Driver");
        assertResolvesToVendorDriver(m, "jdbc:oracle:thin:@localhost:1521:db", "oracle", "oracle.jdbc.OracleDriver");
    }

    @ParameterizedTest
    @CsvSource({ "mysql, com.mysql.cj.jdbc.Driver", "mariadb, org.mariadb.jdbc.Driver", "postgresql, org.postgresql.Driver",
            "hsqldb, org.hsqldb.jdbc.JDBCDriver", "h2, org.h2.Driver", "oracle, oracle.jdbc.OracleDriver",
            "sqlserver, com.microsoft.sqlserver.jdbc.SQLServerDriver", "db2, com.ibm.db2.jcc.DB2Driver" })
    void createConnection_resolvesTheVendorAndPreservesTheOriginalUrl(final String vendor, final String driverName) throws SQLException {
        final String url = "jdbc:" + vendor.toUpperCase(Locale.ROOT) + ":test";
        final RegistrationDriver driver = new RegistrationDriver();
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
            loading.verify(() -> JdbcUtil.loadDriverClassWithoutInit(org.mockito.ArgumentMatchers.eq(driverName), any(), any()));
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
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createConnection(driver.getClass(), "jdbc:unavailable-child-driver:test", null, null));
        assertFalse(DriverManager.drivers().anyMatch(registered -> registered.getClass() == driver.getClass()));
    }

    @Test
    void createConnection_driverFailure_wrapsSqlException() {
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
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
        final Connection conn = JdbcUtil.getConnection(mockDataSource);
        assertNotNull(conn);
        assertEquals(mockConnection, conn);
    }

    @Test
    public void testReleaseConnection() throws SQLException {
        JdbcUtil.releaseConnection(mockConnection, mockDataSource);
        verify(mockConnection).close();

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

    @Test
    void initializationRegistersOnlyOneDriver() throws SQLException {
        try (Connection connection = JdbcUtil.createConnection(SelfRegisteringDriver.class, RegistrationDriver.URL, null, null)) {
            assertNotNull(connection);
            assertEquals(1, SelfRegisteringDriver.instances);
        } finally {
            for (final Driver driver : DriverManager.drivers().filter(d -> d.getClass() == SelfRegisteringDriver.class).toList()) {
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    @Test
    void invisibleDriverIsNeverRegisteredPerCall() throws Exception {
        // The loader also defines the enclosing class (and its superclass), as a driver's own loader does: reflection on a nested class
        // whose package-private enclosing class comes from another loader fails with an IllegalAccessError.
        final Set<String> childNames = Set.of(ChildDriver.class.getName(), JdbcUtilConnectionTest.class.getName(), JdbcUtilTestSupport.class.getName());
        final Class<? extends Driver> child = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (!childNames.contains(name)) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    final Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) {
                        return loaded;
                    }
                    try (var input = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        final byte[] bytes = input.readAllBytes();
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (final IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
            }
        }.loadClass(ChildDriver.class.getName()).asSubclass(Driver.class);
        for (int i = 0; i < 2; i++) {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class,
                    () -> JdbcUtil.createConnection(child, "jdbc:unavailable-child-driver:test", null, null));
            assertTrue(failure.getCause().getMessage().contains("No suitable driver"));
            assertEquals("08001", ((SQLException) failure.getCause()).getSQLState());
        }
        try (Connection connection = JdbcUtil.createConnection(child, RegistrationDriver.URL, null, null)) {
            assertNotNull(connection);
        }
        assertEquals(1, child.getField("instances").getInt(null));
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

    // ---- Driver Class Loading, Foreign Driver & URL Driver Copy Selection ----

    @Test
    @Tag("integration")
    void createConnectionByUrl_driverVisibleOnlyToTheLibraryAndContextLoader_isLoaded() throws Exception {
        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));

        final Path libraryClasses = codeSource(JdbcUtil.class);
        final Path driverJar = codeSource(org.h2.Driver.class);
        final Thread thread = Thread.currentThread();
        final ClassLoader previousContextLoader = thread.getContextClassLoader();

        try (URLClassLoader shared = classPathLoaderWithout(Set.of(libraryClasses, driverJar));
             URLClassLoader application = new URLClassLoader(new URL[] { libraryClasses.toUri().toURL(), driverJar.toUri().toURL() }, shared)) {
            thread.setContextClassLoader(application);

            try {
                final Class<?> jdbcUtil = application.loadClass(JdbcUtil.class.getName());
                assertSame(application, jdbcUtil.getClassLoader());
                final Method createConnection = jdbcUtil.getMethod("createConnection", String.class, String.class, String.class);

                try (Connection connection = (Connection) createConnection.invoke(null, "jdbc:h2:mem:childLoadedDriver" + System.nanoTime(), "sa", "")) {
                    assertSame(application, connection.getClass().getClassLoader());
                }
            } finally {
                thread.setContextClassLoader(previousContextLoader);
                application.loadClass(H2_DRIVER).getMethod("unload").invoke(null);
            }
        }

        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));
    }

    @Test
    @Tag("integration")
    void defaultSqlExtractor_oracleStatementFromALoaderTheLibraryCannotSee_fallsBackToToString() throws Exception {
        final Path libraryClasses = codeSource(JdbcUtil.class);
        final Path oracleJar = codeSource(oracle.jdbc.internal.OraclePreparedStatement.class);

        try (URLClassLoader shared = classPathLoaderWithout(Set.of(libraryClasses, oracleJar));
             URLClassLoader library = new URLClassLoader(new URL[] { libraryClasses.toUri().toURL() }, shared)) {
            final Class<?> jdbcUtil = library.loadClass(JdbcUtil.class.getName());
            assertSame(library, jdbcUtil.getClassLoader());
            final Object extractor = jdbcUtil.getField("DEFAULT_SQL_EXTRACTOR").get(null);
            final Method apply = shared.loadClass("com.landawn.abacus.util.Throwables$Function").getMethod("apply", Object.class);

            final Class<?> oracleStatementType = new ByteBuddy().subclass(Object.class)
                    .name("oracle.jdbc.driver.AbacusTestPreparedStatement")
                    .implement(Statement.class)
                    .method(ElementMatchers.named("toString"))
                    .intercept(FixedValue.value("SELECT 1 FROM dual"))
                    .make()
                    .load(ClassLoader.getPlatformClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                    .getLoaded();

            assertEquals("SELECT 1 FROM dual", apply.invoke(extractor, oracleStatementType.getDeclaredConstructor().newInstance()));
        }
    }

    @Test
    @Tag("integration")
    void getColumnValue_oracleTimestampOfADriverCopyTheLibraryCannotCast_isReadThroughTheDriver() throws Exception {
        final Class<?> foreignTimestampType = new ByteBuddy().subclass(Object.class)
                .name("oracle.sql.TIMESTAMP")
                .make()
                .load(ClassLoader.getPlatformClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        final Object foreignTimestamp = foreignTimestampType.getDeclaredConstructor().newInstance();
        final java.sql.Timestamp expected = java.sql.Timestamp.valueOf("2026-12-15 10:20:30.123456789");
        final ResultSet rs = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getObject" -> foreignTimestamp;
                    case "getTimestamp" -> expected;
                    default -> throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
                });

        assertEquals(expected, JdbcUtil.getColumnValue(rs, 1));
        @SuppressWarnings("deprecation")
        final Object byLabel = JdbcUtil.getColumnValue(rs, "created");
        assertEquals(expected, byLabel);

        final Path libraryClasses = codeSource(JdbcUtil.class);
        final Path oracleJar = codeSource(oracle.jdbc.internal.OraclePreparedStatement.class);
        try (URLClassLoader shared = classPathLoaderWithout(Set.of(libraryClasses, oracleJar));
             URLClassLoader library = new URLClassLoader(new URL[] { libraryClasses.toUri().toURL() }, shared)) {
            final Class<?> jdbcUtil = library.loadClass(JdbcUtil.class.getName());
            assertSame(library, jdbcUtil.getClassLoader());
            assertEquals(expected, jdbcUtil.getMethod("getColumnValue", ResultSet.class, int.class).invoke(null, rs, 1));
            assertEquals(expected, jdbcUtil.getMethod("getColumnValue", ResultSet.class, String.class).invoke(null, rs, "created"));
        }
    }

    @Test
    @Tag("integration")
    void createConnectionByUrl_driverVisibleOnlyToTheContextLoader_connectsThroughThatDriver() throws Exception {
        runWithDriverOnlyInContextLoader((createConnection, webApplication) -> {
            final Method byUrl = createConnection.getDeclaringClass().getMethod("createConnection", String.class, String.class, String.class);

            try (Connection connection = (Connection) byUrl.invoke(null, "jdbc:h2:mem:contextOnlyDriverByUrl" + System.nanoTime(), "sa", "")) {
                assertConnectionFrom(webApplication, connection);
            }
        });
    }

    @Test
    @Tag("integration")
    void createConnectionByDriverClassName_driverVisibleOnlyToTheContextLoader_connectsThroughThatDriver() throws Exception {
        runWithDriverOnlyInContextLoader((createConnection, webApplication) -> {
            for (int i = 0; i < 2; i++) {
                try (Connection connection = (Connection) createConnection.invoke(null, H2_DRIVER, "jdbc:h2:mem:contextOnlyDriverByName" + System.nanoTime(),
                        "sa", "")) {
                    assertConnectionFrom(webApplication, connection);
                }
            }
        });
    }

    @Test
    @Tag("integration")
    void createConnectionByDriverClassName_driverVisibleOnlyToTheContextLoaderRejectsUrl_throwsNoSuitableDriver() throws Exception {
        runWithDriverOnlyInContextLoader((createConnection, webApplication) -> {
            final InvocationTargetException e = assertThrows(InvocationTargetException.class,
                    () -> createConnection.invoke(null, H2_DRIVER, "jdbc:abacus-unknown:db", "sa", ""));

            assertEquals(UncheckedSQLException.class.getName(), e.getCause().getClass().getName());
            final SQLException cause = assertInstanceOf(SQLException.class, e.getCause().getCause());
            assertEquals("08001", cause.getSQLState());
            assertTrue(cause.getMessage().contains("No suitable driver"), cause.getMessage());
            assertTrue(!cause.getMessage().contains("abacus-unknown"), "The URL must not be echoed: " + cause.getMessage());
        });
    }

    @Test
    @Tag("integration")
    void createConnectionByUrl_driverCopyInTheContextLoader_usesTheCopyVisibleToTheLibrary() throws Exception {
        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));

        final Path driverJar = codeSource(org.h2.Driver.class);
        final Thread thread = Thread.currentThread();
        final ClassLoader previousContextLoader = thread.getContextClassLoader();

        try (URLClassLoader shared = classPathLoaderWithout(Set.of());
             URLClassLoader webApplication = new URLClassLoader(new URL[] { driverJar.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
            final Class<?> sharedDriver = Class.forName(H2_DRIVER, true, shared);
            sharedDriver.getMethod("unload").invoke(null);

            thread.setContextClassLoader(webApplication);

            try {
                final Class<?> jdbcUtil = shared.loadClass(JdbcUtil.class.getName());
                final Method createConnection = jdbcUtil.getMethod("createConnection", String.class, String.class, String.class);

                try (Connection connection = (Connection) createConnection.invoke(null, "jdbc:h2:mem:sharedDriverCopy" + System.nanoTime(), "sa", "")) {
                    assertSame(shared, connection.getClass().getClassLoader());
                }

                final Method named = jdbcUtil.getMethod("createConnection", String.class, String.class, String.class, String.class);
                try (Connection connection = (Connection) named.invoke(null, H2_DRIVER, "jdbc:h2:mem:contextDriverCopy" + System.nanoTime(), "sa", "")) {
                    assertSame(webApplication, connection.getClass().getClassLoader());
                }
            } finally {
                thread.setContextClassLoader(previousContextLoader);
                webApplication.loadClass(H2_DRIVER).getMethod("unload").invoke(null);
                deregisterDriversOf(shared);
            }
        }

        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));
    }

    // ---- Unidentified Product DDL & Probe Savepoint Handling ----

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void missingTableProbeIsRolledBackSoTheCreateSucceedsOnPostgreSqlSemantics(final String productName) throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(productName);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));

        assertTrue(tx.tableCreated);
        assertFalse(tx.aborted, "the caller's transaction must stay usable");
        assertEquals(2, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection, never()).rollback(savepoints.get(1));
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        assertEquals(USERS_SCHEMA, tx.executed.get(tx.executed.size() - 1));

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        assertFalse(JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));
        assertFalse(tx.aborted);
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void missingTableIsAnsweredWithAUsableTransactionOnPostgreSqlSemantics(final String productName) throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(productName);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        assertFalse(tx.aborted);
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
    }

    @Test
    void withoutSavepointSupportUnidentifiedProductProbeAnswersFalseAndAbortsTransaction() throws SQLException {
        final PostgreSqlTransaction tx = new PostgreSqlTransaction(null);
        tx.savepointsSupported = false;

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(tx.aborted);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));
        assertEquals("25P02", thrown.getSQLState());
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedProbeIsRolledBackToItsSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound());

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));

        assertEquals(1, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
    }

    @Test
    void successfulProbeReleasesItsSavepointForAnUnidentifiedProduct() throws SQLException {
        useProductInTransaction(" ");
        when(mockPreparedStatement.execute()).thenReturn(false);

        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection).releaseSavepoint(savepoints.get(0));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    @Test
    void probeFailureIsThrownWhenTheRollbackToTheSavepointFails() throws SQLException {
        useProductInTransaction(null);
        final SQLException probeFailure = tableNotFound();
        final SQLException rollbackFailure = new SQLException("rollback failed");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);
        doThrow(rollbackFailure).when(mockConnection).rollback(any(Savepoint.class));

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users"));

        assertSame(probeFailure, thrown.getCause());
        assertSame(rollbackFailure, probeFailure.getSuppressed()[0]);
    }

    @Test
    void runtimeFailureOfTheProbeIsRolledBackToTheSavepoint() throws SQLException {
        useProductInTransaction("");
        final IllegalStateException probeFailure = new IllegalStateException("driver bug");
        when(mockPreparedStatement.execute()).thenThrow(probeFailure);

        assertSame(probeFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.tableExists(mockConnection, "users")));

        verify(mockConnection).rollback(savepoints.get(0));
    }

    @ParameterizedTest(name = "setSavepoint: {0}")
    @ValueSource(strings = { "SQLFeatureNotSupportedException", "UnsupportedOperationException", "AbstractMethodError", "null" })
    void probeFallsBackWithoutSavepointForUnidentifiedProductWhenSetSavepointUnsupported(final String savepointBehavior) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(null);
        when(mockConnection.getAutoCommit()).thenReturn(false);

        switch (savepointBehavior) {
            case "SQLFeatureNotSupportedException" -> when(mockConnection.setSavepoint()).thenThrow(new SQLFeatureNotSupportedException("unsupported"));
            case "UnsupportedOperationException" -> when(mockConnection.setSavepoint()).thenThrow(new UnsupportedOperationException("unsupported"));
            case "AbstractMethodError" -> when(mockConnection.setSavepoint()).thenThrow(new AbstractMethodError("JDBC 2 driver"));
            default -> when(mockConnection.setSavepoint()).thenReturn(null);
        }

        final SQLException otherFailure = new SQLException("permission denied", "42501");
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false).thenThrow(otherFailure);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));
        assertSame(otherFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.tableExists(mockConnection, "users")).getCause());

        verify(mockConnection, never()).rollback(any(Savepoint.class));
        verify(mockConnection, never()).releaseSavepoint(any(Savepoint.class));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void probeUsesNoSavepointInAutoCommitMode(final String productName) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), tableNotFound()).thenReturn(false);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));

        verify(mockConnection, never()).setSavepoint();
    }

    @ParameterizedTest(name = "product name [{0}]")
    @ValueSource(strings = { "MySQL", "H2", "Oracle" })
    void probeUsesNoSavepointForAnIdentifiedNonPostgreSqlProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertFalse(JdbcUtil.tableExists(mockConnection, "users"));
        assertTrue(JdbcUtil.tableExists(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
        verify(mockConnection, never()).getAutoCommit();
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedGetColumnNamesProbeIsRolledBackToItsSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        final SQLException probeFailure = tableNotFound();
        when(mockPreparedStatement.executeQuery()).thenThrow(probeFailure);

        assertSame(probeFailure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "users")));

        assertEquals(1, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
    }

    @Test
    void getColumnNamesProbeUsesNoSavepointForAnIdentifiedNonPostgreSqlProduct() throws SQLException {
        useProductInTransaction("MySQL");
        when(mockPreparedStatement.executeQuery()).thenThrow(tableNotFound());

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void createRunsUnderASavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));

        assertEquals(2, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        verify(mockConnection, never()).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedCreateIsRolledBackToTheSavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        final SQLException createFailure = new SQLException("permission denied", "42501");
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound(), createFailure, tableNotFound());

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));

        assertSame(createFailure, thrown.getCause());
        assertEquals(3, savepoints.size());
        verify(mockConnection).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void dropRunsUnderASavepointForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenReturn(false);

        assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        assertEquals(2, savepoints.size());
        verify(mockConnection).releaseSavepoint(savepoints.get(0));
        verify(mockConnection).releaseSavepoint(savepoints.get(1));
        verify(mockConnection, never()).rollback(any(Savepoint.class));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @NullSource
    @ValueSource(strings = { "", "  " })
    void failedDropOfAConcurrentlyDroppedTableIsRolledBackAndAnsweredForAnUnidentifiedProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(tableNotFound());

        assertFalse(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        verify(mockConnection).rollback(savepoints.get(1));
    }

    @ParameterizedTest(name = "product name [{0}]")
    @ValueSource(strings = { "MySQL", "H2" })
    void createAndDropRunWithoutASavepointForAnIdentifiedNonPostgreSqlProduct(final String productName) throws SQLException {
        useProductInTransaction(productName);
        when(mockPreparedStatement.execute()).thenThrow(tableNotFound()).thenReturn(false);

        assertTrue(JdbcUtil.createTableIfNotExists(mockConnection, "users", USERS_SCHEMA));
        assertTrue(JdbcUtil.dropTableIfExists(mockConnection, "users"));

        verify(mockConnection, never()).setSavepoint();
    }

    // ---- Helpers & Fixtures ----

    private static SQLException tableNotFound() {
        return new SQLException("Table \"USERS\" not found", "42S02");
    }

    private void useProductInTransaction(final String productName) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenAnswer(inv -> {
            final Savepoint savepoint = mock(Savepoint.class);
            savepoints.add(savepoint);
            return savepoint;
        });
    }

    private final class PostgreSqlTransaction {
        boolean aborted;
        boolean tableCreated;
        boolean savepointsSupported = true;
        String sql;
        final List<String> executed = new ArrayList<>();

        PostgreSqlTransaction(final String productName) throws SQLException {
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
            when(mockConnection.getAutoCommit()).thenReturn(false);

            final Answer<Object> prepare = inv -> {
                sql = inv.getArgument(0);
                return mockPreparedStatement;
            };
            when(mockConnection.prepareStatement(anyString())).thenAnswer(prepare);
            when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(prepare);

            when(mockPreparedStatement.execute()).thenAnswer(inv -> {
                failIfAborted();
                executed.add(sql);
                final String upper = sql.toUpperCase(Locale.ROOT);

                if (upper.startsWith("CREATE TABLE")) {
                    if (tableCreated) {
                        aborted = true;
                        throw new SQLException("relation \"users\" already exists", "42P07");
                    }
                    tableCreated = true;
                } else if (upper.startsWith("SELECT") && !tableCreated) {
                    aborted = true;
                    throw new SQLException("relation \"users\" does not exist", "42P01");
                }

                return false;
            });

            when(mockConnection.setSavepoint()).thenAnswer(inv -> {
                if (!savepointsSupported) {
                    throw new SQLFeatureNotSupportedException("savepoints are not supported");
                }
                failIfAborted();
                final Savepoint savepoint = mock(Savepoint.class);
                savepoints.add(savepoint);
                return savepoint;
            });
            doAnswer(inv -> {
                assertTrue(savepoints.contains(inv.getArgument(0)));
                aborted = false;
                return null;
            }).when(mockConnection).rollback(any(Savepoint.class));
            doAnswer(inv -> {
                failIfAborted();
                return null;
            }).when(mockConnection).releaseSavepoint(any(Savepoint.class));
        }

        private void failIfAborted() throws SQLException {
            if (aborted) {
                throw new SQLException("current transaction is aborted, commands ignored until end of transaction block", "25P02");
            }
        }
    }

    private interface ContextDriverScenario {
        void run(Method createConnectionByDriverClassName, ClassLoader webApplication) throws Exception;
    }

    private static void runWithDriverOnlyInContextLoader(final ContextDriverScenario scenario) throws Exception {
        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));

        final Path driverJar = codeSource(org.h2.Driver.class);
        final Thread thread = Thread.currentThread();
        final ClassLoader previousContextLoader = thread.getContextClassLoader();

        try (URLClassLoader shared = classPathLoaderWithout(Set.of(driverJar));
             URLClassLoader webApplication = new URLClassLoader(new URL[] { driverJar.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
            final Class<?> jdbcUtil = shared.loadClass(JdbcUtil.class.getName());
            assertSame(shared, jdbcUtil.getClassLoader());
            assertThrows(ClassNotFoundException.class, () -> Class.forName(H2_DRIVER, false, shared));

            thread.setContextClassLoader(webApplication);

            try {
                scenario.run(jdbcUtil.getMethod("createConnection", String.class, String.class, String.class, String.class), webApplication);
            } finally {
                thread.setContextClassLoader(previousContextLoader);
                webApplication.loadClass(H2_DRIVER).getMethod("unload").invoke(null);
            }
        }

        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));
    }

    private static void assertConnectionFrom(final ClassLoader webApplication, final Connection connection) throws SQLException {
        assertSame(webApplication, connection.getClass().getClassLoader());

        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    private static void deregisterDriversOf(final ClassLoader shared) throws Exception {
        final Class<?> access = new ByteBuddy().subclass(Object.class)
                .name("com.landawn.abacus.jdbc.SharedDriverManagerAccess")
                .defineMethod("drivers", Enumeration.class, Visibility.PUBLIC, Ownership.STATIC)
                .intercept(MethodCall.invoke(DriverManager.class.getMethod("getDrivers")))
                .defineMethod("deregister", void.class, Visibility.PUBLIC, Ownership.STATIC)
                .withParameters(Driver.class)
                .intercept(MethodCall.invoke(DriverManager.class.getMethod("deregisterDriver", Driver.class)).withArgument(0))
                .make()
                .load(shared, ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        final Method drivers = access.getMethod("drivers");
        final Method deregister = access.getMethod("deregister", Driver.class);

        for (int round = 0; round < 2; round++) {
            for (final Object driver : Collections.list((Enumeration<?>) drivers.invoke(null))) {
                if (driver.getClass().getClassLoader() == shared) {
                    deregister.invoke(null, driver);
                }
            }
        }
    }

    private static Path codeSource(final Class<?> cls) throws URISyntaxException {
        return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath();
    }

    private static URLClassLoader classPathLoaderWithout(final Set<Path> excluded) throws Exception {
        final Path testClasses = codeSource(JdbcUtilConnectionTest.class);
        final List<URL> entries = new ArrayList<>();

        for (final String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.isEmpty()) {
                continue;
            }

            final Path path = Path.of(entry).toAbsolutePath();

            if (!excluded.contains(path) && !path.equals(testClasses)) {
                entries.add(path.toUri().toURL());
            }
        }

        return new URLClassLoader(entries.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }

    private static List<Driver> registeredDrivers() {
        return DriverManager.drivers().filter(driver -> driver.getClass() == RegistrationDriver.class).toList();
    }

    public static class SelfRegisteringDriver extends RegistrationDriver {
        static int instances;
        static {
            try {
                DriverManager.registerDriver(new SelfRegisteringDriver());
            } catch (final SQLException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        public SelfRegisteringDriver() {
            instances++;
        }
    }

    public static class ChildDriver extends RegistrationDriver {
        public static int instances;

        public ChildDriver() {
            instances++;
        }
    }

    public static final class CtorThrowingDriver extends RegistrationDriver {
        public CtorThrowingDriver() {
            throw new RuntimeException("ABACUS_TEST_DRIVER_CTOR_BOOM");
        }
    }

    public static class RegistrationDriver implements Driver {
        static final String URL = "jdbc:abacus-registration-test:db";

        @Override
        public Connection connect(final String url, final java.util.Properties info) {
            return acceptsURL(url) ? mock(Connection.class) : null;
        }

        @Override
        public boolean acceptsURL(final String url) {
            return URL.equals(url);
        }

        @Override
        public java.sql.DriverPropertyInfo[] getPropertyInfo(final String url, final java.util.Properties info) {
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

    private static void assertResolvesToVendorDriver(final Method m, final String url, final String expectedSubstring, final String fullClassName)
            throws Exception {
        try {
            final Class<?> driverClass = (Class<?>) m.invoke(null, url);
            assertEquals(fullClassName, driverClass.getName(), "URL '" + url + "' should resolve to " + fullClassName);
        } catch (final InvocationTargetException ex) {
            final Throwable cause = ex.getCause();
            assertNotNull(cause);
            assertTrue(cause.getMessage() != null && cause.getMessage().contains(expectedSubstring),
                    "URL '" + url + "' should attempt to load a driver whose name contains '" + expectedSubstring + "' but got: " + cause.getMessage());
        }
    }
}
