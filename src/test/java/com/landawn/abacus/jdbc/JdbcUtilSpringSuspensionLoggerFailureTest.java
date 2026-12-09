package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The per-data-source suspension of Spring transaction participation ({@code JdbcUtil.callOutsideTransaction}/
 * {@code runOutsideTransaction}, {@code SqlTransaction.callOutsideTransaction}, and a transaction begun from a Spring
 * completion callback) does not outlive the call when the logger (or an appender) fails while the suspension is logged at
 * DEBUG level. In 4.10.0 the suspension was stored before it was logged, and the callers resume it in a {@code finally}
 * block entered only afterwards, so a failing logger left the data source suspended on the thread.
 */
class JdbcUtilSpringSuspensionLoggerFailureTest extends TestBase {

    private static final String LOGGER_NAME = JdbcUtil.class.getName();

    private static final String SUSPENSION_MESSAGE = "Spring Transactional integration for a data source";

    /** Runs {@code action} while the DEBUG message containing {@code failingMessage} makes the logger throw. */
    private static void withLoggerFailingOn(final String failingMessage, final AtomicInteger failures, final Runnable action) {
        final AbstractAppender appender = new AbstractAppender("spring-suspension-failure-test", null, PatternLayout.createDefaultLayout(), false,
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

    // BUG FIX: the suspension was stored, then logged; the failing logger left it in place.
    @Test
    void loggerFailingWhileSuspendingLeavesNoSuspension() {
        assertTrue(JdbcUtil.isInSpring);
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.suspendSpringTransactional(ds));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            });

            assertEquals(1, failures.get());
            // Nothing is left to resume, and a later suspension works as usual.
            assertTrue(JdbcUtil.suspendSpringTransactional(ds));
            assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
            assertFalse(JdbcUtil.suspendSpringTransactional(ds));
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
    }

    // The same through the public callers: the logger's failure propagates before the command runs, and the thread keeps
    // using Spring's transactions for the data source.
    @Test
    void loggerFailingInCallOutsideTransactionLeavesSpringParticipationEnabled() {
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertThrows(RuntimeException.class, () -> JdbcUtil.callOutsideTransaction(ds, () -> runs.incrementAndGet()));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));

                assertThrows(RuntimeException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> runs.incrementAndGet()));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            });
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertEquals(0, runs.get());
        assertEquals(2, failures.get());
    }

    // An enclosing suspension survives a nested call (which neither suspends nor logs again), and a logger failure cannot
    // end it early.
    @Test
    void enclosingSuspensionIsKeptUntilItsOwnCallEnds() {
        final DataSource ds = mock(DataSource.class);
        final DataSource other = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        final Integer result = JdbcUtil.callOutsideTransaction(ds, () -> {
            assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));

            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                // Already suspended: no second suspension, so nothing is logged.
                JdbcUtil.runOutsideTransaction(ds, () -> assertFalse(JdbcUtil.isSpringTransactionalUsed(ds)));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));

                // Another data source's failing suspension leaves this one's alone.
                assertThrows(RuntimeException.class, () -> JdbcUtil.runOutsideTransaction(other, () -> {
                }));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
            });

            return 7;
        });

        assertEquals(7, result);
        assertEquals(1, failures.get());
        assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
    }

    // Without a logger failure: the command runs with the data source suspended, and its own failure propagates with the
    // suspension ended.
    @Test
    void suspensionEndsAfterTheCommand() {
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn("never logged", failures, () -> {
            assertEquals(7, JdbcUtil.callOutsideTransaction(ds, () -> {
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                return 7;
            }));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));

            final IllegalArgumentException commandFailure = new IllegalArgumentException("command");
            assertSame(commandFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                throw commandFailure;
            })));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
        });

        assertEquals(0, failures.get());
    }
}
