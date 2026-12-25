package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * The JDBC driver is visible only to the thread context class loader (a web application's own driver jar), while this
 * library is loaded by a parent loader that cannot see it. DriverManager hands this library only drivers its own loader
 * sees, so the connection must be opened through the driver class itself.
 */
@Tag("integration")
class JdbcUtilForeignDriverConnectionTest extends TestBase {

    private static final String H2_DRIVER = "org.h2.Driver";

    // Regression: the URL-only overload fell back to the context loader's driver class, which was then neither registered
    // nor usable through DriverManager: "No suitable driver".
    @Test
    void createConnectionByUrl_driverVisibleOnlyToTheContextLoader_connectsThroughThatDriver() throws Exception {
        runWithDriverOnlyInContextLoader((createConnection, webApplication) -> {
            final Method byUrl = createConnection.getDeclaringClass().getMethod("createConnection", String.class, String.class, String.class);

            try (Connection connection = (Connection) byUrl.invoke(null, "jdbc:h2:mem:contextOnlyDriverByUrl" + System.nanoTime(), "sa", "")) {
                assertConnectionFrom(webApplication, connection);
            }
        });
    }

    // Regression: same failure for the driver-class-name overload, which loads the class through the context loader first.
    @Test
    void createConnectionByDriverClassName_driverVisibleOnlyToTheContextLoader_connectsThroughThatDriver() throws Exception {
        runWithDriverOnlyInContextLoader((createConnection, webApplication) -> {
            // Twice: the second call reuses the cached driver instance.
            for (int i = 0; i < 2; i++) {
                try (Connection connection = (Connection) createConnection.invoke(null, H2_DRIVER, "jdbc:h2:mem:contextOnlyDriverByName" + System.nanoTime(),
                        "sa", "")) {
                    assertConnectionFrom(webApplication, connection);
                }
            }
        });
    }

    @Test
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

    private interface Scenario {
        void run(Method createConnectionByDriverClassName, ClassLoader webApplication) throws Exception;
    }

    private static void runWithDriverOnlyInContextLoader(final Scenario scenario) throws Exception {
        // DriverManager discovers drivers only once, on first use, through the context loader. Let it find this class path's
        // drivers first: discovery under the web application's loader would leave later tests in this JVM without H2.
        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));

        final Path driverJar = codeSource(org.h2.Driver.class);
        final Thread thread = Thread.currentThread();
        final ClassLoader previousContextLoader = thread.getContextClassLoader();

        try (URLClassLoader shared = classPathLoaderWithout(driverJar);
             URLClassLoader webApplication = new URLClassLoader(new URL[] { driverJar.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
            final Class<?> jdbcUtil = shared.loadClass(JdbcUtil.class.getName());
            assertSame(shared, jdbcUtil.getClassLoader());
            assertThrows(ClassNotFoundException.class, () -> Class.forName(H2_DRIVER, false, shared));

            thread.setContextClassLoader(webApplication);

            try {
                scenario.run(jdbcUtil.getMethod("createConnection", String.class, String.class, String.class, String.class), webApplication);
            } finally {
                thread.setContextClassLoader(previousContextLoader);
                // Initializing the web application's copy registers it; only its own loader may deregister it.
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

    private static Path codeSource(final Class<?> cls) throws URISyntaxException {
        return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath();
    }

    /** The test class path without {@code excluded} (and without the test classes), with no application loader as parent. */
    private static URLClassLoader classPathLoaderWithout(final Path excluded) throws Exception {
        final Path testClasses = codeSource(JdbcUtilForeignDriverConnectionTest.class);
        final List<URL> entries = new ArrayList<>();

        for (final String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.isEmpty()) {
                continue;
            }

            final Path path = Path.of(entry).toAbsolutePath();

            if (!path.equals(excluded) && !path.equals(testClasses)) {
                entries.add(path.toUri().toURL());
            }
        }

        return new URLClassLoader(entries.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }
}
