package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

import com.mchange.v2.c3p0.ComboPooledDataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

@Tag("base-test")
class JdbcUtilDataSourceFactoryTest {
    private static final String URL = "jdbc:factory-test:pool";

    @Test
    void hikariFactory_passesConnectionAndPoolOptionsToTheConstructor() {
        final AtomicReference<HikariConfig> config = new AtomicReference<>();
        try (MockedConstruction<HikariDataSource> pools = mockConstruction(HikariDataSource.class,
                (pool, context) -> config.set((HikariConfig) context.arguments().getFirst()))) {
            final DataSource result = JdbcUtil.createHikariDataSource(URL, "user", "pass", 2, 7);
            assertSame(pools.constructed().getFirst(), result);
            assertEquals(URL, config.get().getJdbcUrl());
            assertEquals("user", config.get().getUsername());
            assertEquals("pass", config.get().getPassword());
            assertEquals(2, config.get().getMinimumIdle());
            assertEquals(7, config.get().getMaximumPoolSize());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void c3p0Factory_appliesPoolSizesOnlyWhenSupplied(final boolean sized) {
        try (MockedConstruction<ComboPooledDataSource> pools = mockConstruction(ComboPooledDataSource.class)) {
            final DataSource result = createPool(sized);
            final ComboPooledDataSource pool = pools.constructed().getFirst();
            assertSame(pool, result);
            verify(pool).setJdbcUrl(URL);
            verify(pool).setUser("user");
            verify(pool).setPassword("pass");
            if (sized) {
                verify(pool).setMinPoolSize(2);
                verify(pool).setMaxPoolSize(7);
            } else {
                verify(pool, never()).setMinPoolSize(anyInt());
                verify(pool, never()).setMaxPoolSize(anyInt());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void c3p0Factory_configurationFailureStopsSubsequentSetters(final boolean sized) {
        final IllegalStateException failure = new IllegalStateException("pool rejected URL");
        try (MockedConstruction<ComboPooledDataSource> pools = mockConstruction(ComboPooledDataSource.class,
                (pool, context) -> doThrow(failure).when(pool).setJdbcUrl(URL))) {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> createPool(sized)));
            verify(pools.constructed().getFirst(), never()).setUser("user");
            verify(pools.constructed().getFirst()).close();
        }
    }

    @Test
    void c3p0Factory_setupAndCleanupFailures_keepSetupPrimary() {
        final IllegalArgumentException setup = new IllegalArgumentException("invalid size");
        final IllegalStateException cleanup = new IllegalStateException("close failed");
        final AssertionError log = new AssertionError("logger failed");
        try (var pools = mockConstruction(ComboPooledDataSource.class, (pool, context) -> {
            doThrow(setup).when(pool).setMaxPoolSize(7);
            doThrow(cleanup).when(pool).close();
        })) {
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to create C3P0", new AtomicInteger(), () -> log,
                    () -> assertSame(setup, assertThrows(IllegalArgumentException.class, () -> createPool(true))));
            assertEquals(1, pools.constructed().size());
            assertArrayEquals(new Throwable[] { cleanup, log }, setup.getSuppressed());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void hikariFactory_successLoggingFails_closesUndeliveredPool(final boolean sized) {
        final AssertionError failure = new AssertionError("appender");
        try (var pools = mockConstruction(HikariDataSource.class)) {
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Created HikariDataSource", new AtomicInteger(), () -> failure,
                    () -> assertSame(failure, assertThrows(AssertionError.class, () -> {
                        if (sized) {
                            JdbcUtil.createHikariDataSource(URL, "user", "pass", 2, 7);
                        } else {
                            JdbcUtil.createHikariDataSource(URL, "user", "pass");
                        }
                    })));
            verify(pools.constructed().getFirst()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void c3p0Factory_successLoggingFails_closesUndeliveredPool(final boolean sized) {
        final AssertionError failure = new AssertionError("appender");
        try (var pools = mockConstruction(ComboPooledDataSource.class)) {
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Created C3P0", new AtomicInteger(), () -> failure,
                    () -> assertSame(failure, assertThrows(AssertionError.class, () -> createPool(sized))));
            verify(pools.constructed().getFirst()).close();
        }
    }

    private static DataSource createPool(final boolean sized) {
        return sized ? JdbcUtil.createC3p0DataSource(URL, "user", "pass", 2, 7) : JdbcUtil.createC3p0DataSource(URL, "user", "pass");
    }
}
