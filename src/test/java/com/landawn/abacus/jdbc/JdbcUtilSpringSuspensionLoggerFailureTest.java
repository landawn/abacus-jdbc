package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The per-data-source suspension of Spring transaction participation ({@code JdbcUtil.callOutsideTransaction}/
 * {@code runOutsideTransaction}, {@code SqlTransaction.callOutsideTransaction}, and a transaction begun from a Spring
 * completion callback) remains in effect for just the command, even when a DEBUG appender fails.
 */
class JdbcUtilSpringSuspensionLoggerFailureTest extends TestBase {

    private static final String SUSPENSION_MESSAGE = "Spring Transactional integration for a data source";

    @Test
    void aLoggerFailureDoesNotPreventOrDuplicateSuspension() {
        assertTrue(JdbcUtil.isInSpring);
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertSame(ds, JdbcUtil.suspendSpringTransactional(ds));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                assertNull(JdbcUtil.suspendSpringTransactional(ds));
            });

            assertEquals(1, failures.get());
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
    }

    @Test
    void publicCallersRunTheCommandAndRestoreParticipationWhenLoggingFails() {
        final DataSource ds = mock(DataSource.class);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();

        try {
            withLoggerFailingOn(SUSPENSION_MESSAGE, failures, () -> {
                assertEquals(1, JdbcUtil.callOutsideTransaction(ds, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                    return runs.incrementAndGet();
                }));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));

                final IllegalArgumentException commandFailure = new IllegalArgumentException("command");
                assertSame(commandFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                    runs.incrementAndGet();
                    throw commandFailure;
                })));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            });
        } finally {
            JdbcUtil.resumeSpringTransactional(ds);
        }

        assertEquals(2, runs.get());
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

                JdbcUtil.runOutsideTransaction(other, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(other));
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(ds));
                });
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
