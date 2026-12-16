package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The per-thread SQL-log settings ({@code enableSqlLog}/{@code disableSqlLog}, {@code setSqlPerfLogThresholdMillis}) are
 * stored before the change is logged at DEBUG level, so a failing logger (or appender) cannot leave the thread with the old
 * setting; and {@code JdbcUtil.runWithSqlLogDisabled}/{@code callWithSqlLogDisabled} restore the caller's setting also when
 * the logger fails while they disable or re-enable the SQL log.
 */
class JdbcUtilSqlLogToggleLoggerFailureTest extends TestBase {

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

    // ---- runWithSqlLogDisabled / callWithSqlLogDisabled

    // BUG FIX: the helpers disabled the SQL log before their try block. The setting is stored before it is logged, so a
    // logger failing on the "Disabled" message left the thread with SQL logging disabled for everything it ran afterwards
    // (and the action never ran).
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

    // The restore in the finally block stores the caller's setting before it logs "Enabled": the logger's failure propagates
    // with the setting restored.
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

    /** Asserts that {@code failures} holds exactly the failure of the failing logger (as wrapped by the logging framework, if it is). */
    static void assertLoggerFailure(final Throwable[] failures) {
        assertEquals(1, failures.length);
        Throwable cause = failures[0];

        while (cause != null && (cause.getMessage() == null || !cause.getMessage().contains("logger failure"))) {
            cause = cause.getCause();
        }

        assertNotNull(cause, "the logger's failure: " + failures[0]);
    }

    // BUG FIX: thrown from the finally block, the logger's failure on the "Enabled" message of the restore replaced the
    // action's own failure, which was lost. The action's failure propagates now, with the logger's attached to it, and the
    // caller's setting is still restored.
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

            // A checked exception of the callable, too.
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

    // A VirtualMachineError of the restore propagates also when the action failed, with the action's failure attached to it
    // (re-setting the interrupt flag for an InterruptedException that is now only suppressed).
    @Test
    void virtualMachineErrorWhileRestoringPropagatesWithTheActionsFailureSuppressed() {
        JdbcUtil.enableSqlLog(2048);
        final SqlLogConfig original = JdbcUtil.sqlLogConfig();
        final StackOverflowError restoreError = new StackOverflowError("restore overflow");
        final InterruptedException actionFailure = new InterruptedException("action interrupted");

        try (org.mockito.MockedStatic<JdbcUtil> jdbcUtil = org.mockito.Mockito.mockStatic(JdbcUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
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

    // Without a logger failure: the action runs with the SQL log disabled, its own failure propagates, and the caller's
    // setting (also a disabled one with a custom length) is restored.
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

    // ---- enableSqlLog / disableSqlLog

    // The setting is stored before the change is logged: logged first, a failing logger left the thread with the old setting
    // (a DAO method's @SqlLogEnabled restore then kept the method's setting).
    @Test
    void enableSqlLogStoresTheSettingBeforeAFailingLogger() {
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("Enabled SQL logging", failures, () -> {
            assertThrows(RuntimeException.class, () -> JdbcUtil.enableSqlLog(2048));
            assertTrue(JdbcUtil.isSqlLogEnabled());
            assertEquals(2048, JdbcUtil.sqlLogConfig().maxSqlLogLength);

            // A new length of an enabled log is a logged change as well.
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

    // Back to the defaults the thread holds no value at all (see JdbcUtil.DEFAULT_SQL_LOG_CONFIG): removed before the log, too.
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

    // ---- setSqlPerfLogThresholdMillis

    @Test
    void setSqlPerfLogThresholdMillisStoresTheSettingBeforeAFailingLogger() {
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("Set SQL performance logging threshold", failures, () -> {
            assertThrows(RuntimeException.class, () -> JdbcUtil.setSqlPerfLogThresholdMillis(250, 2048));
            assertEquals(250, JdbcUtil.getSqlPerfLogThresholdMillis());
            assertEquals(2048, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
            assertNotNull(JdbcUtil.sqlPerfLogThresholdMillis_TL.get());

            // Back to the defaults (a logged change): the thread-local is removed before the log.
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
