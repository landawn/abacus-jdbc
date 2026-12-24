package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;

/**
 * Spring runs the {@code savepointRollback} callbacks before it rolls back to the savepoint. A callback that throws ends the
 * nested scope without a rollback of its work and without any later report about the scope.
 */
@Tag("integration")
class SpringTransactionTrackerSavepointCallbackFailureTest extends TestBase {

    @Test
    void failedSavepointCallbackDoesNotHoldBackALaterParticipantRollback() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        SpringTransactionTracker.register(manager);

        final List<String> undone = new ArrayList<>();
        final IllegalStateException callbackFailure = new IllegalStateException("savepointRollback failed");
        final TransactionStatus outer = manager.getTransaction(new DefaultTransactionDefinition());

        try (SqlTransaction participant = JdbcUtil.beginTransaction(source)) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void savepointRollback(final Object savepoint) {
                    throw callbackFailure;
                }
            });
            participant.context().addRollbackAction(() -> undone.add("before the scope"));

            // Held strongly until the end: a collected status would release its mark on its own.
            final TransactionStatus nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
            participant.context().addRollbackAction(() -> undone.add("in the scope"));

            assertSame(callbackFailure, assertThrows(IllegalStateException.class, () -> manager.rollback(nested)));
            assertEquals(List.of(), undone, "nothing was rolled back yet");

            participant.rollbackIfNotCommitted();
            assertEquals(List.of("in the scope", "before the scope"), undone);
            assertEquals(true, nested.isCompleted());
        } finally {
            manager.rollback(outer);
        }

        assertEquals(List.of("in the scope", "before the scope"), undone);
    }

    @Test
    void failedSavepointCallbackDoesNotLoseTheActionsOfAnUnsynchronizedOwner() {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final JdbcDataSource otherSource = new JdbcDataSource();
        otherSource.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
        final DataSourceTransactionManager otherManager = new DataSourceTransactionManager(otherSource);
        SpringTransactionTracker.register(manager, otherManager);

        final List<String> undone = new ArrayList<>();
        final IllegalStateException callbackFailure = new IllegalStateException("savepointRollback failed");
        final TransactionStatus outer = manager.getTransaction(new DefaultTransactionDefinition());

        try (SqlTransaction participant = JdbcUtil.beginTransaction(source)) {
            participant.context().addRollbackAction(() -> undone.add("before the scope"));

            // Spring calls the synchronizations of the innermost transaction, also for a savepoint of another manager.
            final TransactionStatus other = otherManager.getTransaction(new DefaultTransactionDefinition());
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void savepointRollback(final Object savepoint) {
                        throw callbackFailure;
                    }
                });
                final TransactionStatus nested = manager.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                participant.context().addRollbackAction(() -> undone.add("in the scope"));

                assertSame(callbackFailure, assertThrows(IllegalStateException.class, () -> manager.rollback(nested)));
                assertEquals(List.of(), undone, "nothing was rolled back yet");

                // Without synchronization nothing runs the actions held back here when the owner completes.
                participant.rollbackIfNotCommitted();
                assertEquals(List.of("in the scope", "before the scope"), undone);
                assertEquals(true, nested.isCompleted());
            } finally {
                otherManager.rollback(other);
            }
        } finally {
            manager.rollback(outer);
        }
    }
}
