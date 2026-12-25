package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.modifier.Ownership;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.MethodCall;

/**
 * A URL-only {@code createConnection} with two copies of the JDBC driver: one in the shared loader that also defines this
 * library, and a web application's own copy as the thread context loader.
 */
@Tag("integration")
class JdbcUtilUrlDriverCopySelectionTest extends TestBase {

    // URL inference prefers the shared copy, even after deregistration. A context-only copy would also
    // connect successfully through Driver.connect, so verify which loader actually supplied the connection.
    @Test
    void createConnectionByUrl_driverCopyInTheContextLoader_usesTheCopyVisibleToTheLibrary() throws Exception {
        // DriverManager discovers drivers only once, on first use, through the context loader. Let it find this class path's
        // drivers first: discovery under the web application's loader would leave later tests in this JVM without H2.
        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));

        final Path driverJar = codeSource(org.h2.Driver.class);
        final Thread thread = Thread.currentThread();
        final ClassLoader previousContextLoader = thread.getContextClassLoader();

        try (URLClassLoader shared = classPathLoaderWithoutTestClasses();
             URLClassLoader webApplication = new URLClassLoader(new URL[] { driverJar.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
            final Class<?> sharedDriver = Class.forName("org.h2.Driver", true, shared);
            // The shared copy is initialized (it registers itself), then deregistered, as by an undeployed application.
            sharedDriver.getMethod("unload").invoke(null);

            thread.setContextClassLoader(webApplication);

            try {
                final Class<?> jdbcUtil = shared.loadClass(JdbcUtil.class.getName());
                final Method createConnection = jdbcUtil.getMethod("createConnection", String.class, String.class, String.class);

                try (Connection connection = (Connection) createConnection.invoke(null, "jdbc:h2:mem:sharedDriverCopy" + System.nanoTime(), "sa", "")) {
                    assertSame(shared, connection.getClass().getClassLoader());
                }

                final Method named = jdbcUtil.getMethod("createConnection", String.class, String.class, String.class, String.class);
                try (Connection connection = (Connection) named.invoke(null, "org.h2.Driver", "jdbc:h2:mem:contextDriverCopy" + System.nanoTime(), "sa", "")) {
                    assertSame(webApplication, connection.getClass().getClassLoader());
                }
            } finally {
                thread.setContextClassLoader(previousContextLoader);
                webApplication.loadClass("org.h2.Driver").getMethod("unload").invoke(null);
                deregisterDriversOf(shared);
            }
        }

        assertTrue(Collections.list(DriverManager.getDrivers()).stream().anyMatch(org.h2.Driver.class::isInstance));
    }

    // DriverManager lets only code whose loader sees a driver class list or deregister its drivers: use a class defined in a
    // child of the shared loader.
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

        // Listing initializes the shared copies of other registered drivers, which register themselves: list twice.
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

    /** The test class path without the test classes, with no application loader as parent. */
    private static URLClassLoader classPathLoaderWithoutTestClasses() throws Exception {
        final Path testClasses = codeSource(JdbcUtilUrlDriverCopySelectionTest.class);
        final List<URL> entries = new ArrayList<>();

        for (final String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.isEmpty()) {
                continue;
            }

            final Path path = Path.of(entry).toAbsolutePath();

            if (!path.equals(testClasses)) {
                entries.add(path.toUri().toURL());
            }
        }

        return new URLClassLoader(entries.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }
}
