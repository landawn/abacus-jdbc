package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;

/** A participating scope can outlive its Spring owner, even while Spring still binds the owner's connection. */
@Tag("integration")
class SpringParticipantLifetimeTest extends TestBase {

    private final JdbcDataSource database = new JdbcDataSource();
    private final DataSourceTransactionManager manager;

    SpringParticipantLifetimeTest() {
        database.setURL("jdbc:h2:mem:participant_lifetime_" + System.nanoTime());
        manager = new DataSourceTransactionManager(database);
        SpringTransactionTracker.register(manager);
    }

    @ParameterizedTest(name = "afterCommit={0}")
    @ValueSource(booleans = { true, false })
    void callbackRollbackIsIndependentOfAParticipantLeftOpen(final boolean afterCommit) throws Exception {
        final SqlTransaction[] participant = new SqlTransaction[1];
        final CallbackWork work = new CallbackWork(participant, afterCommit);

        try (Connection observer = database.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE callback_work (id INT)");
            try {
                new TransactionTemplate(manager).executeWithoutResult(status -> {
                    participant[0] = JdbcUtil.beginTransaction(database);
                    TransactionSynchronizationManager.registerSynchronization(work);
                });
            } finally {
                closeAfterSpring(participant[0]);
            }

            // Spring logs exceptions from afterCompletion and continues. Surface any callback failure here.
            if (work.failure != null) {
                throw new AssertionError("Callback work failed", work.failure);
            }
            assertTrue(work.inserted);
            assertEquals(0, JdbcUtil.prepareQuery(observer, "SELECT COUNT(*) FROM callback_work").queryForInt().orElse(-1),
                    "Spring's cleanup must not commit the callback's rolled-back write");
            assertFalse(work.inTransaction);
            assertFalse(work.joinedParticipant);
        }
    }

    @Test
    void lookupDetachesAnUnclosedParticipantOfACompletedTransaction() {
        final SqlTransaction[] participant = new SqlTransaction[1];
        try {
            new TransactionTemplate(manager).executeWithoutResult(status -> participant[0] = JdbcUtil.beginTransaction(database));

            assertFalse(JdbcUtil.isInTransaction(database));
            assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(database), "a pooled thread must not retain the completed Spring owner");
        } finally {
            closeAfterSpring(participant[0]);
        }
    }

    @ParameterizedTest(name = "synchronization={0}, rollback={1}")
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void completionDetachesParticipantsBeforeTheNextLookup(final boolean synchronization, final boolean rollback) {
        if (!synchronization) {
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
        }

        final SqlTransaction[] participant = new SqlTransaction[1];
        try {
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                participant[0] = JdbcUtil.beginTransaction(database);
                assertSame(participant[0].context(), SqlTransaction.CreatedBy.JDBC_UTIL.current(database));
                if (rollback) {
                    status.setRollbackOnly();
                }
            });

            // Inspect the registry directly. A normal transaction lookup also prunes stale entries.
            assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(database));
            assertThrows(IllegalStateException.class, participant[0]::commit);
            assertEquals(SqlTransaction.Status.FAILED_COMMIT, participant[0].status());
        } finally {
            closeAfterSpring(participant[0]);
        }
    }

    @Test
    void suspendedParticipantIsNotRegisteredAgainWhenItsOwnerEnds() {
        final var status = manager.getTransaction(null);
        final SqlTransaction participant = JdbcUtil.beginTransaction(database);
        try {
            participant.runOutsideTransaction(() -> manager.rollback(status));
            assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(database));
        } finally {
            if (!status.isCompleted()) {
                manager.rollback(status);
            }
            closeAfterSpring(participant);
        }
    }

    @Test
    void nestedParticipantCannotCommitAfterSpringRolledBack() {
        final SqlTransaction[] participants = new SqlTransaction[2];
        try {
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                participants[0] = JdbcUtil.beginTransaction(database);
                participants[1] = JdbcUtil.beginTransaction(database);
                status.setRollbackOnly();
            });

            assertNotNull(participants[1]);
            assertThrows(IllegalStateException.class, participants[1]::commit);
            assertTrue(participants[1].isCompleted());
            assertFalse(participants[1].isCommitted());
            final SqlTransaction.Status beforeClose = participants[0].status();
            assertDoesNotThrow(participants[1]::close);
            assertEquals(beforeClose, participants[0].status(), "closing the exited nested scope must not change its parent's outcome");
        } finally {
            closeAfterSpring(participants[0]);
        }
    }

    @Test
    void participantLeftOpenByRequiresNewDoesNotHideTheResumedOwner() {
        final TransactionTemplate requiresNew = new TransactionTemplate(manager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        final SqlTransaction[] participant = new SqlTransaction[1];

        new TransactionTemplate(manager).executeWithoutResult(status -> {
            try (SqlTransaction outer = JdbcUtil.beginTransaction(database)) {
                try {
                    requiresNew.executeWithoutResult(inner -> participant[0] = JdbcUtil.beginTransaction(database));
                    assertSame(outer.context(), SqlTransaction.CreatedBy.JDBC_UTIL.current(database));
                    try (SqlTransaction resumed = JdbcUtil.beginTransaction(database)) {
                        assertEquals(outer.id(), resumed.id());
                        resumed.commit();
                    }
                } finally {
                    closeAfterSpring(participant[0]);
                }
                outer.commit();
            }
        });
    }

    @ParameterizedTest(name = "rollbackOnly={0}")
    @ValueSource(booleans = { false, true })
    void commitAfterTheOwnerCompletedFailsWithTheStatusOfWhatItAttempted(final boolean rollbackOnly) {
        final SqlTransaction[] participant = new SqlTransaction[1];
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            participant[0] = JdbcUtil.beginTransaction(database);
            if (rollbackOnly) {
                JdbcUtil.beginTransaction(database).close();
            }
        });

        assertThrows(IllegalStateException.class, participant[0]::commit);

        assertEquals(rollbackOnly ? SqlTransaction.Status.FAILED_ROLLBACK : SqlTransaction.Status.FAILED_COMMIT, participant[0].status());
    }

    private static void closeAfterSpring(final SqlTransaction participant) {
        if (participant != null) {
            try {
                participant.rollbackIfNotCommitted();
            } catch (final IllegalStateException expected) {
                // A still-open participant can no longer mark its completed Spring owner rollback-only.
                assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, participant.status());
            }
        }
    }

    private final class CallbackWork implements TransactionSynchronization {
        private final SqlTransaction[] participant;
        private final boolean runAfterCommit;
        private boolean inTransaction;
        private boolean joinedParticipant;
        private boolean inserted;
        private Throwable failure;

        private CallbackWork(final SqlTransaction[] participant, final boolean runAfterCommit) {
            this.participant = participant;
            this.runAfterCommit = runAfterCommit;
        }

        @Override
        public void afterCommit() {
            if (runAfterCommit) {
                runWork();
            }
        }

        @Override
        public void afterCompletion(final int status) {
            if (!runAfterCommit) {
                runWork();
            }
        }

        private void runWork() {
            try {
                inTransaction = JdbcUtil.isInTransaction(database);
                try (SqlTransaction callback = JdbcUtil.beginTransaction(database)) {
                    joinedParticipant = callback.id().equals(participant[0].id());
                    inserted = JdbcUtil.executeUpdate(database, "INSERT INTO callback_work VALUES (1)") == 1;
                    // Deliberately leave without a commit. This write must roll back before Spring restores auto-commit.
                }
            } catch (final Throwable e) {
                failure = e;
            }
        }
    }
}
