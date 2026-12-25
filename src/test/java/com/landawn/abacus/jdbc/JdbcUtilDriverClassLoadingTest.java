package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * A web application's loader defines this library or its JDBC driver, while abacus-common (or this library) is loaded by
 * a parent loader that cannot see the driver.
 */
@Tag("integration")
class JdbcUtilDriverClassLoadingTest extends TestBase {

    // Regression: createConnection(url, ...) loaded the URL's driver through abacus-common's ClassUtil.forName, which resolves
    // through abacus-common's loader and failed with IllegalArgumentException, although createConnection(driverClassName, ...)
    // found the same driver through the context loader.
    @Test
    void createConnectionByUrl_driverVisibleOnlyToTheLibraryAndContextLoader_isLoaded() throws Exception {
        // DriverManager discovers drivers only once, on first use, through the context loader. Let it find this class path's
        // drivers first: discovery under the application's loader would leave later tests in this JVM without H2.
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
                // Deregister the application's copy of the driver (DriverManager lets only its own loader do that).
                application.loadClass("org.h2.Driver").getMethod("unload").invoke(null);
            }
        }

        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));
    }

    // Regression: with the Oracle driver in a child loader of this library's, the default SQL extractor's instanceof check of
    // an Oracle statement threw NoClassDefFoundError, which escaped the SQL performance log after the statement had succeeded.
    @Test
    void defaultSqlExtractor_oracleStatementFromALoaderTheLibraryCannotSee_fallsBackToToString() throws Exception {
        final Path libraryClasses = codeSource(JdbcUtil.class);
        final Path oracleJar = codeSource(oracle.jdbc.internal.OraclePreparedStatement.class);

        try (URLClassLoader shared = classPathLoaderWithout(Set.of(libraryClasses, oracleJar));
             URLClassLoader library = new URLClassLoader(new URL[] { libraryClasses.toUri().toURL() }, shared)) {
            final Class<?> jdbcUtil = library.loadClass(JdbcUtil.class.getName());
            assertSame(library, jdbcUtil.getClassLoader());
            final Object extractor = jdbcUtil.getField("DEFAULT_SQL_EXTRACTOR").get(null);
            final Method apply = shared.loadClass("com.landawn.abacus.util.Throwables$Function").getMethod("apply", Object.class);

            // A statement class of the Oracle driver's package, defined where the library's loader cannot resolve Oracle types.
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

    // Regression: an oracle.sql.TIMESTAMP of another copy of the Oracle driver (a web application's own ojdbc beside the one
    // visible to this library) was cast to this library's oracle.sql.Datum, so every read failed with ClassCastException.
    @Test
    void getColumnValue_oracleTimestampOfADriverCopyTheLibraryCannotCast_isReadThroughTheDriver() throws Exception {
        final Class<?> foreignTimestampType = new ByteBuddy().subclass(Object.class)
                .name("oracle.sql.TIMESTAMP")
                .make()
                .load(ClassLoader.getPlatformClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        final Object foreignTimestamp = foreignTimestampType.getDeclaredConstructor().newInstance();
        final java.sql.Timestamp expected = java.sql.Timestamp.valueOf("2026-12-15 10:20:30.123456789");
        final java.sql.ResultSet rs = (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { java.sql.ResultSet.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "getObject" -> foreignTimestamp;
                    case "getTimestamp" -> expected;
                    default -> throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
                });

        assertEquals(expected, JdbcUtil.getColumnValue(rs, 1));
        @SuppressWarnings("deprecation")
        final Object byLabel = JdbcUtil.getColumnValue(rs, "created");
        assertEquals(expected, byLabel);

        // The parent may have no Oracle driver at all. Resolving Datum then raises a LinkageError.
        final Path libraryClasses = codeSource(JdbcUtil.class);
        final Path oracleJar = codeSource(oracle.jdbc.internal.OraclePreparedStatement.class);
        try (URLClassLoader shared = classPathLoaderWithout(Set.of(libraryClasses, oracleJar));
             URLClassLoader library = new URLClassLoader(new URL[] { libraryClasses.toUri().toURL() }, shared)) {
            final Class<?> jdbcUtil = library.loadClass(JdbcUtil.class.getName());
            assertSame(library, jdbcUtil.getClassLoader());
            assertEquals(expected, jdbcUtil.getMethod("getColumnValue", java.sql.ResultSet.class, int.class).invoke(null, rs, 1));
            assertEquals(expected, jdbcUtil.getMethod("getColumnValue", java.sql.ResultSet.class, String.class).invoke(null, rs, "created"));
        }
    }

    private static Path codeSource(final Class<?> cls) throws URISyntaxException {
        return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath();
    }

    /** The test class path without the given entries (and without the test classes), with no application loader as parent. */
    private static URLClassLoader classPathLoaderWithout(final Set<Path> excluded) throws Exception {
        final Path testClasses = codeSource(JdbcUtilDriverClassLoadingTest.class);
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
}
