package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * {@code JdbcUtil.runIgnoringSpringTransaction}/{@code callIgnoringSpringTransaction} leave the thread with Spring
 * participation enabled again also when the logger (or an appender) fails while the toggle is logged at DEBUG level. In
 * 4.10.0 the toggle was logged before the thread-local was changed, so a logger failing in the {@code finally} block left
 * the thread with Spring participation disabled.
 */
class JdbcUtilSpringToggleLoggerFailureTest extends TestBase {

    private static final String LOGGER_NAME = JdbcUtil.class.getName();

    @AfterEach
    void resetThreadLocal() {
        JdbcUtil.isSpringTransactionalDisabled_TL.remove();
    }

    /** Runs {@code action} while the DEBUG message containing {@code failingMessage} makes the logger throw. */
    private static void withLoggerFailingOn(final String failingMessage, final AtomicInteger failures, final Runnable action) {
        final AbstractAppender appender = new AbstractAppender("spring-toggle-failure-test", null, PatternLayout.createDefaultLayout(), false,
                Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (event.getMessage().getFormattedMessage().contains(failingMessage)) {
                    failures.incrementAndGet();
                    throw new IllegalStateException("logger failure: " + failingMessage);
                }
            }
        };
        final LoggerContext context = (LoggerContext) LogManager.getContext(false);
        final var config = context.getConfiguration();
        final LoggerConfig previous = config.getLoggers().get(LOGGER_NAME);
        final LoggerConfig logger = new LoggerConfig(LOGGER_NAME, Level.DEBUG, false);
        appender.start();
        logger.addAppender(appender, Level.DEBUG, null);

        // WHY removed first: Configuration.addLogger keeps an existing LoggerConfig of that name (putIfAbsent), such as
        // one an earlier test class left behind by setting this logger's level; the failing appender was then never
        // installed and the test passed or failed depending on the order of the test classes.
        if (previous != null) {
            config.removeLogger(LOGGER_NAME);
        }

        config.addLogger(LOGGER_NAME, logger);
        context.updateLoggers();

        try {
            action.run();
        } finally {
            config.removeLogger(LOGGER_NAME);

            if (previous != null) {
                config.addLogger(LOGGER_NAME, previous);
            }

            context.updateLoggers();
            appender.stop();
        }
    }

    // BUG FIX: the "Re-enabled" log of the finally block ran before the thread-local was removed; a failing logger left
    // the thread with Spring participation disabled for everything it ran afterwards.
    @Test
    void loggerFailingWhileReEnablingLeavesSpringParticipationEnabled() {
        assertTrue(JdbcUtil.isInSpring);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();

        withLoggerFailingOn("Re-enabled Spring", failures, () -> {
            assertThrows(RuntimeException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                runs.incrementAndGet();
            }));
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

            assertThrows(RuntimeException.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                return runs.incrementAndGet();
            }));
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
        });

        assertEquals(2, runs.get());
        assertEquals(2, failures.get());
    }

    // BUG FIX: thrown from the finally block, the logger's failure on the "Re-enabled" message replaced the action's own failure,
    // which was lost. The action's failure propagates now, with the logger's attached to it, and participation is re-enabled.
    @Test
    void loggerFailingWhileReEnablingKeepsTheActionsFailurePrimary() {
        assertTrue(JdbcUtil.isInSpring);
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("Re-enabled Spring Transactional integration", failures, () -> {
            final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
            assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                throw actionFailure;
            })));
            JdbcUtilSqlLogToggleLoggerFailureTest.assertLoggerFailure(actionFailure.getSuppressed());
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

            // A checked exception of the callable, too.
            final java.io.IOException callableFailure = new java.io.IOException("callable");
            assertSame(callableFailure, assertThrows(java.io.IOException.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                throw callableFailure;
            })));
            JdbcUtilSqlLogToggleLoggerFailureTest.assertLoggerFailure(callableFailure.getSuppressed());
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
        });

        assertEquals(2, failures.get());
    }

    // A VirtualMachineError of the re-enable propagates also when the action failed, with the action's failure attached to it
    // (re-setting the interrupt flag for an InterruptedException that is now only suppressed).
    @Test
    void virtualMachineErrorWhileReEnablingPropagatesWithTheActionsFailureSuppressed() {
        assertTrue(JdbcUtil.isInSpring);
        final StackOverflowError restoreError = new StackOverflowError("re-enable overflow");
        final InterruptedException actionFailure = new InterruptedException("action interrupted");

        try (org.mockito.MockedStatic<JdbcUtil> jdbcUtil = org.mockito.Mockito.mockStatic(JdbcUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.doNotUseSpringTransactional(false)).thenThrow(restoreError);

            assertSame(restoreError, assertThrows(StackOverflowError.class, () -> JdbcUtil.callIgnoringSpringTransaction(() -> {
                throw actionFailure;
            })));
            assertTrue(Thread.interrupted(), "the suppressed InterruptedException of the action must re-set the interrupt flag");
            assertEquals(1, restoreError.getSuppressed().length);
            assertSame(actionFailure, restoreError.getSuppressed()[0]);
        } finally {
            Thread.interrupted();
        }
    }

    // The thread-local is now stored before the "Disabled" log too: its failure propagates without running the action, and
    // the finally block still re-enables Spring participation.
    @Test
    void loggerFailingWhileDisablingLeavesSpringParticipationEnabled() {
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();

        withLoggerFailingOn("Disabled Spring", failures, () -> {
            assertThrows(RuntimeException.class, () -> JdbcUtil.runIgnoringSpringTransaction(runs::incrementAndGet));
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());

            assertThrows(RuntimeException.class, () -> JdbcUtil.callIgnoringSpringTransaction(runs::incrementAndGet));
            assertNull(JdbcUtil.isSpringTransactionalDisabled_TL.get());
        });

        assertEquals(0, runs.get());
        assertEquals(2, failures.get());
    }

    // Without a logger failure: the action runs with participation disabled, a nested call does not re-enable it early, and
    // the action's own failure propagates with participation enabled again.
    @Test
    void toggleIsRestoredAfterTheAction() {
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("never logged", failures, () -> {
            final Integer result = JdbcUtil.callIgnoringSpringTransaction(() -> {
                JdbcUtil.runIgnoringSpringTransaction(() -> assertTrue(JdbcUtil.isSpringTransactionalNotUsed()));
                assertTrue(JdbcUtil.isSpringTransactionalNotUsed());
                return 7;
            });

            assertEquals(7, result);
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());

            final IllegalArgumentException actionFailure = new IllegalArgumentException("action");
            assertSame(actionFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                throw actionFailure;
            })));
            assertFalse(JdbcUtil.isSpringTransactionalNotUsed());
        });

        assertEquals(0, failures.get());
    }
}
