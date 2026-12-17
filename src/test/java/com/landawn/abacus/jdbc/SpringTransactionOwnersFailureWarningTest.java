package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;

// The warning about an unresolved Spring transaction names the failure Spring reported, also when, as Spring always does,
// the synchronization's STATUS_UNKNOWN (which logs the one-time warning) arrives before the listener's exception.
class SpringTransactionOwnersFailureWarningTest extends TestBase {

    private static final String FAILURE = "java.sql.SQLException: deadlock detected";

    @Test
    void unknownOutcomeReportedBeforeTheException_stillLogsTheException() {
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final AtomicInteger failureLines = new AtomicInteger();

        try {
            owner.cacheWrite("warned_table");
            FailingLogAppender.withAppender(SpringTransactionOwners.class, FAILURE, failureLines, () -> {
            }, () -> {
                owner.uncertain(); // the synchronization's afterCompletion(STATUS_UNKNOWN) logs the warning
                owner.uncertain(new SQLException("deadlock detected")); // the listener's afterCommit(status, failure)
                owner.uncertain(new SQLException("a later failure"));
            });

            assertEquals(1, failureLines.get(), "the reported failure is logged once");
        } finally {
            owner.completed();
        }
    }

    // The real order: DataSourceTransactionManager wraps the failed commit in a TransactionSystemException, reports
    // STATUS_UNKNOWN to the tracker's synchronization, then passes the exception to the tracker's afterCommit.
    @Test
    void failedSpringCommit_warningNamesTheCommitFailure() throws Exception {
        final Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        doThrow(new SQLException("deadlock detected")).when(connection).commit();
        final DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        final DataSourceTransactionManager manager = SpringTestTransactions.manager(dataSource);
        final AtomicReference<SpringTransactionOwners.Owner> owner = new AtomicReference<>();
        final AtomicInteger failureLines = new AtomicInteger();

        try {
            FailingLogAppender.withAppender(SpringTransactionOwners.class, "TransactionSystemException: JDBC commit failed", failureLines, () -> {
            }, () -> assertThrows(TransactionSystemException.class, () -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                owner.set(SpringTransactionOwners.require(TransactionSynchronizationManager.getResource(dataSource)));
                owner.get().cacheWrite("warned_table");
            })));

            assertEquals(1, failureLines.get(), "the warning names the commit failure");
            assertTrue(recordOf(owner.get().id()).startsWith(TransactionSystemException.class.getName()));
        } finally {
            if (owner.get() != null) {
                owner.get().completed();
            }
        }
    }

    private static String recordOf(final long id) {
        return SpringTransactionTracker.unresolvedTransactions().stream().filter(it -> it.id() == id).findFirst().orElseThrow().failure();
    }

    @Test
    void exceptionReportedFirst_isNamedByTheSingleWarning() {
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final AtomicInteger failureLines = new AtomicInteger();

        try {
            owner.cacheWrite("warned_table");
            FailingLogAppender.withAppender(SpringTransactionOwners.class, FAILURE, failureLines, () -> {
            }, () -> {
                owner.uncertain(new SQLException("deadlock detected"));
                owner.uncertain();
            });

            assertEquals(1, failureLines.get(), "no follow-up line when the warning already named the failure");
        } finally {
            owner.completed();
        }
    }

    @Test
    void transactionBlockingNoCache_logsNothing() {
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final AtomicInteger lines = new AtomicInteger();

        try {
            FailingLogAppender.withAppender(SpringTransactionOwners.class, "Spring transaction id=", lines, () -> {
            }, () -> {
                owner.uncertain();
                owner.uncertain(new SQLException("deadlock detected"));
            });

            assertEquals(0, lines.get());
        } finally {
            owner.completed();
        }
    }
}
