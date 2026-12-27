package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.function.TriConsumer;
import com.mchange.v2.c3p0.impl.NewProxyPreparedStatement;
import com.zaxxer.hikari.pool.HikariProxyPreparedStatement;

import oracle.jdbc.internal.OraclePreparedStatement;
import oracle.jdbc.internal.OracleStatement;

class JdbcUtilLoggingTest extends JdbcUtilTestSupport {

    @Test
    void executeUpdate_sqlExtractorErrorRemainsVisibleAfterSuccessfulExecution() throws SQLException {
        final AssertionError failure = new AssertionError("extractor");
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            throw new AssertionError("handler must not run after an extractor error");
        });
        JdbcUtil.setSqlExtractor(stmt -> {
            throw failure;
        });
        when(mockPreparedStatement.executeUpdate()).thenReturn(1);

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeUpdate(mockPreparedStatement)));
        verify(mockPreparedStatement).executeUpdate();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void oracleSqlExtractionUsesOriginalSqlAndFallsBackAfterDriverFailure(final boolean failed) throws SQLException {
        final oracle.jdbc.internal.OraclePreparedStatement statement = mock(oracle.jdbc.internal.OraclePreparedStatement.class);
        when(statement.toString()).thenReturn("driver fallback");
        if (failed) {
            when(statement.getOriginalSql()).thenThrow(new SQLException("original SQL unavailable"));
        } else {
            when(statement.getOriginalSql()).thenReturn("SELECT 42 FROM DUAL");
        }

        assertEquals(failed ? "driver fallback" : "SELECT 42 FROM DUAL", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(statement));
        verify(statement).getOriginalSql();
    }

    @ParameterizedTest(name = "{0} clears parameters, logging={1}")
    @MethodSource("executionModes")
    void execute_loggingMode_preservesResultsAndClearsParameters(final ExecutionOperation operation, final boolean logging) throws SQLException {
        final List<String> loggedSql = new ArrayList<>();
        final List<Statement> extractedStatements = new ArrayList<>();
        JdbcUtil.setSqlExtractor(stmt -> {
            extractedStatements.add(stmt);
            return "SELECT 42";
        });
        JdbcUtil.setSqlPerfLogThresholdMillis(0);
        if (logging) {
            JdbcUtil.setSqlLogHandler((sql, start, end) -> loggedSql.add(sql));
        } else {
            JdbcUtil.disableSqlPerfLogGlobally();
        }
        when(mockPreparedStatement.executeUpdate()).thenReturn(3);
        when(mockPreparedStatement.executeLargeUpdate()).thenReturn((long) Integer.MAX_VALUE + 1);
        when(mockPreparedStatement.execute()).thenReturn(true);

        switch (operation) {
            case QUERY -> {
                try (ResultSet result = JdbcUtil.executeQuery(mockPreparedStatement)) {
                    assertNotNull(result);
                }
                verify(mockResultSet).close();
            }
            case UPDATE -> assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
            case LARGE_UPDATE -> assertEquals((long) Integer.MAX_VALUE + 1, JdbcUtil.executeLargeUpdate(mockPreparedStatement));
            case EXECUTE -> assertTrue(JdbcUtil.execute(mockPreparedStatement));
        }

        assertEquals(logging ? List.of("SELECT 42") : List.of(), loggedSql);
        assertEquals(logging ? List.of(mockPreparedStatement) : List.of(), extractedStatements);
        verify(mockPreparedStatement).clearParameters();
    }

    @ParameterizedTest(name = "global SQL logging enabled={0}")
    @ValueSource(booleans = { false, true })
    void logSql_globalSwitch_controlsEmittedMessages(final boolean enabled) {
        withSqlLogCapture((logger, messages) -> {
            JdbcUtil.enableSqlLog();
            if (!enabled) {
                JdbcUtil.disableSqlLogGlobally();
            }

            JdbcUtil.logSql("SELECT 42");

            assertEquals(enabled ? List.of("[SQL]: SELECT 42") : List.of(), messages);
        });
    }

    @Test
    void logLengthLimitsAreIndependentAndLeaveHandlerTextIntact() {
        final String sql = "SELECT amount FROM invoice";
        final List<String> handled = new ArrayList<>();
        withSqlLogCapture((logger, messages) -> {
            JdbcUtil.enableSqlLog(9);
            JdbcUtil.setSqlExtractor(stmt -> sql);
            JdbcUtil.setSqlLogHandler((text, start, end) -> handled.add(text));

            JdbcUtil.logSql(sql);
            JdbcUtil.handleSqlLog(mockStatement, new SqlLogConfig(0L, 16), 1L, System.nanoTime(), null);

            assertEquals(2, messages.size());
            assertEquals("[SQL]: SELECT...", messages.get(0));
            assertTrue(messages.get(1).startsWith("[SQL-PERF]: "));
            assertTrue(messages.get(1).endsWith(" ms, SELECT amount..."));
            assertEquals(List.of(sql), handled);
        });
    }

    @Test
    void disablingPerformanceLogGloballyKeepsRegisteredHandlerActive() throws SQLException {
        final List<String> handled = new ArrayList<>();
        JdbcUtil.setSqlPerfLogThresholdMillis(0);
        JdbcUtil.setSqlExtractor(stmt -> "UPDATE invoice SET paid = TRUE");
        JdbcUtil.setSqlLogHandler((sql, start, end) -> handled.add(sql));
        JdbcUtil.disableSqlPerfLogGlobally();
        when(mockPreparedStatement.executeUpdate()).thenReturn(2);

        assertEquals(2, JdbcUtil.executeUpdate(mockPreparedStatement));
        assertEquals(List.of("UPDATE invoice SET paid = TRUE"), handled);
        verify(mockPreparedStatement).clearParameters();
    }

    @Test
    void infoLevelAndUnmetPerformanceThresholdSkipLoggingAndExtraction() {
        withSqlLogCapture((logger, messages) -> {
            logger.setLevel(Level.INFO);
            JdbcUtil.enableSqlLog();
            JdbcUtil.setSqlExtractor(stmt -> {
                throw new AssertionError("A statement below the threshold should not be inspected");
            });

            JdbcUtil.logSql("SELECT 42");
            final SqlLogConfig disabled = new SqlLogConfig(Long.MAX_VALUE, 16);
            assertFalse(JdbcUtil.isToHandleSqlLog(disabled));
            JdbcUtil.handleSqlLog(mockStatement, disabled, 1L, System.nanoTime(), null);

            assertTrue(messages.isEmpty());

            JdbcUtil.setSqlLogHandler((sql, start, end) -> messages.add(sql));
            assertTrue(JdbcUtil.isToHandleSqlLog(disabled));
        });
    }

    private static void withSqlLogCapture(final BiConsumer<Logger, List<String>> check) {
        final List<String> messages = new ArrayList<>();
        final AbstractAppender appender = new AbstractAppender("jdbc-unit-log-capture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        final Logger logger = (Logger) LogManager.getLogger("com.landawn.abacus.SQL");
        final Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        try {
            logger.setLevel(Level.DEBUG);
            check.accept(logger, messages);
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    public void testSqlExtractorFailureDoesNotMaskDatabaseFailure() throws SQLException {
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            // Enable the SQL logging path.
        });
        JdbcUtil.setSqlExtractor(stmt -> {
            throw new SQLException("extractor failure");
        });
        when(mockPreparedStatement.executeUpdate()).thenThrow(new SQLException("database failure"));

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.executeUpdate(mockPreparedStatement));

        assertEquals("database failure", thrown.getMessage());
    }

    @Test
    public void testSqlLogHandlerFailureDoesNotFailSuccessfulExecution() throws SQLException {
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            throw new IllegalStateException("handler failure");
        });
        when(mockPreparedStatement.executeUpdate()).thenReturn(3);

        assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
    }

    @Test
    void disabledLogSettings_keepNewLengthsWithoutReenablingEitherLog() {
        JdbcUtil.setSqlLogEnabled(false, 64);
        JdbcUtil.setSqlLogEnabled(false, 96);
        JdbcUtil.setSqlPerfLogThresholdMillis(-1, 128);
        JdbcUtil.setSqlPerfLogThresholdMillis(-1, 256);
        assertEquals(new SqlLogConfig(false, 96), JdbcUtil.sqlLogConfig());
        assertEquals(new SqlLogConfig(-1L, 256), JdbcUtil.sqlPerfLogConfig());
    }

    @Test
    void settingsRemainEffectiveWhenDebugLoggingIsDisabled() {
        final Logger logger = (Logger) LogManager.getLogger(JdbcUtil.class);
        final Level previous = logger.getLevel();
        try {
            logger.setLevel(Level.WARN);
            JdbcUtil.setSqlLogEnabled(true, 73);
            JdbcUtil.setSqlPerfLogThresholdMillis(9, 139);
            assertEquals(new SqlLogConfig(true, 73), JdbcUtil.sqlLogConfig());
            assertEquals(new SqlLogConfig(9L, 139), JdbcUtil.sqlPerfLogConfig());
        } finally {
            logger.setLevel(previous);
        }
    }

    @Test
    public void testTurnOffSqlLogGlobally() {
        JdbcUtil.disableSqlLogGlobally();
        assertFalse(JdbcUtil.isSqlLogAllowed);
    }

    @Test
    public void testTurnOffSqlPerfLogGlobally() {
        JdbcUtil.disableSqlPerfLogGlobally();
        assertFalse(JdbcUtil.isSqlPerfLogAllowed);
    }

    @Test
    public void testTurnOffDaoMethodPerfLogGlobally() {
        JdbcUtil.disableDaoMethodPerfLogGlobally();
        assertFalse(JdbcUtil.isDaoMethodPerfLogAllowed);
    }

    @Test
    public void testEnableSqlLog() {
        JdbcUtil.enableSqlLog();
        assertTrue(JdbcUtil.isSqlLogEnabled());

        JdbcUtil.enableSqlLog(2048);
        assertTrue(JdbcUtil.isSqlLogEnabled());
    }

    // enableSqlLog with negative maxSqlLogLength
    @Test
    public void testEnableSqlLog_NegativeMaxLength() {
        assertDoesNotThrow(() -> JdbcUtil.enableSqlLog(-1));
    }

    // Regression: the SQL-log thread-locals had initial values, so reading them (as every statement execution does) left a
    // SqlLogConfig on each pooled thread, which kept a web application's class loader reachable after undeploy. A thread
    // holds a value only while its settings differ from the defaults.
    @Test
    public void testSqlLogThreadLocalsHoldNoValueAtDefaults() throws Exception {
        final List<Object> held = new ArrayList<>();
        final Thread thread = new Thread(() -> {
            assertFalse(JdbcUtil.isSqlLogEnabled());
            assertEquals(JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS, JdbcUtil.getSqlPerfLogThresholdMillis());
            JdbcUtil.logSql("SELECT 1");
            held.add(JdbcUtil.isSQLLogEnabled_TL.get());
            held.add(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());

            JdbcUtil.enableSqlLog(64);
            JdbcUtil.setSqlPerfLogThresholdMillis(5);
            assertTrue(JdbcUtil.isSqlLogEnabled());
            assertEquals(64, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            assertEquals(5, JdbcUtil.getSqlPerfLogThresholdMillis());

            JdbcUtil.setSqlLogEnabled(false, JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH);
            JdbcUtil.setSqlPerfLogThresholdMillis(JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS);
            held.add(JdbcUtil.isSQLLogEnabled_TL.get());
            held.add(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());
        });

        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(30));

        assertEquals(4, held.size());
        held.forEach(org.junit.jupiter.api.Assertions::assertNull);
    }

    @Test
    public void testDisableSqlLog() {
        JdbcUtil.enableSqlLog();
        assertTrue(JdbcUtil.isSqlLogEnabled());

        JdbcUtil.disableSqlLog();
        assertFalse(JdbcUtil.isSqlLogEnabled());
    }

    @Test
    void disableSqlLogRemovesThreadLocalEvenAfterCustomMaxLength() {
        try {
            JdbcUtil.enableSqlLog(4096);
            assertTrue(JdbcUtil.isSqlLogEnabled());
            assertEquals(4096, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            assertNotNull(JdbcUtil.isSQLLogEnabled_TL.get());

            JdbcUtil.disableSqlLog();
            assertFalse(JdbcUtil.isSqlLogEnabled());
            assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
        } finally {
            JdbcUtil.disableSqlLog();
        }
    }

    @Test
    public void testIsSqlLogEnabled() {
        JdbcUtil.disableSqlLog();
        assertFalse(JdbcUtil.isSqlLogEnabled());

        JdbcUtil.enableSqlLog();
        assertTrue(JdbcUtil.isSqlLogEnabled());
    }

    @Test
    public void testHandleSqlLogUsesMonotonicElapsedTimeForHandler() throws Exception {
        final long[] timestamps = new long[2];
        final long startTimeMillis = 1_000L;
        final long startTimeNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(25);

        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            timestamps[0] = start;
            timestamps[1] = end;
        });

        try {
            JdbcUtil.handleSqlLog(mockStatement, new SqlLogConfig(-1L, 128), startTimeMillis, startTimeNanos, null);
        } finally {
            JdbcUtil.clearSqlLogHandler();
        }

        assertEquals(startTimeMillis, timestamps[0]);
        assertTrue(timestamps[1] - timestamps[0] >= 20L);
    }

    @Test
    public void testGetSqlExtractor() {
        Throwables.Function<Statement, String, SQLException> extractor = JdbcUtil.getSqlExtractor();
        assertNotNull(extractor);
        // The default extractor should be the built-in DEFAULT_SQL_EXTRACTOR
        assertEquals(JdbcUtil.DEFAULT_SQL_EXTRACTOR, extractor, "initial extractor should be the default");
    }

    @Test
    public void testSetSqlExtractor() throws SQLException {
        Throwables.Function<Statement, String, SQLException> customExtractor = stmt -> "custom sql";
        JdbcUtil.setSqlExtractor(customExtractor);

        assertEquals(customExtractor, JdbcUtil.getSqlExtractor());

        // Reset to default
        JdbcUtil.setSqlExtractor(JdbcUtil.DEFAULT_SQL_EXTRACTOR);
    }

    @Test
    public void testGetSqlLogHandler() {
        TriConsumer<String, Long, Long> handler = JdbcUtil.getSqlLogHandler();
        // Initially null
        assertNull(handler);
    }

    @Test
    public void testSetSqlLogHandler() {
        TriConsumer<String, Long, Long> handler = (sql, start, end) -> {
            // Custom logging
        };

        JdbcUtil.setSqlLogHandler(handler);
        assertEquals(handler, JdbcUtil.getSqlLogHandler());

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setSqlLogHandler(null));
    }

    @Test
    void removingTheHandlerStopsCallbacksWithoutChangingThreadSettings() throws SQLException {
        final AtomicInteger calls = new AtomicInteger();
        JdbcUtil.enableSqlLog();
        JdbcUtil.setSqlPerfLogThresholdMillis(-1);
        JdbcUtil.setSqlLogHandler((sql, start, end) -> calls.incrementAndGet());

        JdbcUtil.executeUpdate(mockPreparedStatement);
        JdbcUtil.clearSqlLogHandler();
        JdbcUtil.clearSqlLogHandler();
        JdbcUtil.executeUpdate(mockPreparedStatement);

        assertEquals(1, calls.get());
        assertNull(JdbcUtil.getSqlLogHandler());
        assertTrue(JdbcUtil.isSqlLogEnabled());
        assertEquals(-1, JdbcUtil.getSqlPerfLogThresholdMillis());
        assertFalse(JdbcUtil.isToHandleSqlLog(JdbcUtil.sqlPerfLogConfig()));
    }

    @Test
    void throwingDiagnosticLoggerCannotDiscardSuccessfulStatement() throws SQLException {
        final AtomicInteger failures = new AtomicInteger();
        JdbcUtil.setSqlExtractor(stmt -> {
            throw new SQLException("no SQL available");
        });
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            assertEquals("", sql);
            throw new IllegalStateException("handler failed");
        });
        when(mockPreparedStatement.executeUpdate()).thenReturn(3);

        FailingLogAppender.withLoggerFailingOn("Failed to", failures,
                () -> assertEquals(3, assertDoesNotThrow(() -> JdbcUtil.executeUpdate(mockPreparedStatement))));

        assertEquals(2, failures.get());
        verify(mockPreparedStatement).clearParameters();
    }

    // Log4j can run application filters during isDebugEnabled/isInfoEnabled, before an appender is called.
    @ParameterizedTest
    @ValueSource(strings = { "prepare", "execute", "handler", "interrupt" })
    void failedLogLevelCheckCannotPreventAnUpdateOrDiscardItsResult(final String stage) throws SQLException {
        final Thread testThread = Thread.currentThread();
        final Level target = "prepare".equals(stage) ? Level.DEBUG : Level.INFO;
        final AtomicInteger failures = new AtomicInteger();
        final AbstractFilter filter = new AbstractFilter() {
            @Override
            public Result filter(final Logger logger, final Level level, final Marker marker, final Object message, final Throwable error) {
                if (Thread.currentThread() == testThread && level == target && "com.landawn.abacus.SQL".equals(logger.getName())) {
                    failures.incrementAndGet();
                    if ("interrupt".equals(stage)) {
                        throw JdbcFailures.rethrow(new InterruptedException("filter interrupted"));
                    }
                    throw new IllegalStateException("log filter failed");
                }
                return Result.NEUTRAL;
            }
        };
        final var configuration = ((LoggerContext) LogManager.getContext(false)).getConfiguration();
        final List<String> logged = new ArrayList<>();
        JdbcUtil.enableSqlLog();
        JdbcUtil.setSqlPerfLogThresholdMillis(0);
        JdbcUtil.setSqlExtractor(stmt -> "update t set a = 1");
        final boolean handler = "handler".equals(stage) || "interrupt".equals(stage);
        if (handler) {
            JdbcUtil.setSqlLogHandler((sql, start, end) -> logged.add(sql));
        }
        when(mockPreparedStatement.executeUpdate()).thenReturn(3);

        filter.start();
        configuration.addFilter(filter);
        try {
            assertEquals(3, JdbcUtil.executeUpdate(mockConnection, "update t set a = 1"));
            assertEquals("interrupt".equals(stage), Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            configuration.removeFilter(filter);
            filter.stop();
        }
        assertTrue(failures.get() > 0);
        assertEquals(handler ? List.of("update t set a = 1") : List.of(), logged);
        verify(mockPreparedStatement).executeUpdate();
        verify(mockPreparedStatement).clearParameters();
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "commit", "rollback", "savepoint" })
    void springCompletionRunsRemainingActionsEvenWhenTheFirstWarningFails(final String mode) {
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger completed = new AtomicInteger();
        final Runnable failingAction = () -> {
            throw new IllegalStateException("action failed");
        };
        TransactionSynchronizationManager.initSynchronization();
        try {
            final TransactionSynchronization synchronization = JdbcUtil.SpringRollbackActions.registerFirst(null);
            final Object savepoint = new Object();

            if ("commit".equals(mode)) {
                JdbcUtil.runAfterCommit(mockDataSource, null, failingAction);
                JdbcUtil.runAfterCommit(mockDataSource, null, completed::incrementAndGet);
            } else {
                if ("savepoint".equals(mode)) {
                    synchronization.savepoint(savepoint);
                }
                JdbcUtil.registerSpringRollbackAction(mockDataSource, completed::incrementAndGet);
                JdbcUtil.registerSpringRollbackAction(mockDataSource, failingAction);
            }

            FailingLogAppender.withLoggerFailingOn("Failed to run", failures, () -> {
                switch (mode) {
                    case "commit" -> synchronization.afterCommit();
                    case "rollback" -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                    default -> synchronization.savepointRollback(savepoint);
                }
            });

            assertEquals(1, failures.get());
            assertEquals(1, completed.get());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    // sqlPerfLogThresholdMillis with custom maxLogLength
    @Test
    public void testSetMinExecutionTimeForSqlPerfLog_WithMaxLength() {
        assertDoesNotThrow(() -> JdbcUtil.setSqlPerfLogThresholdMillis(100, 512));
    }

    @Test
    public void testSetMinExecutionTimeForSqlPerfLog() {
        JdbcUtil.setSqlPerfLogThresholdMillis(500);
        assertEquals(500, JdbcUtil.getSqlPerfLogThresholdMillis());

        JdbcUtil.setSqlPerfLogThresholdMillis(1000, 2048);
        assertEquals(1000, JdbcUtil.getSqlPerfLogThresholdMillis());
    }

    @Test
    public void testGetMinExecutionTimeForSqlPerfLog() {
        long defaultTime = JdbcUtil.getSqlPerfLogThresholdMillis();
        assertTrue(defaultTime >= 0);
    }

    @Test
    public void testRunWithSqlLogDisabled() {
        JdbcUtil.enableSqlLog();

        JdbcUtil.runWithSqlLogDisabled(() -> {
            assertFalse(JdbcUtil.isSqlLogEnabled());
        });

        assertTrue(JdbcUtil.isSqlLogEnabled());
    }

    @Test
    public void testRunWithSqlLogDisabled_RestoresStateChangedByAction() {
        JdbcUtil.enableSqlLog(123);
        JdbcUtil.disableSqlLog();
        assertNull(JdbcUtil.isSQLLogEnabled_TL.get());

        JdbcUtil.runWithSqlLogDisabled(() -> {
            JdbcUtil.enableSqlLog(7);
            assertTrue(JdbcUtil.isSqlLogEnabled());
        });

        assertFalse(JdbcUtil.isSqlLogEnabled());
        assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength);
        assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
    }

    // runWithSqlLogDisabled when log already disabled
    @Test
    public void testRunWithSqlLogDisabled_WhenAlreadyDisabled() {
        JdbcUtil.disableSqlLog();
        assertFalse(JdbcUtil.isSqlLogEnabled());

        boolean[] ran = { false };
        JdbcUtil.runWithSqlLogDisabled(() -> ran[0] = true);
        assertTrue(ran[0]);
        assertFalse(JdbcUtil.isSqlLogEnabled());
    }

    @Test
    public void testCallWithSqlLogDisabled() {
        JdbcUtil.enableSqlLog();

        String result = JdbcUtil.callWithSqlLogDisabled(() -> {
            assertFalse(JdbcUtil.isSqlLogEnabled());
            return "test";
        });

        assertEquals("test", result);
        assertTrue(JdbcUtil.isSqlLogEnabled());
    }

    @Test
    public void testCallWithSqlLogDisabled_RestoresStateChangedByCallable() {
        JdbcUtil.enableSqlLog(321);
        final SqlLogConfig original = JdbcUtil.sqlLogConfig();

        final String result = JdbcUtil.callWithSqlLogDisabled(() -> {
            JdbcUtil.enableSqlLog(9);
            return "result";
        });

        assertEquals("result", result);
        assertTrue(JdbcUtil.isSqlLogEnabled());
        assertEquals(321, JdbcUtil.isSQLLogEnabled_TL.get().maxSqlLogLength);
        assertSame(original, JdbcUtil.sqlLogConfig());
    }

    // callWithSqlLogDisabled when log already disabled
    @Test
    public void testCallWithSqlLogDisabled_WhenAlreadyDisabled() {
        JdbcUtil.disableSqlLog();
        assertFalse(JdbcUtil.isSqlLogEnabled());

        String result = JdbcUtil.callWithSqlLogDisabled(() -> "test");
        assertEquals("test", result);
        assertFalse(JdbcUtil.isSqlLogEnabled());
    }

    // DEFAULT_SQL_EXTRACTOR — basic statement returns toString() (lines 250-266 happy path).
    @Test
    public void testDefaultSqlExtractor_BasicStatement() throws SQLException {
        Statement stmt = mock(Statement.class);
        when(stmt.toString()).thenReturn("SELECT 1");

        String sql = JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(stmt);

        assertEquals("SELECT 1", sql);
    }

    @Test
    void defaultSqlExtractor_pooledStatement_usesUnwrappedSql() throws SQLException {
        final HikariProxyPreparedStatement pooled = mock(HikariProxyPreparedStatement.class);
        final Statement delegate = mock(Statement.class);
        when(pooled.isWrapperFor(Statement.class)).thenReturn(true);
        when(pooled.unwrap(Statement.class)).thenReturn(delegate);
        when(delegate.toString()).thenReturn("SELECT 42");

        assertEquals("SELECT 42", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(pooled));
        verify(pooled).unwrap(Statement.class);
    }

    @Test
    void defaultSqlExtractor_handlesNullUnwrap() throws SQLException {
        final HikariProxyPreparedStatement stmt = mock(HikariProxyPreparedStatement.class);
        when(stmt.isWrapperFor(Statement.class)).thenReturn(true);
        when(stmt.unwrap(Statement.class)).thenReturn(null);
        when(stmt.toString()).thenReturn("SELECT 42");

        assertEquals("SELECT 42", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(stmt));
        verify(stmt).unwrap(Statement.class);
    }

    @Test
    public void testDefaultMaxSqlLogLength() {
        assertEquals(1024, JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH);
    }

    @Test
    public void testDefaultMinExecutionTimeForDaoMethodPerfLog() {
        assertEquals(3000L, JdbcUtil.DEFAULT_DAO_METHOD_PERF_LOG_THRESHOLD_MILLIS);
    }

    @Test
    public void testDefaultMinExecutionTimeForSqlPerfLog() {
        assertEquals(1000L, JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS);
    }

    private static Stream<Arguments> executionModes() {
        return Stream.of(ExecutionOperation.values()).flatMap(operation -> Stream.of(false, true).map(logging -> Arguments.of(operation, logging)));
    }

    private enum ExecutionOperation {
        QUERY, UPDATE, LARGE_UPDATE, EXECUTE
    }

    @Test
    void defaultSqlExtractor_fallsBackToToStringWhenOracleOriginalSqlIsNull() throws Exception {
        final OraclePreparedStatement oracleStmt = mock(OraclePreparedStatement.class);
        when(oracleStmt.getOriginalSql()).thenReturn(null);
        when(oracleStmt.toString()).thenReturn("SELECT 1 FROM DUAL");

        assertEquals("SELECT 1 FROM DUAL", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(oracleStmt));
    }

    @Test
    void defaultSqlExtractor_unwrapsC3p0AndFallsBackWhenNotWrapperOrNonPreparedOracleStatement() throws Exception {
        final NewProxyPreparedStatement c3p0Stmt = mock(NewProxyPreparedStatement.class);
        final Statement delegate = mock(Statement.class);
        when(c3p0Stmt.isWrapperFor(Statement.class)).thenReturn(true);
        when(c3p0Stmt.unwrap(Statement.class)).thenReturn(delegate);
        when(delegate.toString()).thenReturn("SELECT 99");
        assertEquals("SELECT 99", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(c3p0Stmt));
        verify(c3p0Stmt).unwrap(Statement.class);

        final HikariProxyPreparedStatement nonWrapper = mock(HikariProxyPreparedStatement.class);
        when(nonWrapper.isWrapperFor(Statement.class)).thenReturn(false);
        when(nonWrapper.toString()).thenReturn("SELECT 100");
        assertEquals("SELECT 100", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(nonWrapper));
        verify(nonWrapper, never()).unwrap(Statement.class);

        final OracleStatement oracleStmt = mock(OracleStatement.class);
        when(oracleStmt.toString()).thenReturn("SELECT 2 FROM DUAL");
        assertEquals("SELECT 2 FROM DUAL", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(oracleStmt));
    }

    // ---- JdbcFailures.logBeforeThrowing & Logger VM Error Handling ----

    private static void assertSuppresses(final Throwable thrown, final Throwable suppressed) {
        assertTrue(Arrays.asList(thrown.getSuppressed()).contains(suppressed), () -> thrown + " does not suppress " + suppressed);
    }

    static void assertLoggerFailure(final Throwable[] failures) {
        assertEquals(1, failures.length);
        Throwable cause = failures[0];

        while (cause != null && (cause.getMessage() == null || !cause.getMessage().contains("logger failure"))) {
            cause = cause.getCause();
        }

        assertNotNull(cause, "the logger's failure: " + failures[0]);
    }

    @Test
    void logBeforeThrowing_virtualMachineErrorOfTheLoggerWinsOverTheReportedFailure() {
        final SQLException failure = new SQLException("reported");
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        assertSame(logError, assertThrows(OutOfMemoryError.class, () -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure)));
        assertArrayEquals(new Throwable[] { failure }, logError.getSuppressed());
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void logBeforeThrowing_ordinaryLoggerErrorIsSuppressedOnTheReportedFailure() {
        final SQLException failure = new SQLException("reported");
        final AssertionError logError = new AssertionError("appender");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure));
        assertArrayEquals(new Throwable[] { logError }, failure.getSuppressed());
    }

    @Test
    void logBeforeThrowing_reportedVirtualMachineErrorStaysPrimary() {
        final OutOfMemoryError failure = new OutOfMemoryError("reported");
        final StackOverflowError logError = new StackOverflowError("appender");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw logError;
        }, failure));
        assertArrayEquals(new Throwable[] { logError }, failure.getSuppressed());
    }

    @Test
    void logBeforeThrowing_ignoredLoggerExceptionLeavesTheFailureUntouched() {
        final SQLException failure = new SQLException("reported");

        assertDoesNotThrow(() -> JdbcFailures.logBeforeThrowing(() -> {
            throw new IllegalStateException("appender");
        }, failure));
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void getDBProductInfo_virtualMachineErrorOfTheWarningPropagates() throws SQLException {
        final SQLException failure = new SQLException("metadata unavailable");
        when(mockConnection.getMetaData()).thenThrow(failure);
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to read database product metadata", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.getDBProductInfo(mockConnection))));
        assertSuppresses(logError, failure);
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void createConnection_virtualMachineErrorOfTheWarningPropagates() {
        final String url = "jdbc:h2:mem:log_vm_" + UUID.randomUUID() + ";NO_SUCH_SETTING_FOR_THIS_TEST=1";
        final StackOverflowError logError = new StackOverflowError("appender");

        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to create JDBC connection", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(StackOverflowError.class, () -> JdbcUtil.createConnection(org.h2.Driver.class, url, "sa", ""))));
        assertEquals(1, logError.getSuppressed().length);
        assertTrue(logError.getSuppressed()[0] instanceof SQLException, () -> String.valueOf(logError.getSuppressed()[0]));
    }

    private enum DdlWarningSite {
        CREATE_IN_UNUSABLE_TRANSACTION, CREATE, DROP_RETRY, DROP
    }

    private SQLException arrangeDdlFailure(final DdlWarningSite site) throws SQLException {
        final SQLException ddl = new SQLException("DDL failed", "42000");
        switch (site) {
            case CREATE_IN_UNUSABLE_TRANSACTION -> {
                final Savepoint probeSavepoint = mock(Savepoint.class);
                final Savepoint createSavepoint = mock(Savepoint.class);
                when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
                when(mockConnection.getAutoCommit()).thenReturn(false);
                when(mockConnection.setSavepoint()).thenReturn(probeSavepoint, createSavepoint);
                when(mockPreparedStatement.execute()).thenThrow(new SQLException("relation \"users\" does not exist", "42P01"), ddl);
                doThrow(new SQLException("rollback failed")).when(mockConnection).rollback(createSavepoint);
            }
            case CREATE -> when(mockPreparedStatement.execute()).thenThrow(new SQLException("missing", "42S02"), ddl, new SQLException("missing", "42S02"));
            case DROP_RETRY -> {
                final PreparedStatement retry = mock(PreparedStatement.class);
                when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
                when(mockDatabaseMetaData.getTables(null, "app", "users", null)).thenReturn(mockResultSet);
                when(mockResultSet.next()).thenReturn(true);
                when(mockPreparedStatement.execute()).thenThrow(new SQLException("quoted table missing", "42S02"));
                when(mockConnection.prepareStatement("DROP TABLE app.users")).thenReturn(retry);
                when(retry.execute()).thenThrow(ddl);
            }
            case DROP -> when(mockPreparedStatement.execute()).thenReturn(false).thenThrow(ddl);
        }
        return ddl;
    }

    private void runDdlWarning(final DdlWarningSite site, final Supplier<Error> logError, final Runnable assertion) {
        final String message = site == DdlWarningSite.CREATE_IN_UNUSABLE_TRANSACTION || site == DdlWarningSite.CREATE ? "Failed to create table"
                : "Failed to drop table";
        final AtomicInteger warnings = new AtomicInteger();
        if (site == DdlWarningSite.DROP_RETRY) {
            try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
                policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
                FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, message, warnings, logError, assertion);
            }
        } else {
            FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, message, warnings, logError, assertion);
        }
        assertEquals(1, warnings.get());
    }

    private static Throwable callDdlForWarning(final DdlWarningSite site, final java.sql.Connection conn) {
        return switch (site) {
            case CREATE_IN_UNUSABLE_TRANSACTION, CREATE -> assertThrows(Throwable.class,
                    () -> JdbcUtil.createTableIfNotExists(conn, "users", "CREATE TABLE users(id INT)"));
            case DROP_RETRY -> assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(conn, "app.users"));
            case DROP -> assertThrows(Throwable.class, () -> JdbcUtil.dropTableIfExists(conn, "users"));
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "CREATE_IN_UNUSABLE_TRANSACTION", "CREATE", "DROP_RETRY", "DROP" })
    void ddlFailureWarning_appenderErrorIsSuppressedOnTheDdlFailure(final String siteName) throws SQLException {
        final DdlWarningSite site = DdlWarningSite.valueOf(siteName);
        final SQLException ddl = arrangeDdlFailure(site);
        final AssertionError logError = new AssertionError("appender");

        runDdlWarning(site, () -> logError, () -> {
            final Throwable thrown = callDdlForWarning(site, mockConnection);
            assertTrue(thrown instanceof UncheckedSQLException, () -> String.valueOf(thrown));
            assertSame(ddl, thrown.getCause());
        });
        assertSuppresses(ddl, logError);
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "CREATE_IN_UNUSABLE_TRANSACTION", "CREATE", "DROP_RETRY", "DROP" })
    void ddlFailureWarning_virtualMachineErrorOfTheAppenderPropagates(final String siteName) throws SQLException {
        final DdlWarningSite site = DdlWarningSite.valueOf(siteName);
        final SQLException ddl = arrangeDdlFailure(site);
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        runDdlWarning(site, () -> logError, () -> assertSame(logError, callDdlForWarning(site, mockConnection)));
        assertSuppresses(logError, ddl);
        assertFalse(Arrays.asList(ddl.getSuppressed()).contains(logError));
        verify(mockConnection, never()).close();
    }

    // ---- SQL Log & Perf Log Toggle Under Logger Failures ----

    @Nested
    class SqlLogToggleLoggerFailure {

        private SqlLogConfig previousSqlLogConfig;
        private SqlLogConfig previousSqlPerfLogConfig;

        @BeforeEach
        void startFromTheDefaults() {
            previousSqlLogConfig = JdbcUtil.isSQLLogEnabled_TL.get();
            previousSqlPerfLogConfig = JdbcUtil.sqlPerfLogThresholdMillis_TL.get();
            JdbcUtil.isSQLLogEnabled_TL.remove();
            JdbcUtil.sqlPerfLogThresholdMillis_TL.remove();
        }

        @AfterEach
        void restoreThreadLocals() {
            restore(JdbcUtil.isSQLLogEnabled_TL, previousSqlLogConfig);
            restore(JdbcUtil.sqlPerfLogThresholdMillis_TL, previousSqlPerfLogConfig);
        }

        private static void restore(final ThreadLocal<SqlLogConfig> threadLocal, final SqlLogConfig previous) {
            if (previous == null) {
                threadLocal.remove();
            } else {
                threadLocal.set(previous);
            }
        }

        @Test
        void loggerFailingWhileDisablingLeavesTheCallersSqlLogSetting() {
            final AtomicInteger failures = new AtomicInteger();
            final AtomicInteger runs = new AtomicInteger();
            JdbcUtil.enableSqlLog(2048);

            withLoggerFailingOn("Disabled SQL logging", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.runWithSqlLogDisabled(runs::incrementAndGet));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                assertThrows(RuntimeException.class, () -> JdbcUtil.callWithSqlLogDisabled(runs::incrementAndGet));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            });

            assertEquals(0, runs.get());
            assertEquals(2, failures.get());
        }

        @Test
        void loggerFailingWhileRestoringStillRestoresTheCallersSqlLogSetting() {
            final AtomicInteger failures = new AtomicInteger();
            final AtomicInteger runs = new AtomicInteger();
            JdbcUtil.enableSqlLog(2048);

            withLoggerFailingOn("Enabled SQL logging", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.runWithSqlLogDisabled(() -> {
                    assertFalse(JdbcUtil.isSqlLogEnabled());
                    runs.incrementAndGet();
                }));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                assertThrows(RuntimeException.class, () -> JdbcUtil.callWithSqlLogDisabled(() -> {
                    assertFalse(JdbcUtil.isSqlLogEnabled());
                    return runs.incrementAndGet();
                }));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            });

            assertEquals(2, runs.get());
            assertEquals(2, failures.get());
        }

        @Test
        void loggerFailingWhileRestoringKeepsTheActionsFailurePrimary() {
            final AtomicInteger failures = new AtomicInteger();
            JdbcUtil.enableSqlLog(2048);

            withLoggerFailingOn("Enabled SQL logging", failures, () -> {
                final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
                assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runWithSqlLogDisabled(() -> {
                    assertFalse(JdbcUtil.isSqlLogEnabled());
                    throw actionFailure;
                })));
                assertLoggerFailure(actionFailure.getSuppressed());
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                final java.io.IOException callableFailure = new java.io.IOException("callable");
                assertSame(callableFailure, assertThrows(java.io.IOException.class, () -> JdbcUtil.callWithSqlLogDisabled(() -> {
                    assertFalse(JdbcUtil.isSqlLogEnabled());
                    throw callableFailure;
                })));
                assertLoggerFailure(callableFailure.getSuppressed());
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            });

            assertEquals(2, failures.get());
        }

        @Test
        void virtualMachineErrorWhileRestoringPropagatesWithTheActionsFailureSuppressed() {
            JdbcUtil.enableSqlLog(2048);
            final SqlLogConfig original = JdbcUtil.sqlLogConfig();
            final StackOverflowError restoreError = new StackOverflowError("restore overflow");
            final InterruptedException actionFailure = new InterruptedException("action interrupted");

            try (var jdbcUtil = mockStatic(JdbcUtil.class, Answers.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(original, false)).thenThrow(restoreError);

                assertSame(restoreError, assertThrows(StackOverflowError.class, () -> JdbcUtil.runWithSqlLogDisabled(() -> {
                    throw actionFailure;
                })));
                assertTrue(Thread.interrupted(), "the suppressed InterruptedException of the action must re-set the interrupt flag");
                assertArrayEquals(new Throwable[] { actionFailure }, restoreError.getSuppressed());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void theCallersSqlLogSettingIsRestoredAfterTheAction() {
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("never logged", failures, () -> {
                JdbcUtil.enableSqlLog(2048);

                final Integer result = JdbcUtil.callWithSqlLogDisabled(() -> {
                    assertFalse(JdbcUtil.isSqlLogEnabled());
                    return 7;
                });

                assertEquals(7, result);
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
                assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runWithSqlLogDisabled(() -> {
                    JdbcUtil.enableSqlLog(8);
                    throw actionFailure;
                })));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                JdbcUtil.disableSqlLog();
                assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
                JdbcUtil.runWithSqlLogDisabled(() -> JdbcUtil.enableSqlLog(8));
                assertFalse(JdbcUtil.isSqlLogEnabled());
                assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength);
                assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
            });

            assertEquals(0, failures.get());
        }

        @Test
        void enableSqlLogStoresTheSettingBeforeAFailingLogger() {
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("Enabled SQL logging", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.enableSqlLog(2048));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

                assertThrows(RuntimeException.class, () -> JdbcUtil.enableSqlLog(64));
                assertTrue(JdbcUtil.isSqlLogEnabled());
                assertEquals(64, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            });

            assertEquals(2, failures.get());
        }

        @Test
        void disableSqlLogStoresTheSettingBeforeAFailingLogger() {
            final AtomicInteger failures = new AtomicInteger();
            JdbcUtil.enableSqlLog(2048);

            withLoggerFailingOn("Disabled SQL logging", failures, () -> {
                assertThrows(RuntimeException.class, JdbcUtil::disableSqlLog);
                assertFalse(JdbcUtil.isSqlLogEnabled());
                assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength,
                        "disableSqlLog() resets the length to default so the ThreadLocal entry is removed");
                assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
            });

            assertEquals(1, failures.get());
        }

        @Test
        void disablingSqlLogBackToTheDefaultsRemovesTheThreadLocalBeforeAFailingLogger() {
            final AtomicInteger failures = new AtomicInteger();
            JdbcUtil.enableSqlLog();
            assertNotNull(JdbcUtil.isSQLLogEnabled_TL.get());

            withLoggerFailingOn("Disabled SQL logging", failures, () -> {
                assertThrows(RuntimeException.class, JdbcUtil::disableSqlLog);
                assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
                assertFalse(JdbcUtil.isSqlLogEnabled());
                assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            });

            assertEquals(1, failures.get());
        }

        @Test
        void setSqlPerfLogThresholdMillisStoresTheSettingBeforeAFailingLogger() {
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("Set SQL performance logging threshold", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.setSqlPerfLogThresholdMillis(250, 2048));
                assertEquals(250, JdbcUtil.getSqlPerfLogThresholdMillis());
                assertEquals(2048, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
                assertNotNull(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());

                assertThrows(RuntimeException.class, () -> JdbcUtil.setSqlPerfLogThresholdMillis(JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS));
                assertNull(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());
                assertEquals(JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS, JdbcUtil.getSqlPerfLogThresholdMillis());
                assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
            });

            assertEquals(2, failures.get());
        }

        @Test
        void disablingSqlPerfLogStoresTheSettingBeforeAFailingLogger() {
            final AtomicInteger failures = new AtomicInteger();

            withLoggerFailingOn("Disabled SQL performance logging", failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.setSqlPerfLogThresholdMillis(-1));
                assertEquals(-1, JdbcUtil.getSqlPerfLogThresholdMillis());
                assertNotNull(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());
            });

            assertEquals(1, failures.get());
        }
    }
}
