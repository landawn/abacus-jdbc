package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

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

    @AfterEach
    void resetThreadLocal() {
        JdbcUtil.isSpringTransactionalDisabled_TL.remove();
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
