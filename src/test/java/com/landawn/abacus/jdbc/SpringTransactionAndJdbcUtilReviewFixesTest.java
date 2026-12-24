/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.mockito.MockedStatic;

import com.zaxxer.hikari.pool.HikariProxyPreparedStatement;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.AbstractTransactionStatus;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.ReadOnlyId;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.stream.ObjIteratorEx;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityTransaction;

/**
 * Targeted tests covering verified fixes, consistency improvements, and edge cases in
 * transactions, Spring integration, {@link RollbackActionLog}, and {@link JdbcUtil}.
 */
class SpringTransactionAndJdbcUtilReviewFixesTest extends TestBase {

    @AfterEach
    void cleanUpThreadState() {
        JdbcUtil.disableSqlLog();
        Thread.interrupted();

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        for (final Object key : new ArrayList<>(TransactionSynchronizationManager.getResourceMap().keySet())) {
            TransactionSynchronizationManager.unbindResourceIfPossible(key);
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    // -------------------------------------------------------------------------
    // [BUG-HIGH 1] PROPAGATION_NESTED savepoint rollback fixes
    // -------------------------------------------------------------------------

    @Test
    void nestedSavepointRollbackFailureDoesNotUndoIdsPrematurelyAndRetainsMark() throws SQLException {
        final JdbcDataSource raw = newH2DataSource();
        final AtomicBoolean failSavepointRollback = new AtomicBoolean(false);
        final DataSource ds = wrapFailingSavepointRollback(raw, failSavepointRollback);

        try (Connection keeper = raw.getConnection()) {
            createItemsTable(keeper);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, ds);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
            // Under SYNCHRONIZATION_NEVER, savepoint rollbacks are driven solely by SpringTransactionTracker
            // (previously in beforeRollback before Connection.rollback(savepoint), now in afterRollback on success).
            manager.setTransactionSynchronization(org.springframework.transaction.support.AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate nested = nestedTemplate(manager);

            final ReviewItem outerItem = item("outer");
            final ReviewItem failedNestedItem = item("failed-nested");
            final ReviewItem rolledBackNestedItem = item("rolled-back-nested");

            outer.executeWithoutResult(outerStatus -> {
                // Under SYNCHRONIZATION_NEVER, ID restoration is registered on a participating SqlTransaction's log.
                final SqlTransaction participating = JdbcUtil.beginTransaction(ds);
                try {
                    assertNotNull(dao.insert(outerItem));

                    // Case 1: failed DB savepoint rollback must NOT wipe entity ID prematurely and must retain its mark.
                    failSavepointRollback.set(true);
                    assertThrows(RuntimeException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                        assertNotNull(dao.insert(failedNestedItem));
                        throw new IllegalStateException("trigger failing nested rollback");
                    }));

                    assertNotNull(failedNestedItem.getId(), "failed DB savepoint rollback must not wipe entity ID");
                    assertNotNull(outerItem.getId());

                    // Case 2: a subsequent clean nested savepoint rollback under SYNCHRONIZATION_NEVER must restore its ID
                    // in afterRollback without affecting outerItem or failedNestedItem (whose rows remain in DB).
                    failSavepointRollback.set(false);
                    assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                        assertNotNull(dao.insert(rolledBackNestedItem));
                        throw new IllegalStateException("trigger clean nested rollback");
                    }));

                    assertNull(rolledBackNestedItem.getId(), "clean nested rollback under SYNCHRONIZATION_NEVER must restore nested ID");
                    assertNotNull(failedNestedItem.getId(), "prior failed nested item remains in outer tx");
                    assertNotNull(outerItem.getId());

                    participating.commit();
                } finally {
                    participating.rollbackIfNotCommitted();
                }
            });

            assertNotNull(outerItem.getId());
            assertNotNull(failedNestedItem.getId());
            assertNull(rolledBackNestedItem.getId());
            assertEquals(2, countReviewItems(keeper));
        }
    }

    @Test
    void nestedSavepointRollbackUnderForeignSynchronizationRunsInAfterRollback() throws SQLException {
        final JdbcDataSource dsA = newH2DataSource();
        final JdbcDataSource dsB = newH2DataSource();

        try (Connection keeperA = dsA.getConnection();
             Connection keeperB = dsB.getConnection()) {
            createItemsTable(keeperA);
            createItemsTable(keeperB);

            final ReviewItemDao daoA = JdbcUtil.createDao(ReviewItemDao.class, dsA);
            final DataSourceTransactionManager managerA = SpringTestTransactions.manager(dsA);
            final DataSourceTransactionManager managerB = SpringTestTransactions.manager(dsB);
            final TransactionTemplate outerA = new TransactionTemplate(managerA);
            final TransactionTemplate innerB = new TransactionTemplate(managerB);
            final TransactionTemplate nestedA = nestedTemplate(managerA);

            final ReviewItem outerItem = item("outer");
            final ReviewItem nestedItem = item("nested");

            outerA.executeWithoutResult(statusA -> {
                assertNotNull(daoA.insert(outerItem));

                // Manager B starts its own transaction with its own synchronization, suspending A's synchronization.
                innerB.executeWithoutResult(statusB -> {
                    assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                        assertNotNull(daoA.insert(nestedItem));
                        throw new IllegalStateException("rollback nested on A");
                    }));

                    assertNull(nestedItem.getId(), "nested rollback under foreign sync must restore nested entity ID in afterRollback");
                    assertNotNull(outerItem.getId(), "outer entity ID must stay intact");
                });
            });

            assertNotNull(outerItem.getId());
            assertNull(nestedItem.getId());
            assertEquals(1, countReviewItems(keeperA));
        }
    }

    @Test
    void failedSpringSavepointRollbackPreservesIdWithDefaultSynchronization() throws SQLException {
        final JdbcDataSource rawDs = newH2DataSource();

        try (Connection keeper = rawDs.getConnection()) {
            createItemsTable(keeper);
            final AtomicBoolean failSavepointRollback = new AtomicBoolean(true);
            final DataSource failingDs = wrapFailingSavepointRollback(rawDs, failSavepointRollback);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, failingDs);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(failingDs);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate nested = nestedTemplate(manager);

            final ReviewItem nestedItem = item("nested-survives-default-sync");

            outer.executeWithoutResult(outerStatus -> {
                assertThrows(RuntimeException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                    assertNotNull(dao.insert(nestedItem));
                    throw new IllegalStateException("trigger nested rollback");
                }));
                assertNotNull(nestedItem.getId(), "failed JDBC savepoint rollback under default synchronization must NOT wipe surviving entity ID");
            });

            assertNotNull(nestedItem.getId(), "committed row must retain its generated ID");
            assertEquals(1, countReviewItems(keeper), "outer commit persisted the row after failed savepoint rollback");
        }
    }

    @Test
    void nestedSavepointRollbackUndoesLowerPrecedenceSynchronizationInsert() throws SQLException {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            createItemsTable(keeper);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, ds);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate nested = nestedTemplate(manager);

            final ReviewItem nestedItem = item("nested");
            final ReviewItem callbackItem = item("savepoint-rollback-callback");

            outer.executeWithoutResult(outerStatus -> {
                // Spring calls TransactionSynchronization.savepointRollback() BEFORE Connection.rollback(savepoint),
                // so a row inserted here runs inside the savepoint and is rolled back by JDBC along with nestedItem.
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public int getOrder() {
                        return Ordered.LOWEST_PRECEDENCE;
                    }

                    @Override
                    public void savepointRollback(final Object savepoint) {
                        assertNotNull(dao.insert(callbackItem));
                    }
                });

                assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                    assertNotNull(dao.insert(nestedItem));
                    throw new IllegalStateException("rollback nested");
                }));

                assertNull(nestedItem.getId(), "nested insert must be undone");
                assertNull(callbackItem.getId(), "insert performed in lower-precedence savepointRollback was rolled back by JDBC and must be undone");
            });

            assertNull(nestedItem.getId());
            assertNull(callbackItem.getId());
            assertEquals(0, countReviewItems(keeper));
        }
    }

    @Test
    void nestedSavepointRollbackUnderSynchronizationNeverUndoesFirstInsertWithNoPriorOuterWrite() throws SQLException {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            createItemsTable(keeper);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, ds);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate nested = nestedTemplate(manager);

            final ReviewItem firstNestedItem = item("first-insert-in-nested");

            outer.executeWithoutResult(outerStatus -> {
                try (SqlTransaction participant = JdbcUtil.beginTransaction(ds)) {
                    // Deliberately NO outer insert before PROPAGATION_NESTED starts: participant._rollbackActions is still null.
                    assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                        assertNotNull(dao.insert(firstNestedItem));
                        assertNotNull(firstNestedItem.getId());
                        throw new IllegalStateException("rollback first nested insert");
                    }));

                    assertNull(firstNestedItem.getId(), "first insert inside PROPAGATION_NESTED under SYNCHRONIZATION_NEVER must be undone");
                    participant.commit();
                }
            });

            assertNull(firstNestedItem.getId());
            assertEquals(0, countReviewItems(keeper));
        }
    }

    @Test
    void unsynchronizedNestedRollbackKeepsRestoringIdsWhenTheWarningFails() {
        final JdbcDataSource ds = newH2DataSource();
        final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
        manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
        final AtomicInteger warnings = new AtomicInteger();
        final List<String> calls = new ArrayList<>();

        new TransactionTemplate(manager).executeWithoutResult(outer -> {
            try (SqlTransaction participant = JdbcUtil.beginTransaction(ds)) {
                participant.context().addRollbackAction(() -> calls.add("outer"));
                FailingLogAppender.withLoggerFailingOn("rolled back to a savepoint", warnings, () -> nestedTemplate(manager).executeWithoutResult(nested -> {
                    participant.context().addRollbackAction(() -> calls.add("nested"));
                    participant.context().addRollbackAction(() -> {
                        throw new IllegalStateException("ID setter");
                    });
                    nested.setRollbackOnly();
                }));

                assertEquals(1, warnings.get());
                assertEquals(List.of("nested"), calls);
                participant.commit();
            }
        });
        assertEquals(List.of("nested"), calls);
    }

    @Test
    void unsynchronizedNestedRollbackRestoresIdsWhenParticipantStartsInsideNestedScope() throws Exception {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            createItemsTable(keeper);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, ds);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate nested = nestedTemplate(manager);

            // Case 1: Single PROPAGATION_NESTED under SYNCHRONIZATION_NEVER where the participating
            // SqlTransaction starts AFTER PROPAGATION_NESTED begins and remains registered through rollback.
            final ReviewItem itemStartedInsideNested = item("participant-opened-in-nested");
            outer.executeWithoutResult(outerStatus -> {
                final SqlTransaction[] lateParticipant = new SqlTransaction[1];
                try {
                    assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nestedStatus -> {
                        lateParticipant[0] = JdbcUtil.beginTransaction(ds);
                        assertNotNull(dao.insert(itemStartedInsideNested));
                        assertNotNull(itemStartedInsideNested.getId());
                        throw new IllegalStateException("rollback nested scope");
                    }));

                    assertNull(itemStartedInsideNested.getId(),
                            "nested rollback under SYNCHRONIZATION_NEVER must restore IDs on participants opened inside the nested scope");
                } finally {
                    if (lateParticipant[0] != null) {
                        lateParticipant[0].commit();
                    }
                }
            });

            assertNull(itemStartedInsideNested.getId());
            assertEquals(0, countReviewItems(keeper));

            // Case 2: Nested-within-nested scopes under SYNCHRONIZATION_NEVER where the participant opens inside
            // nested1, nested2 rolls back (preserving nested1's ID), nested3 commits, then nested1 rolls back
            // (undoing both nested1's and nested3's IDs). Also verifies a subsequent participant opened after
            // nested1 ended does not inherit stale nested marks.
            final ReviewItem itemInNested1 = item("in-nested-1");
            final ReviewItem itemInNested2 = item("in-nested-2");
            final ReviewItem itemInNested3 = item("in-nested-3");
            final ReviewItem survivingOuterItem = item("after-nested-ended");

            outer.executeWithoutResult(outerStatus -> {
                final SqlTransaction[] participantRef = new SqlTransaction[1];
                try {
                    assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nested1 -> {
                        participantRef[0] = JdbcUtil.beginTransaction(ds);
                        assertNotNull(dao.insert(itemInNested1));
                        assertNotNull(itemInNested1.getId());

                        assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nested2 -> {
                            assertNotNull(dao.insert(itemInNested2));
                            assertNotNull(itemInNested2.getId());
                            throw new IllegalStateException("rollback inner nested2");
                        }));

                        assertNull(itemInNested2.getId(), "rolling back nested2 must restore nested2's ID");
                        assertNotNull(itemInNested1.getId(), "rolling back nested2 must preserve nested1's ID");

                        nested.executeWithoutResult(nested3 -> {
                            assertNotNull(dao.insert(itemInNested3));
                            assertNotNull(itemInNested3.getId());
                        });

                        assertNotNull(itemInNested3.getId(), "committing nested3 preserves its ID until nested1 decides");
                        throw new IllegalStateException("rollback enclosing nested1");
                    }));

                    assertNull(itemInNested1.getId(), "rolling back nested1 must restore nested1's ID");
                    assertNull(itemInNested3.getId(), "rolling back nested1 must also restore committed nested3's ID");
                } finally {
                    if (participantRef[0] != null) {
                        participantRef[0].commit();
                    }
                }

                try (SqlTransaction afterNested = JdbcUtil.beginTransaction(ds)) {
                    assertNotNull(dao.insert(survivingOuterItem));
                    assertNotNull(survivingOuterItem.getId());
                    afterNested.commit();
                }
            });

            assertNull(itemInNested1.getId());
            assertNull(itemInNested2.getId());
            assertNull(itemInNested3.getId());
            assertNotNull(survivingOuterItem.getId());
            assertEquals(1, countReviewItems(keeper));

            // Case 3: Participant first opens inside a second-level nested scope (nested1 -> nested2):
            // it must inherit BOTH marks in enclosing-to-inner order so committing nested2 and rolling back
            // nested1 still restores the generated ID.
            final ReviewItem itemInDeepNested = item("participant-opened-in-nested2");
            outer.executeWithoutResult(outerStatus -> {
                final SqlTransaction[] deepParticipant = new SqlTransaction[1];
                try {
                    assertThrows(IllegalStateException.class, () -> nested.executeWithoutResult(nested1 -> {
                        nested.executeWithoutResult(nested2 -> {
                            deepParticipant[0] = JdbcUtil.beginTransaction(ds);
                            assertNotNull(dao.insert(itemInDeepNested));
                            assertNotNull(itemInDeepNested.getId());
                        });
                        // nested2 committed its savepoint; nested1 still holds the outer savepoint.
                        assertNotNull(itemInDeepNested.getId());
                        throw new IllegalStateException("rollback nested1 after nested2 committed");
                    }));

                    assertNull(itemInDeepNested.getId(), "rolling back nested1 must undo ID from participant opened inside nested2");
                } finally {
                    if (deepParticipant[0] != null) {
                        deepParticipant[0].commit();
                    }
                }
            });

            assertNull(itemInDeepNested.getId());
            assertEquals(1, countReviewItems(keeper));
        }
    }

    @Test
    void unsynchronizedNestedRollbackRestoresIdsAcrossMultipleParticipantsAndSavepointCallbacks() throws Exception {
        final JdbcDataSource dsA = newH2DataSource();
        final JdbcDataSource dsB = newH2DataSource();
        final DataSource proxyDsA = new TransactionAwareDataSourceProxy(dsA);

        try (Connection keeperA = dsA.getConnection();
             Connection keeperB = dsB.getConnection()) {
            createItemsTable(keeperA);
            final ReviewItemDao daoA = JdbcUtil.createDao(ReviewItemDao.class, dsA);
            final ReviewItemDao proxyDaoA = JdbcUtil.createDao(ReviewItemDao.class, proxyDsA);

            final DataSourceTransactionManager managerA = SpringTestTransactions.manager(dsA);
            managerA.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate outerA = new TransactionTemplate(managerA);
            final TransactionTemplate nestedA = nestedTemplate(managerA);
            final TransactionTemplate otherB = new TransactionTemplate(SpringTestTransactions.manager(dsB));

            // Case 1: Single participant opened DURING another manager's savepoint() callback under SYNCHRONIZATION_NEVER.
            final ReviewItem callbackOnlyItem = item("opened-during-savepoint-callback");
            outerA.executeWithoutResult(outerStatus -> otherB.executeWithoutResult(bStatus -> {
                final SqlTransaction[] callbackParticipant = new SqlTransaction[1];
                final AtomicBoolean fired = new AtomicBoolean();
                final IllegalStateException expectedRollback = new IllegalStateException("rollback nested after savepoint callback insert");
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void savepoint(final Object savepoint) {
                        if (fired.compareAndSet(false, true)) {
                            callbackParticipant[0] = JdbcUtil.beginTransaction(dsA);
                            assertNotNull(daoA.insert(callbackOnlyItem));
                            assertNotNull(callbackOnlyItem.getId());
                        }
                    }
                });

                try {
                    final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                        throw expectedRollback;
                    }));

                    assertSame(expectedRollback, thrown);
                    assertTrue(fired.get(), "savepoint() callback must have executed");
                    assertNull(callbackOnlyItem.getId(),
                            "nested rollback under SYNCHRONIZATION_NEVER must restore IDs from a participant opened during another manager's savepoint() callback");
                } finally {
                    if (callbackParticipant[0] != null) {
                        callbackParticipant[0].commit();
                    }
                }
            }));
            assertNull(callbackOnlyItem.getId());
            assertEquals(0, countReviewItems(keeperA));

            // Case 2: Two participants sharing one Spring ConnectionHolder (dsA + TransactionAwareDataSourceProxy(dsA))
            // across all three second-participant timings: beforeSavepoint, duringCallback, and insideNestedBody.
            for (final String timing : List.of("beforeSavepoint", "duringCallback", "insideNestedBody")) {
                final ReviewItem survivingOuter1 = item("outer-1-" + timing);
                final ReviewItem nestedItem1 = item("nested-1-" + timing);
                final ReviewItem nestedItem2 = item("nested-2-" + timing);
                final AtomicBoolean callbackFired = new AtomicBoolean();
                final IllegalStateException expectedRollback = new IllegalStateException("rollback nested for timing=" + timing);

                outerA.executeWithoutResult(outerStatus -> otherB.executeWithoutResult(bStatus -> {
                    final SqlTransaction[] p1 = new SqlTransaction[1];
                    final SqlTransaction[] p2 = new SqlTransaction[1];
                    try {
                        p1[0] = JdbcUtil.beginTransaction(dsA);
                        assertNotNull(daoA.insert(survivingOuter1));
                        assertNotNull(survivingOuter1.getId());

                        if ("beforeSavepoint".equals(timing)) {
                            p2[0] = JdbcUtil.beginTransaction(proxyDsA);
                        } else if ("duringCallback".equals(timing)) {
                            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                                @Override
                                public void savepoint(final Object savepoint) {
                                    if (callbackFired.compareAndSet(false, true)) {
                                        p2[0] = JdbcUtil.beginTransaction(proxyDsA);
                                        assertNotNull(proxyDaoA.insert(nestedItem2));
                                        assertNotNull(nestedItem2.getId());
                                    }
                                }
                            });
                        }

                        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                            assertNotNull(daoA.insert(nestedItem1));
                            assertNotNull(nestedItem1.getId());
                            if ("insideNestedBody".equals(timing)) {
                                p2[0] = JdbcUtil.beginTransaction(proxyDsA);
                            }
                            if (!"duringCallback".equals(timing)) {
                                assertNotNull(proxyDaoA.insert(nestedItem2));
                                assertNotNull(nestedItem2.getId());
                            }
                            throw expectedRollback;
                        }));

                        assertSame(expectedRollback, thrown);
                        assertEquals("duringCallback".equals(timing), callbackFired.get(), "callback execution mismatch for timing=" + timing);
                        assertNotNull(survivingOuter1.getId(), "outer ID before savepoint must survive for timing=" + timing);
                        assertNull(nestedItem1.getId(), "first participant nested ID must be restored for timing=" + timing);
                        assertNull(nestedItem2.getId(), "second participant nested ID must be restored for timing=" + timing);
                    } finally {
                        if (p2[0] != null) {
                            p2[0].commit();
                        }
                        if (p1[0] != null) {
                            p1[0].commit();
                        }
                    }
                }));

                assertNotNull(survivingOuter1.getId());
                assertNull(nestedItem1.getId());
                assertNull(nestedItem2.getId());
                assertEquals(1, countReviewItems(keeperA), "only survivingOuter1 must survive commit for timing=" + timing);
                JdbcUtil.executeUpdate(keeperA, "DELETE FROM review_item");
            }

            // Case 3: Manual savepoint created on manager B inside the savepoint() callback alongside a participant
            // opened in the same callback — confirmation keeps manager A's held savepoint and cancels the manual reservation.
            final ReviewItem beforeManualItem = item("before-manual-sp");
            final ReviewItem afterManualItem = item("after-manual-sp");
            outerA.executeWithoutResult(outerStatus -> otherB.executeWithoutResult(bStatus -> {
                final SqlTransaction[] callbackParticipant = new SqlTransaction[1];
                final AtomicBoolean fired = new AtomicBoolean();
                final IllegalStateException expectedRollback = new IllegalStateException("rollback nested after manual savepoint");
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void savepoint(final Object savepoint) {
                        if (fired.compareAndSet(false, true)) {
                            callbackParticipant[0] = JdbcUtil.beginTransaction(dsA);
                            assertNotNull(daoA.insert(beforeManualItem));
                            assertNotNull(beforeManualItem.getId());
                            final Object manualSp = bStatus.createSavepoint();
                            assertNotNull(daoA.insert(afterManualItem));
                            assertNotNull(afterManualItem.getId());
                            bStatus.releaseSavepoint(manualSp);
                        }
                    }
                });

                try {
                    final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                        throw expectedRollback;
                    }));

                    assertSame(expectedRollback, thrown);
                    assertTrue(fired.get(), "manual-savepoint callback must have executed");
                    assertNull(beforeManualItem.getId(), "item inserted before manual savepoint inside nested begin must be restored");
                    assertNull(afterManualItem.getId(), "item inserted after manual savepoint inside nested begin must be restored");
                } finally {
                    if (callbackParticipant[0] != null) {
                        callbackParticipant[0].commit();
                    }
                }
            }));
            assertNull(beforeManualItem.getId());
            assertNull(afterManualItem.getId());
            assertEquals(0, countReviewItems(keeperA));

            // Case 4: Aborted nested begin (savepoint() callback throws before afterBegin) cancels the pending
            // reservation, runs deferred cancellation rollback on an earlier participant, and leaves no stale mark.
            final ReviewItem earlierBeforeAbortedBegin = item("earlier-before-aborted");
            final ReviewItem itemInsideAbortedCallback = item("inside-aborted-callback");
            assertThrows(UnexpectedRollbackException.class, () -> outerA.executeWithoutResult(outerStatus -> otherB.executeWithoutResult(bStatus -> {
                final SqlTransaction[] p1 = new SqlTransaction[1];
                final SqlTransaction[] p2 = new SqlTransaction[1];
                final AtomicBoolean fired = new AtomicBoolean();
                final IllegalStateException expectedAbort = new IllegalStateException("abort nested begin in savepoint callback");
                try {
                    p1[0] = JdbcUtil.beginTransaction(dsA);
                    assertNotNull(daoA.insert(earlierBeforeAbortedBegin));
                    assertNotNull(earlierBeforeAbortedBegin.getId());

                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void savepoint(final Object savepoint) {
                            if (fired.compareAndSet(false, true)) {
                                p2[0] = JdbcUtil.beginTransaction(proxyDsA);
                                assertNotNull(proxyDaoA.insert(itemInsideAbortedCallback));
                                assertNotNull(itemInsideAbortedCallback.getId());
                                // Roll back p1 while the savepoint reservation is still pending: earlierBeforeAbortedBegin
                                // waits on the pending reservation's cancellation until begin aborts.
                                p1[0].rollbackIfNotCommitted();
                                p1[0] = null;
                                throw expectedAbort;
                            }
                        }
                    });

                    final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                        throw new AssertionError("nested body must not run after savepoint callback aborted begin");
                    }));

                    assertSame(expectedAbort, thrown);
                    assertTrue(fired.get(), "aborting savepoint() callback must have executed");
                    final SpringTransactionOwners.Owner ownerA = SpringTransactionOwners.of(JdbcUtil.boundSpringResource(dsA));
                    assertNotNull(ownerA);
                    assertTrue(ownerA.activeUnsynchronizedNestedEntries().isEmpty(), "aborted nested begin must leave no stale pending reservations on owner");

                    // Once nested begin aborted and the reservation was cancelled, p1's deferred rollback ran!
                    assertNull(earlierBeforeAbortedBegin.getId(), "aborting nested begin must cancel pending reservation and run deferred rollback");
                } finally {
                    if (p2[0] != null) {
                        p2[0].rollbackIfNotCommitted();
                    }
                    if (p1[0] != null) {
                        p1[0].rollbackIfNotCommitted();
                    }
                }
            })));
            assertNull(earlierBeforeAbortedBegin.getId());
            assertNull(itemInsideAbortedCallback.getId());
            assertEquals(0, countReviewItems(keeperA));

            // Case 5: Aborted nested begin without rolling back outer leaves no stale pending mark on the owner
            // when outer continues and opens a new participant afterwards.
            final ReviewItem afterAbortedBegin = item("after-aborted-begin");
            outerA.executeWithoutResult(outerStatus -> otherB.executeWithoutResult(bStatus -> {
                final AtomicBoolean fired = new AtomicBoolean();
                final IllegalStateException expectedAbort = new IllegalStateException("abort nested begin cleanly");
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void savepoint(final Object savepoint) {
                        if (fired.compareAndSet(false, true)) {
                            throw expectedAbort;
                        }
                    }
                });

                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> nestedA.executeWithoutResult(nestedStatus -> {
                    throw new AssertionError("nested body must not run");
                }));

                assertSame(expectedAbort, thrown);
                assertTrue(fired.get(), "aborting savepoint() callback must have executed");
                final SpringTransactionOwners.Owner ownerA = SpringTransactionOwners.of(JdbcUtil.boundSpringResource(dsA));
                assertNotNull(ownerA);
                assertTrue(ownerA.activeUnsynchronizedNestedEntries().isEmpty(), "aborted nested begin must leave no stale pending reservations on owner");

                // Opening a new participant after the aborted begin must see no stale pending mark.
                try (SqlTransaction fresh = JdbcUtil.beginTransaction(dsA)) {
                    assertNotNull(daoA.insert(afterAbortedBegin));
                    assertNotNull(afterAbortedBegin.getId());
                    fresh.commit();
                }
            }));
            assertNotNull(afterAbortedBegin.getId());
            assertEquals(1, countReviewItems(keeperA));
        }
    }

    @Test
    void sharedSavepointReservationAllowsIndependentPerLogCompletionAndRelease() {
        final Object scope = new Object();
        final RollbackActionLog.SavepointReservation reservation = new RollbackActionLog.SavepointReservation(scope);
        final RollbackActionLog log1 = new RollbackActionLog();
        final RollbackActionLog log2 = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();

        log1.add(() -> ran.add("outer-1"));
        log2.add(() -> ran.add("outer-2"));
        final RollbackActionLog.SavepointMark mark1 = log1.mark(reservation);
        final RollbackActionLog.SavepointMark mark2 = log2.mark(reservation);
        log1.add(() -> ran.add("nested-1"));
        log2.add(() -> ran.add("nested-2"));

        reservation.confirm();

        log1.completeNestedRollback(scope, e -> {
            throw new AssertionError(e);
        });
        assertEquals(List.of("nested-1"), ran);
        assertTrue(mark1.isObsolete());
        assertFalse(mark2.isObsolete(), "completing log1's mark must not invalidate log2's mark");

        log2.completeNestedRollback(scope, e -> {
            throw new AssertionError(e);
        });
        assertEquals(List.of("nested-1", "nested-2"), ran);
        assertTrue(mark2.isObsolete());
        assertEquals(1, log1.size(), "outer action on log1 must remain intact");
        assertEquals(1, log2.size(), "outer action on log2 must remain intact");
    }

    @Test
    void rollbackActionLogDefersTrackedNestedSavepointAndRunsManualSavepointImmediately() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object savepoint = new Object();
        final Object scope = new Object();

        log.add(() -> ran.add("outer"));
        final RollbackActionLog.SavepointMark mark = log.mark(savepoint);
        mark.bindToScope(new java.lang.ref.WeakReference<>(scope));
        log.add(() -> ran.add("nested"));

        // Spring's savepointRollback runs before Connection.rollback(savepoint): for a tracked PROPAGATION_NESTED
        // mark, runNewestFirstSinceKnownMark claims the savepoint (returns true) without prematurely running actions.
        assertTrue(log.runNewestFirstSinceKnownMark(savepoint, e -> {
            throw new AssertionError(e);
        }));
        assertEquals(List.of(), ran);

        // Lower-precedence savepointRollback synchronization inserts inside the savepoint before JDBC rolls back.
        log.add(() -> ran.add("callback-insert"));

        // afterRollback calls completeNestedRollback once JDBC rollback succeeds: undoes both in reverse order and discards mark.
        log.completeNestedRollback(scope, e -> {
            throw new AssertionError(e);
        });
        assertEquals(List.of("callback-insert", "nested"), ran);
        assertTrue(mark.isObsolete());

        // Manual (unscoped) savepoint has no afterRollback callback: runNewestFirstSinceKnownMark runs immediately and retains mark.
        final RollbackActionLog manualLog = new RollbackActionLog();
        final List<String> manualRan = new ArrayList<>();
        final Object manualSp = new Object();
        manualLog.add(() -> manualRan.add("before-manual"));
        manualLog.mark(manualSp);
        manualLog.add(() -> manualRan.add("after-manual-1"));
        assertTrue(manualLog.runNewestFirstSinceKnownMark(manualSp, e -> {
            throw new AssertionError(e);
        }));
        assertEquals(List.of("after-manual-1"), manualRan);
        manualLog.add(() -> manualRan.add("after-manual-2"));
        assertTrue(manualLog.runNewestFirstSinceKnownMark(manualSp, e -> {
            throw new AssertionError(e);
        }));
        assertEquals(List.of("after-manual-1", "after-manual-2"), manualRan);

        // Case 2: completeNestedRollback when savepointRollback never ran (e.g. foreign/disabled sync).
        final RollbackActionLog log2 = new RollbackActionLog();
        final List<String> ran2 = new ArrayList<>();
        final Object scope2 = new Object();
        final Object innerSp = new Object();

        log2.add(() -> ran2.add("outer"));
        final RollbackActionLog.SavepointMark mark2 = log2.mark(scope2);
        log2.add(() -> ran2.add("nested-1"));
        log2.mark(innerSp);
        log2.add(() -> ran2.add("nested-2"));
        assertEquals(2, log2.markCount());

        log2.completeNestedRollback(scope2, e -> {
            throw new AssertionError(e);
        });
        assertEquals(List.of("nested-2", "nested-1"), ran2);
        assertTrue(mark2.isObsolete());
        assertEquals(0, log2.markCount(), "completed nested mark and inner marks must be removed when suffix detaches");
    }

    // -------------------------------------------------------------------------
    // [BUG-HIGH 2] SpringRollbackActions.afterCompletion draining & VM error precedence
    // -------------------------------------------------------------------------

    @Test
    void springRollbackActionsAfterCompletionDrainsPendingBeginsAndStillCompletesOwnerAndActions() throws SQLException {
        final JdbcDataSource dsA1 = newH2DataSource();
        final JdbcDataSource dsA2 = newH2DataSource();
        final JdbcDataSource dsB = newH2DataSource();

        try (Connection keeperA1 = dsA1.getConnection();
             Connection keeperA2 = dsA2.getConnection();
             Connection keeperB = dsB.getConnection()) {
            final DataSourceTransactionManager managerA1 = SpringTestTransactions.manager(dsA1);
            managerA1.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final DataSourceTransactionManager managerA2 = SpringTestTransactions.manager(dsA2);
            managerA2.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);

            final AtomicInteger ownerBRollbackActionsRan = new AtomicInteger();
            final RuntimeException firstCancelFailure = new IllegalStateException("first-cancel");
            final OutOfMemoryError secondCancelVmError = new OutOfMemoryError("second-cancel-vm");

            new TransactionTemplate(managerA1).executeWithoutResult(statusA1 -> new TransactionTemplate(managerA2).executeWithoutResult(statusA2 -> {
                final SpringTransactionOwners.Owner ownerA1 = SpringTransactionOwners.of(TransactionSynchronizationManager.getResource(dsA1));
                final SpringTransactionOwners.Owner ownerA2 = SpringTransactionOwners.of(TransactionSynchronizationManager.getResource(dsA2));
                assertNotNull(ownerA1);
                assertNotNull(ownerA2);

                final SqlTransaction participantA1 = JdbcUtil.beginTransaction(dsA1);
                final SqlTransaction participantA2 = JdbcUtil.beginTransaction(dsA2);
                try {
                    // Build a tracked synchronization for ownerB on the current thread.
                    TransactionSynchronizationManager.initSynchronization();
                    final Object txB = new Object();
                    final Object holderB = new Object();
                    final SpringTransactionOwners.Owner ownerB = SpringTransactionOwners.began(txB, holderB, () -> false, "txB");
                    final JdbcUtil.SpringRollbackActions actionsB = JdbcUtil.SpringRollbackActions.registerFirst(ownerB);
                    assertNotNull(actionsB);
                    TransactionSynchronizationManager.bindResource(dsB, holderB);

                    assertTrue(JdbcUtil.SpringRollbackActions.register(dsB, ownerBRollbackActionsRan::incrementAndGet));

                    final Object scope1 = new Object();
                    final Object scope2 = new Object();
                    final Object sp1 = new Object();
                    final Object sp2 = new Object();

                    // Pending begin #1 (older, cancelled second): throws VirtualMachineError.
                    participantA1.context().addRollbackAction(() -> {
                        throw secondCancelVmError;
                    });
                    JdbcUtil.SpringRollbackActions.preparingNestedScope(ownerA1, scope1);
                    actionsB.savepoint(sp1);
                    ownerA1.forEachParticipantLog(false, log -> log.runNewestFirstSinceNewestMark(null, e -> {
                        throw JdbcFailures.rethrow(e);
                    }));

                    // Pending begin #2 (newer, cancelled first): throws RuntimeException.
                    participantA2.context().addRollbackAction(() -> {
                        throw firstCancelFailure;
                    });
                    JdbcUtil.SpringRollbackActions.preparingNestedScope(ownerA2, scope2);
                    actionsB.savepoint(sp2);
                    ownerA2.forEachParticipantLog(false, log -> log.runNewestFirstSinceNewestMark(null, e -> {
                        throw JdbcFailures.rethrow(e);
                    }));

                    // afterCompletion must drain BOTH pending begins, still call ownerB.completed(),
                    // still run ownerB's rollback actions, and rethrow the VirtualMachineError with firstCancelFailure suppressed.
                    final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class,
                            () -> actionsB.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                    assertSame(secondCancelVmError, thrown);
                    assertTrue(List.of(thrown.getSuppressed()).contains(firstCancelFailure));
                    assertTrue(ownerB.isDeciding(), "owner.completed() must run even when cancelPendingBegin throws");
                    assertEquals(1, ownerBRollbackActionsRan.get(), "completeActions(status) must run even when cancelPendingBegin throws");
                } finally {
                    TransactionSynchronizationManager.unbindResourceIfPossible(dsB);
                    if (TransactionSynchronizationManager.isSynchronizationActive()) {
                        TransactionSynchronizationManager.clearSynchronization();
                    }
                    participantA2.commit();
                    participantA1.commit();
                }
            }));
        }
    }

    // -------------------------------------------------------------------------
    // [BUG-HIGH 3] All 6 reflective Method.invoke(...) sites in JdbcUtil Spring interop
    // -------------------------------------------------------------------------

    @Test
    void markJpaTransactionsRollbackOnlyUnwrapsErrorAndPreservesVmErrorPrecedence() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final ConnectionHolder ormHolder = new ConnectionHolder(() -> conn);
        TransactionSynchronizationManager.bindResource(ds, ormHolder);

        final AssertionError firstError = new AssertionError("jpa-tx-1-error");
        final OutOfMemoryError secondVmError = new OutOfMemoryError("jpa-tx-2-oom");
        final AtomicBoolean tx1Invoked = new AtomicBoolean(false);
        final AtomicBoolean tx2Invoked = new AtomicBoolean(false);

        final EntityTransaction tx1 = mock(EntityTransaction.class);
        when(tx1.isActive()).thenReturn(true);
        doAnswer(inv -> {
            tx1Invoked.set(true);
            throw firstError;
        }).when(tx1).setRollbackOnly();

        final EntityTransaction tx2 = mock(EntityTransaction.class);
        when(tx2.isActive()).thenReturn(true);
        doAnswer(inv -> {
            tx2Invoked.set(true);
            throw secondVmError;
        }).when(tx2).setRollbackOnly();

        final EntityManager em1 = mock(EntityManager.class);
        when(em1.getTransaction()).thenReturn(tx1);
        final EntityManager em2 = mock(EntityManager.class);
        when(em2.getTransaction()).thenReturn(tx2);

        final EntityManagerFactoryInfo emf1 = mock(EntityManagerFactoryInfo.class);
        when(emf1.getDataSource()).thenReturn(ds);
        final EntityManagerFactoryInfo emf2 = mock(EntityManagerFactoryInfo.class);
        when(emf2.getDataSource()).thenReturn(ds);

        TransactionSynchronizationManager.bindResource(emf1, new EntityManagerHolder(em1));
        TransactionSynchronizationManager.bindResource(emf2, new EntityManagerHolder(em2));

        final OutOfMemoryError thrown = assertThrows(OutOfMemoryError.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(ds));
        assertSame(secondVmError, thrown);
        assertTrue(tx1Invoked.get() && tx2Invoked.get(), "must attempt to mark every JPA transaction");
        assertTrue(List.of(thrown.getSuppressed()).contains(firstError));
    }

    @Test
    void markJpaTransactionsRollbackOnlyRestoresInterruptOnSneakyInterruptedException() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        TransactionSynchronizationManager.bindResource(ds, new ConnectionHolder(() -> conn));

        final InterruptedException interrupted = new InterruptedException("jpa-interrupted");
        final EntityTransaction tx = mock(EntityTransaction.class);
        when(tx.isActive()).thenReturn(true);
        doAnswer(inv -> sneakyThrow(interrupted)).when(tx).setRollbackOnly();

        final EntityManager em = mock(EntityManager.class);
        when(em.getTransaction()).thenReturn(tx);

        final EntityManagerFactoryInfo emf = mock(EntityManagerFactoryInfo.class);
        when(emf.getDataSource()).thenReturn(ds);
        TransactionSynchronizationManager.bindResource(emf, new EntityManagerHolder(em));

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(ds));
        assertSame(interrupted, thrown.getCause());
        assertTrue(Thread.interrupted(), "interrupt flag must be restored when wrapping InterruptedException");
    }

    @Test
    void jpaOwnerTransactionsAndDataSourceOfUnwrapErrorAndRestoreInterrupt() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        TransactionSynchronizationManager.bindResource(ds, new ConnectionHolder(() -> conn));

        // Site 2: jpaOwnerTransactions (getEntityManager throws AssertionError)
        final AssertionError emError = new AssertionError("em-error");
        final EntityManagerHolder errorHolder = new EntityManagerHolder(mock(EntityManager.class)) {
            @Override
            public EntityManager getEntityManager() {
                throw emError;
            }
        };
        final EntityManagerFactory emfKey = mock(EntityManagerFactory.class);
        TransactionSynchronizationManager.bindResource(emfKey, errorHolder);

        assertSame(emError, assertThrows(AssertionError.class,
                () -> JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(ds, TransactionSynchronizationManager.getResource(ds))));
        TransactionSynchronizationManager.unbindResource(emfKey);

        // Site 2: jpaOwnerTransactions (getEntityManager sneaky-throws InterruptedException)
        final EntityManagerHolder interruptedHolder = new EntityManagerHolder(mock(EntityManager.class)) {
            @Override
            public EntityManager getEntityManager() {
                return sneakyThrow(new InterruptedException("em-interrupted"));
            }
        };
        TransactionSynchronizationManager.bindResource(emfKey, interruptedHolder);
        assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(ds, TransactionSynchronizationManager.getResource(ds)));
        assertTrue(Thread.interrupted(), "interrupt flag must be restored in jpaOwnerTransactions");
        TransactionSynchronizationManager.unbindResource(emfKey);

        // Site 3: dataSourceOf (getDataSource throws AssertionError / sneaky InterruptedException)
        final EntityTransaction activeTx = mock(EntityTransaction.class);
        when(activeTx.isActive()).thenReturn(true);
        final EntityManager activeEm = mock(EntityManager.class);
        when(activeEm.getTransaction()).thenReturn(activeTx);

        final AssertionError dsError = new AssertionError("ds-error");
        final EntityManagerFactoryInfo failingFactory = mock(EntityManagerFactoryInfo.class);
        when(failingFactory.getDataSource()).thenThrow(dsError);
        TransactionSynchronizationManager.bindResource(failingFactory, new EntityManagerHolder(activeEm));

        assertSame(dsError, assertThrows(AssertionError.class,
                () -> JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(ds, TransactionSynchronizationManager.getResource(ds))));
        TransactionSynchronizationManager.unbindResource(failingFactory);

        final EntityManagerFactoryInfo interruptedFactory = mock(EntityManagerFactoryInfo.class);
        when(interruptedFactory.getDataSource()).thenAnswer(inv -> sneakyThrow(new InterruptedException("ds-interrupted")));
        TransactionSynchronizationManager.bindResource(interruptedFactory, new EntityManagerHolder(activeEm));

        assertFalse(JdbcUtil.SpringRollbackActions.canMarkRollbackOnly(ds, TransactionSynchronizationManager.getResource(ds)));
        assertTrue(Thread.interrupted(), "interrupt flag must be restored in dataSourceOf");
    }

    @Test
    void savepointCandidateHeldByUnwrapsErrorAndRestoresInterrupt() {
        TransactionSynchronizationManager.initSynchronization();
        final SpringTransactionOwners.Owner owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final JdbcUtil.SpringRollbackActions actions = JdbcUtil.SpringRollbackActions.registerFirst(owner);
        assertNotNull(actions);

        // Error case: two savepoints observed -> ambiguous begin -> invokes AbstractTransactionStatus.getSavepoint().
        final AssertionError spError = new AssertionError("getSavepoint-error");
        final AbstractTransactionStatus errorScope = new AbstractTransactionStatus() {
            @Override
            public boolean isNewTransaction() {
                return false;
            }

            @Override
            protected Object getSavepoint() {
                throw spError;
            }
        };

        JdbcUtil.SpringRollbackActions.preparingNestedScope(owner, errorScope);
        actions.savepoint(new Object());
        actions.savepoint(new Object());

        assertSame(spError, assertThrows(AssertionError.class, () -> JdbcUtil.SpringRollbackActions.nestedScopeStarted(owner, errorScope, true)));

        // InterruptedException case
        final AbstractTransactionStatus interruptedScope = new AbstractTransactionStatus() {
            @Override
            public boolean isNewTransaction() {
                return false;
            }

            @Override
            protected Object getSavepoint() {
                return sneakyThrow(new InterruptedException("getSavepoint-interrupted"));
            }
        };

        JdbcUtil.SpringRollbackActions.preparingNestedScope(owner, interruptedScope);
        actions.savepoint(new Object());
        actions.savepoint(new Object());

        JdbcUtil.SpringRollbackActions.nestedScopeStarted(owner, interruptedScope, true);
        assertTrue(Thread.interrupted(), "interrupt flag must be restored in SavepointCandidate.heldBy");
    }

    @Test
    void springConnectionHolderAccessUnwrapsErrorAndRestoresInterrupt() {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);

        // Site 5: detachSynchronizedConnection -> ConnectionHolder.setConnection(Connection)
        final AssertionError setConnError = new AssertionError("setConnection-error");
        final ConnectionHolder setConnErrorHolder = new ConnectionHolder(conn) {
            @Override
            protected void setConnection(final Connection connection) {
                throw setConnError;
            }
        };
        TransactionSynchronizationManager.bindResource(ds, setConnErrorHolder);
        assertSame(setConnError, assertThrows(AssertionError.class, () -> JdbcUtil.detachAbortedSpringConnection(conn, ds)));
        TransactionSynchronizationManager.unbindResource(ds);

        final ConnectionHolder setConnInterruptedHolder = new ConnectionHolder(conn) {
            @Override
            protected void setConnection(final Connection connection) {
                sneakyThrow(new InterruptedException("setConnection-interrupted"));
            }
        };
        TransactionSynchronizationManager.bindResource(ds, setConnInterruptedHolder);
        JdbcUtil.detachAbortedSpringConnection(conn, ds);
        assertTrue(Thread.interrupted(), "interrupt flag must be restored in detachSynchronizedConnection");
        TransactionSynchronizationManager.unbindResource(ds);

        // Site 6: isTransactionActive -> ConnectionHolder.isTransactionActive()
        final AssertionError activeError = new AssertionError("isTransactionActive-error");
        final ConnectionHolder activeErrorHolder = new ConnectionHolder(conn) {
            @Override
            protected boolean isTransactionActive() {
                throw activeError;
            }
        };
        TransactionSynchronizationManager.bindResource(ds, activeErrorHolder);
        assertSame(activeError, assertThrows(AssertionError.class, () -> JdbcUtil.isInTransaction(ds)));
        TransactionSynchronizationManager.unbindResource(ds);

        final InterruptedException activeInterrupted = new InterruptedException("isTransactionActive-interrupted");
        final ConnectionHolder activeInterruptedHolder = new ConnectionHolder(conn) {
            @Override
            protected boolean isTransactionActive() {
                return sneakyThrow(activeInterrupted);
            }
        };
        TransactionSynchronizationManager.bindResource(ds, activeInterruptedHolder);
        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.isInTransaction(ds));
        assertSame(activeInterrupted, thrown.getCause());
        assertTrue(Thread.interrupted(), "interrupt flag must be restored in isTransactionActive");
    }

    // -------------------------------------------------------------------------
    // [BUG-HIGH 4] createCloseHandler for TransactionAwareDataSourceProxy
    // -------------------------------------------------------------------------

    @Test
    void createCloseHandlerWithTransactionAwareProxyChecksBothDirectAndTargetResources() throws SQLException {
        final JdbcDataSource target = newH2DataSource();
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(target);

        try (Connection keeper = target.getConnection()) {
            // Case 1: synchronization disabled -> target bound, direct resource is null.
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(target);
            manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate inner = new TransactionTemplate(manager);
            inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            new TransactionTemplate(manager).executeWithoutResult(outerStatus -> {
                final Connection outerConn = ((ConnectionHolder) TransactionSynchronizationManager.getResource(target)).getConnection();
                assertNull(TransactionSynchronizationManager.getResource(proxy));

                final Connection acquired = JdbcUtil.getConnection(proxy);
                final Runnable closeHandler = JdbcUtil.createCloseHandler(acquired, proxy);

                inner.executeWithoutResult(innerStatus -> closeHandler.run());

                try {
                    assertFalse(outerConn.isClosed(), "closing while target holder changed must NOT close outer connection");
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });

            // Case 2: direct resource bound on proxy changes while target resource stays bound.
            final Connection physical = target.getConnection();
            try {
                final ConnectionHolder targetHolder = new ConnectionHolder(physical);
                final ConnectionHolder directHolder = new ConnectionHolder(physical);
                directHolder.requested();
                TransactionSynchronizationManager.bindResource(target, targetHolder);
                TransactionSynchronizationManager.bindResource(proxy, directHolder);

                final Runnable closeHandler = JdbcUtil.createCloseHandler(physical, proxy);

                // Replace ONLY the direct binding on proxy while keeping target binding unchanged.
                TransactionSynchronizationManager.unbindResource(proxy);
                closeHandler.run();

                assertFalse(physical.isClosed(), "closing after direct resource changed must NOT close the connection");
                assertFalse(directHolder.isOpen(), "captured direct holder reference count must be released");
            } finally {
                TransactionSynchronizationManager.unbindResourceIfPossible(proxy);
                TransactionSynchronizationManager.unbindResourceIfPossible(target);
                physical.close();
            }
        }
    }

    // -------------------------------------------------------------------------
    // [BUG-HIGH 5] createConnection(String|Class, ...) rejects non-Driver before <clinit>
    // -------------------------------------------------------------------------

    private static final AtomicBoolean STRING_NON_DRIVER_INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean CLASS_NON_DRIVER_INITIALIZED = new AtomicBoolean(false);

    public static final class NonDriverForStringTest {
        static {
            STRING_NON_DRIVER_INITIALIZED.set(true);
        }
    }

    public static final class NonDriverForClassTest {
        static {
            CLASS_NON_DRIVER_INITIALIZED.set(true);
        }
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void createConnectionRejectsNonDriverBeforeStaticInitialization() {
        assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection(NonDriverForStringTest.class.getName(), "jdbc:h2:mem:ignored", "sa", ""));
        assertFalse(STRING_NON_DRIVER_INITIALIZED.get(), "createConnection(String, ...) must not run <clinit> on a non-Driver");

        final Class rawClass = NonDriverForClassTest.class;
        assertThrows(ClassCastException.class, () -> JdbcUtil.createConnection((Class<? extends Driver>) rawClass, "jdbc:h2:mem:ignored", "sa", ""));
        assertFalse(CLASS_NON_DRIVER_INITIALIZED.get(), "createConnection(Class, ...) must not run <clinit> on a non-Driver");
    }

    // -------------------------------------------------------------------------
    // [BUG-MED 6] TransactionContext appender Error resilience
    // -------------------------------------------------------------------------

    @Test
    void failureLoggingNewTransactionReleasesTheConnectionBeforeTheScopeIsPublished() throws SQLException {
        final Connection connection = mockTransactionConnection();
        final DataSource source = mockDataSource(connection);
        final AssertionError failure = new AssertionError("failed to log new transaction");
        final AtomicInteger errors = new AtomicInteger();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Created new SqlTransaction", errors, () -> failure,
                () -> assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(source, IsolationLevel.SERIALIZABLE))));

        assertEquals(1, errors.get());
        assertNull(TransactionContext.getTransaction(source, SqlTransaction.CreatedBy.JDBC_UTIL));
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).setAutoCommit(true);
        verify(connection).close();
    }

    @Test
    void transactionContextAppenderErrorNeverSkipsCleanupOrMasksPrimaryFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final AtomicInteger errors = new AtomicInteger();

        // 1. Constructor log throws AssertionError -> connection state restored & connection closed, no leak.
        withLoggerThrowingErrorOn(SqlTransaction.class, "Started transaction", errors, () -> new AssertionError("appender-start"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds)));
        assertEquals(1, errors.get());
        verify(conn).setAutoCommit(false);
        verify(conn).setAutoCommit(true);
        verify(conn).close();
        assertNull(TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL));

        // 2. enterScope log AND JdbcUtil reuse log throwing AssertionError -> isolation restored, no leaked scope on _openScopes.
        final Connection conn2 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn2);
        when(conn2.getAutoCommit()).thenReturn(true);
        when(conn2.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        withLoggerThrowingErrorOn(SqlTransaction.class, "Entered transaction scope", errors, () -> new AssertionError("appender-enter"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)));
        verify(conn2).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn2).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(1, outer.context().depth(), "failed enterScope log must not leave a leaked scope");

        withLoggerThrowingErrorOn(JdbcUtil.class, "Reusing existing SqlTransaction", errors, () -> new AssertionError("appender-reuse"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)));
        verify(conn2, org.mockito.Mockito.times(2)).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn2, org.mockito.Mockito.times(2)).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(1, outer.context().depth(), "failed reuse log must not leave a leaked scope");
        outer.commit();
        verify(conn2).commit();
        verify(conn2).close();

        // 3. commit fails with SQLException AND logger throws AssertionError -> SQLException stays primary, rollback & close still run.
        final Connection conn3 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn3);
        when(conn3.getAutoCommit()).thenReturn(true);
        when(conn3.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final SQLException commitSqlEx = new SQLException("commit-boom");
        doThrow(commitSqlEx).when(conn3).commit();

        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx3 = JdbcUtil.beginTransaction(ds);
        tx3.context().addRollbackAction(rollbackActions::incrementAndGet);

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to commit", errors, () -> new AssertionError("appender-commit"), () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx3::commit);
            assertSame(commitSqlEx, thrown.getCause(), "primary commit SQLException must not be masked by appender Error");
        });
        assertEquals(1, rollbackActions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx3.status());
        verify(conn3).rollback();
        verify(conn3).close();

        // 4. executeRollback & resetAndCloseConnection logs throw AssertionError -> rollback, actions, and close still run.
        final Connection conn4 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn4);
        when(conn4.getAutoCommit()).thenReturn(true);
        when(conn4.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final SQLException resetSql = new SQLException("reset-failed");
        doThrow(resetSql).when(conn4).setAutoCommit(true);

        final AtomicInteger rb4 = new AtomicInteger();
        final AtomicInteger rbErrors = new AtomicInteger();
        final SqlTransaction tx4 = JdbcUtil.beginTransaction(ds);
        tx4.context().addRollbackAction(rb4::incrementAndGet);

        final AssertionError rollbackLog = new AssertionError("appender-rollback");
        final AssertionError resetLog = new AssertionError("appender-reset");
        withLoggerThrowingErrorOn(SqlTransaction.class, "", rbErrors, () -> rbErrors.get() == 1 ? rollbackLog : resetLog,
                () -> assertSame(rollbackLog, assertThrows(AssertionError.class, tx4::rollback)));
        assertEquals(List.of(resetLog), List.of(rollbackLog.getSuppressed()));
        assertEquals(List.of(resetSql), List.of(resetLog.getSuppressed()));
        assertTrue(rbErrors.get() >= 2, "both rollback-success and reset-autoCommit appender errors must be hit");
        assertEquals(1, rb4.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx4.status());
        verify(conn4).rollback();
        verify(conn4).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(conn4).close();
    }

    // -------------------------------------------------------------------------
    // [BUG-MED 7] JdbcUtil.disableSqlLog() clears ThreadLocal & resets default length
    // -------------------------------------------------------------------------

    @Test
    void disableSqlLogRemovesThreadLocalEvenAfterCustomMaxLength() {
        JdbcUtil.enableSqlLog(4096);
        assertTrue(JdbcUtil.isSqlLogEnabled());
        assertEquals(4096, JdbcUtil.sqlLogConfig().maxSqlLogLength);
        assertNotNull(JdbcUtil.isSQLLogEnabled_TL.get());

        JdbcUtil.disableSqlLog();
        assertFalse(JdbcUtil.isSqlLogEnabled());
        assertEquals(JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH, JdbcUtil.sqlLogConfig().maxSqlLogLength);
        assertNull(JdbcUtil.isSQLLogEnabled_TL.get());
    }

    // -------------------------------------------------------------------------
    // [BUG-MED 8] discardRemainingResults & iterateAllResultSets.closeResource()
    // -------------------------------------------------------------------------

    @Test
    void discardRemainingResultsPreservesPrimarySqlExceptionOverCloseErrorAndPrioritizesVmError() throws SQLException {
        // Subcase 1: primary SQLException + non-VM AssertionError on close -> SQLException stays primary with AssertionError suppressed.
        final Statement stmt1 = mock(Statement.class);
        final ResultSet rs1 = mock(ResultSet.class);
        final SQLException primarySql = new SQLException("drain-failed");
        final AssertionError closeError = new AssertionError("close-error");

        when(rs1.next()).thenReturn(false);
        when(stmt1.getMoreResults()).thenThrow(primarySql);
        doThrow(closeError).when(rs1).close();

        final SQLException thrown1 = assertThrows(SQLException.class, () -> JdbcUtil.discardRemainingResults(stmt1, true, ResultSetProxy.wrap(rs1, true)));
        assertSame(primarySql, thrown1);
        assertTrue(List.of(thrown1.getSuppressed()).contains(closeError));

        // Subcase 2: primary SQLException + OutOfMemoryError on close -> OutOfMemoryError takes precedence.
        final Statement stmt2 = mock(Statement.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final SQLException primarySql2 = new SQLException("drain-failed-2");
        final OutOfMemoryError closeOom = new OutOfMemoryError("close-oom");

        when(rs2.next()).thenReturn(false);
        when(stmt2.getMoreResults()).thenThrow(primarySql2);
        doThrow(closeOom).when(rs2).close();

        final OutOfMemoryError thrown2 = assertThrows(OutOfMemoryError.class,
                () -> JdbcUtil.discardRemainingResults(stmt2, true, ResultSetProxy.wrap(rs2, true)));
        assertSame(closeOom, thrown2);
        assertTrue(List.of(thrown2.getSuppressed()).contains(primarySql2));
    }

    @Test
    void lastStreamingCursorWarningCannotReplaceTheFailedRead() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData md = mock(DatabaseMetaData.class);
        final ResultSet rows = mock(ResultSet.class);
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(md);
        when(md.getDriverName()).thenReturn("MySQL Connector/J");
        when(stmt.getResultSet()).thenReturn(rows);
        final SQLException read = new SQLException("cannot get update count");
        final SQLException close = new SQLException("last cursor");
        final AssertionError diagnostic = new AssertionError("warning failed");
        when(stmt.getUpdateCount()).thenThrow(read);
        doThrow(close).when(rows).close();

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(stmt, true);
        iterator.next();
        assertSame(read, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, iterator::closeResource);
            assertSame(read, thrown.getCause());
            assertEquals(List.of(diagnostic), List.of(thrown.getSuppressed()));
            assertEquals(List.of(close), List.of(diagnostic.getSuppressed()));
        });
        verify(rows).close();
    }

    @Test
    void fatalParameterClearWarningPreservesTheDriverFailure() throws SQLException {
        for (final boolean batch : List.of(false, true)) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException clear = new SQLException("driver clear failed");
            final AssertionError diagnostic = new AssertionError("warning failed");
            if (batch) {
                doThrow(clear).when(stmt).clearBatch();
            } else {
                doThrow(clear).when(stmt).clearParameters();
            }

            withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to clear", new AtomicInteger(), () -> diagnostic, () -> {
                assertSame(diagnostic, assertThrows(AssertionError.class, () -> {
                    if (batch) {
                        JdbcUtil.executeBatch(stmt);
                    } else {
                        JdbcUtil.executeUpdate(stmt);
                    }
                }));
                assertEquals(List.of(clear), List.of(diagnostic.getSuppressed()));
            });
        }
    }

    @Test
    void iterateAllResultSetsPreservesPrimarySqlExceptionWhenClosingLastStreamedResultThrowsError() throws SQLException {
        // Subcase 1: non-VM Error from closeLastStreamedResult(primaryFailure) is suppressed on UncheckedSQLException.
        final Statement stmt1 = mock(Statement.class);
        final Connection conn1 = mock(Connection.class);
        final DatabaseMetaData md1 = mock(DatabaseMetaData.class);
        final ResultSet rs1 = mock(ResultSet.class);

        when(stmt1.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt1.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt1.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt1.getConnection()).thenReturn(conn1);
        when(conn1.getMetaData()).thenReturn(md1);
        when(md1.getDriverName()).thenReturn("MySQL Connector/J");
        when(stmt1.getResultSet()).thenReturn(rs1);
        when(rs1.next()).thenReturn(false);

        final SQLException primarySql1 = new SQLException("update-count-failed");
        final AssertionError closeError = new AssertionError("close-last-streamed-error");
        // 2nd hasNext() advances past first result -> getMoreResults() == false sets lastStreamedResult = previous,
        // then getUpdateCount() throws so lastStreamedResult stays held when closeResource() also hits getUpdateCount().
        when(stmt1.getMoreResults()).thenReturn(false);
        when(stmt1.getUpdateCount()).thenThrow(primarySql1);
        doThrow(closeError).when(rs1).close();

        final ObjIteratorEx<ResultSet> it1 = JdbcUtil.iterateAllResultSets(stmt1, true);
        assertTrue(it1.hasNext());
        final ResultSet first1 = it1.next();
        assertNotNull(first1);
        final UncheckedSQLException advanceEx1 = assertThrows(UncheckedSQLException.class, it1::hasNext);
        assertSame(primarySql1, advanceEx1.getCause());
        verify(rs1, never()).close();

        final UncheckedSQLException thrown1 = assertThrows(UncheckedSQLException.class, it1::closeResource);
        assertSame(primarySql1, thrown1.getCause());
        assertTrue(List.of(thrown1.getSuppressed()).contains(closeError),
                "non-VM Error from closeLastStreamedResult must be suppressed on UncheckedSQLException");
        verify(rs1).close();

        // Subcase 2: VirtualMachineError from closeLastStreamedResult(primaryFailure) takes precedence over UncheckedSQLException.
        final Statement stmt2 = mock(Statement.class);
        final Connection conn2 = mock(Connection.class);
        final DatabaseMetaData md2 = mock(DatabaseMetaData.class);
        final ResultSet rs2 = mock(ResultSet.class);

        when(stmt2.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt2.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt2.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt2.getConnection()).thenReturn(conn2);
        when(conn2.getMetaData()).thenReturn(md2);
        when(md2.getDriverName()).thenReturn("MySQL Connector/J");
        when(stmt2.getResultSet()).thenReturn(rs2);
        when(rs2.next()).thenReturn(false);

        final SQLException primarySql2 = new SQLException("update-count-failed-2");
        final OutOfMemoryError closeOom = new OutOfMemoryError("close-last-streamed-oom");
        when(stmt2.getMoreResults()).thenReturn(false);
        when(stmt2.getUpdateCount()).thenThrow(primarySql2);
        doThrow(closeOom).when(rs2).close();

        final ObjIteratorEx<ResultSet> it2 = JdbcUtil.iterateAllResultSets(stmt2, true);
        assertTrue(it2.hasNext());
        assertNotNull(it2.next());
        final UncheckedSQLException advanceEx2 = assertThrows(UncheckedSQLException.class, it2::hasNext);
        assertSame(primarySql2, advanceEx2.getCause());
        verify(rs2, never()).close();

        final OutOfMemoryError thrown2 = assertThrows(OutOfMemoryError.class, it2::closeResource);
        assertSame(closeOom, thrown2);
        assertEquals(1, thrown2.getSuppressed().length);
        assertTrue(thrown2.getSuppressed()[0] instanceof UncheckedSQLException);
        assertSame(primarySql2, thrown2.getSuppressed()[0].getCause());
        verify(rs2).close();
    }

    // -------------------------------------------------------------------------
    // [BUG-MED 9] buildIdAccessors empty single column label & invalid composite idType
    // -------------------------------------------------------------------------

    @Test
    void buildIdAccessorsHandlesEmptySingleColumnLabelAndRejectsUnsupportedCompositeIdType() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(77L);
        when(rs.getObject(1)).thenReturn(77L);

        // Entity with one @ReadOnlyId property -> empty/null single label maps to that generated ID property.
        final var withGen = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithGeneratedId.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        final EntityId extractedEmpty = (EntityId) withGen._1.apply(rs, Collections.singletonList(""));
        assertEquals(Long.valueOf(77L), extractedEmpty.get("seqId"));

        final EntityId extractedNull = (EntityId) withGen._1.apply(rs, Collections.singletonList(null));
        assertEquals(Long.valueOf(77L), extractedNull.get("seqId"));

        // Entity without declared generated ID property -> empty single label returns empty EntityId (no IAE).
        final var withoutGen = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithoutGeneratedId.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        final EntityId emptyId = (EntityId) withoutGen._1.apply(rs, Collections.singletonList(""));
        assertTrue(emptyId.isEmpty());

        // Unsupported composite ID type (neither EntityId nor bean/record) fails fast with IllegalArgumentException.
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithGeneratedId.class, NamingPolicy.SNAKE_CASE, String.class));
    }

    // -------------------------------------------------------------------------
    // [BUG-MED 10] getAllColumnValues(rs, String) null metadata & getAllColumnValues(rs, int) index check
    // -------------------------------------------------------------------------

    @Test
    void getAllColumnValuesGuardsNullMetadataAndNonPositiveColumnIndex() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.findColumn("missing")).thenThrow(new SQLException("column not found"));
        when(rs.getMetaData()).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, "missing"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, 0));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, -5));
        verify(rs, never()).next();
    }

    // -------------------------------------------------------------------------
    // [BUG-LOW 11-15]
    // -------------------------------------------------------------------------

    @Test
    void idSnapshotTreatsDateAndTimestampAsDistinctSymmetrically() {
        final long millis = 1_700_000_000_000L;
        final var entityInfo = ParserUtil.getBeanInfo(DateIdEntity.class);

        // Direction 1: written as java.util.Date, then mutated to java.sql.Timestamp with same millis -> must NOT overwrite.
        final DateIdEntity e1 = new DateIdEntity();
        e1.setId(null);
        final RollbackActionLog.IdSnapshot snap1 = RollbackActionLog.captureIdValues(List.of(e1), List.of("id"), entityInfo);
        e1.setId(new Date(millis));
        snap1.recordWrittenValues();
        final Timestamp userTs = new Timestamp(millis);
        e1.setId(userTs);
        snap1.run();
        assertSame(userTs, e1.getId(), "Date -> Timestamp subtype change must be recognized as application modification");

        // Direction 2: written as java.sql.Timestamp, then mutated to java.util.Date with same millis -> must NOT overwrite.
        final DateIdEntity e2 = new DateIdEntity();
        e2.setId(null);
        final RollbackActionLog.IdSnapshot snap2 = RollbackActionLog.captureIdValues(List.of(e2), List.of("id"), entityInfo);
        e2.setId(new Timestamp(millis));
        snap2.recordWrittenValues();
        final Date userDate = new Date(millis);
        e2.setId(userDate);
        snap2.run();
        assertSame(userDate, e2.getId(), "Timestamp -> Date subtype change must be recognized as application modification");
    }

    @Test
    void callOutsideTransactionResumesSpringAndRestoresOuterChainWhenLeakCleanupThrowsError() throws SQLException {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
                try {
                    final SqlTransaction.CreatedBy failingRegistry = mock(SqlTransaction.CreatedBy.class);
                    final AssertionError suspendFailure = new AssertionError("suspend failed");
                    doThrow(suspendFailure).when(failingRegistry).replace(ds, null);
                    final AtomicBoolean called = new AtomicBoolean();
                    assertSame(suspendFailure, assertThrows(AssertionError.class,
                            () -> TransactionContext.callOutsideTransaction(ds, failingRegistry, "outside", () -> called.compareAndSet(false, true))));
                    assertFalse(called.get());
                    verify(failingRegistry, never()).current(ds);
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL));

                    // 1. Leaked inner transaction rollback throws AssertionError (caught inside rollBackLeftOpen).
                    final AssertionError leakRollbackError = new AssertionError("leaked-rollback-error");

                    final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
                        leaked.context().addRollbackAction(() -> {
                            throw leakRollbackError;
                        });
                        // Intentionally leave 'leaked' open.
                    }));

                    assertTrue(List.of(thrown.getSuppressed()).contains(leakRollbackError));
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds), "Spring participation must be resumed");
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored");

                    // 2. Catch block around resumeSpringTransactional: still cleans up leaked inner tx and restores outer chain.
                    final AssertionError resumeError = new AssertionError("resume-spring-error");
                    final AtomicReference<SqlTransaction> leakedRef = new AtomicReference<>();
                    try (MockedStatic<JdbcUtil> ju = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                        ju.when(() -> JdbcUtil.resumeSpringTransactional(any())).thenAnswer(inv -> {
                            inv.callRealMethod();
                            throw resumeError;
                        });

                        final AssertionError thrownResume = assertThrows(AssertionError.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            leakedRef.set(JdbcUtil.beginTransaction(ds));
                            // Intentionally leave leakedRef open.
                        }));

                        assertSame(resumeError, thrownResume);
                        assertTrue(List.of(thrownResume.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance),
                                "leak IllegalStateException must be suppressed on resumeSpringTransactional failure");
                    }
                    assertEquals(SqlTransaction.Status.ROLLED_BACK, leakedRef.get().status(),
                            "leaked inner transaction must still be rolled back when resumeSpringTransactional fails");
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored when resumeSpringTransactional fails");

                    // 2b. When cmd also fails while resumeSpringTransactional throws, cmd failure stays primary.
                    final IllegalArgumentException cmdFailure = new IllegalArgumentException("cmd-boom");
                    final AssertionError resumeError2 = new AssertionError("resume-spring-error-2");
                    try (MockedStatic<JdbcUtil> ju = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                        ju.when(() -> JdbcUtil.resumeSpringTransactional(any())).thenAnswer(inv -> {
                            inv.callRealMethod();
                            throw resumeError2;
                        });

                        final IllegalArgumentException thrownCmd = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            throw cmdFailure;
                        }));

                        assertSame(cmdFailure, thrownCmd);
                        assertTrue(List.of(thrownCmd.getSuppressed()).contains(resumeError2));
                    }
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL));

                    // 3. Catch block around leak cleanup (TransactionContext.callOutsideTransaction): restores outer chain & resumes Spring.
                    final AssertionError innerRollbackError = new AssertionError("inner-rollback-error");
                    final AssertionError leakCleanupError = new AssertionError("leak-cleanup-block-error");
                    try (MockedStatic<JdbcFailures> jf = mockStatic(JdbcFailures.class, CALLS_REAL_METHODS)) {
                        jf.when(() -> JdbcFailures.addSuppressed(any(), same(innerRollbackError))).thenThrow(leakCleanupError);

                        final AssertionError thrownCleanup = assertThrows(AssertionError.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
                            leaked.context().addRollbackAction(() -> {
                                throw innerRollbackError;
                            });
                            // Intentionally leave 'leaked' open.
                        }));

                        assertSame(leakCleanupError, thrownCleanup);
                        assertTrue(List.of(thrownCleanup.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance),
                                "constructed leakFailure must be attached to leakCleanupError");
                    }
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds), "Spring participation must remain resumed after leak cleanup Error");
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored even when leak cleanup block throws Error");
                } finally {
                    outer.commit();
                }
            });
        }
    }

    @Test
    void defaultSqlExtractorHandlesNullUnwrap() throws SQLException {
        final HikariProxyPreparedStatement stmt = mock(HikariProxyPreparedStatement.class);
        when(stmt.isWrapperFor(Statement.class)).thenReturn(true);
        when(stmt.unwrap(Statement.class)).thenReturn(null);
        when(stmt.toString()).thenReturn("SELECT 42");

        assertEquals("SELECT 42", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(stmt));
        verify(stmt).unwrap(Statement.class);
    }

    @Test
    void freeBlobAndFreeClobSelfSuppressionDoesNotFalselySetInterruptFlag(@TempDir final Path tempDir) throws Exception {
        final InterruptedException sharedInterrupted = new InterruptedException("shared-interrupted");

        final Blob blob = mock(Blob.class);
        when(blob.getBinaryStream()).thenAnswer(inv -> sneakyThrow(sharedInterrupted));
        doAnswer(inv -> sneakyThrow(sharedInterrupted)).when(blob).free();

        final Throwable blobThrown = assertThrows(Throwable.class, () -> JdbcUtil.writeBlobToFile(blob, tempDir.resolve("blob.bin").toFile()));
        assertSame(sharedInterrupted, blobThrown);
        assertEquals(0, blobThrown.getSuppressed().length);
        assertFalse(Thread.interrupted(), "self-suppression must NOT set interrupt flag for a still-propagating InterruptedException");

        final Clob clob = mock(Clob.class);
        when(clob.getCharacterStream()).thenAnswer(inv -> sneakyThrow(sharedInterrupted));
        doAnswer(inv -> sneakyThrow(sharedInterrupted)).when(clob).free();

        final Throwable clobThrown = assertThrows(Throwable.class, () -> JdbcUtil.writeClobToFile(clob, tempDir.resolve("clob.txt").toFile()));
        assertSame(sharedInterrupted, clobThrown);
        assertEquals(0, clobThrown.getSuppressed().length);
        assertFalse(Thread.interrupted(), "self-suppression must NOT set interrupt flag for a still-propagating InterruptedException");
    }

    @Test
    void freeQuietlyArraySwallowsUndeclaredCheckedThrowableAndRestoresInterruptWhilePropagatingError() throws Exception {
        final java.lang.reflect.Method freeQuietly = JdbcUtil.class.getDeclaredMethod("freeQuietly", Array.class);
        freeQuietly.setAccessible(true);

        final Array interruptedArray = mock(Array.class);
        doAnswer(inv -> sneakyThrow(new InterruptedException("array-free-interrupted"))).when(interruptedArray).free();
        freeQuietly.invoke(null, interruptedArray);
        assertTrue(Thread.interrupted(), "undeclared InterruptedException from Array.free() must be swallowed with interrupt restored");

        final Array errorArray = mock(Array.class);
        final AssertionError freeError = new AssertionError("array-free-error");
        doThrow(freeError).when(errorArray).free();
        final java.lang.reflect.InvocationTargetException ite = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> freeQuietly.invoke(null, errorArray));
        assertSame(freeError, ite.getCause(), "non-AbstractMethodError Error from Array.free() must propagate");
    }

    // -------------------------------------------------------------------------
    // Bridge helper runWithTableProbeSavepoint + consistency & perf improvements
    // -------------------------------------------------------------------------

    @Test
    void runWithTableProbeSavepointGuardsPostgreSqlAndSkipsNonPostgreSql() throws SQLException {
        // PostgreSQL with auto-commit off: success -> sets and releases savepoint.
        final Connection pgConn = mock(Connection.class);
        final DatabaseMetaData pgMeta = mock(DatabaseMetaData.class);
        final Savepoint sp = mock(Savepoint.class);
        when(pgConn.getMetaData()).thenReturn(pgMeta);
        when(pgMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgConn.getAutoCommit()).thenReturn(false);
        when(pgConn.setSavepoint()).thenReturn(sp);

        assertEquals("ok", JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> "ok"));
        verify(pgConn).releaseSavepoint(sp);
        verify(pgConn, never()).rollback(any(Savepoint.class));

        // PostgreSQL failure -> rolls back & releases savepoint, preserves primary SQLException.
        final SQLException probeFailure = new SQLException("probe-failed");
        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> {
            throw probeFailure;
        }));
        assertSame(probeFailure, thrown);
        verify(pgConn).rollback(sp);

        // PostgreSQL failure where rollback throws VirtualMachineError -> VM error takes precedence.
        final OutOfMemoryError rollbackVmError = new OutOfMemoryError("rb-oom");
        doThrow(rollbackVmError).when(pgConn).rollback(sp);
        final OutOfMemoryError vmThrown = assertThrows(OutOfMemoryError.class, () -> JdbcUtil.runWithTableProbeSavepoint(pgConn, () -> {
            throw new SQLException("probe-failed-2");
        }));
        assertSame(rollbackVmError, vmThrown);
        assertEquals(1, vmThrown.getSuppressed().length);

        // MySQL -> no savepoint created.
        final Connection mysqlConn = mock(Connection.class);
        final DatabaseMetaData mysqlMeta = mock(DatabaseMetaData.class);
        when(mysqlConn.getMetaData()).thenReturn(mysqlMeta);
        when(mysqlMeta.getDatabaseProductName()).thenReturn("MySQL");

        assertEquals(123, JdbcUtil.runWithTableProbeSavepoint(mysqlConn, () -> 123));
        verify(mysqlConn, never()).setSavepoint();
    }

    @Test
    void unboundParticipatingRollbackRestoresIdsImmediatelyAndPropagatesActionError() throws SQLException {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            createItemsTable(keeper);
            final ReviewItemDao dao = JdbcUtil.createDao(ReviewItemDao.class, ds);
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);
            final TransactionTemplate outer = new TransactionTemplate(manager);
            final TransactionTemplate requiresNew = new TransactionTemplate(manager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            final ReviewItem outerItem = item("outer");

            assertThrows(UnexpectedRollbackException.class, () -> outer.executeWithoutResult(outerStatus -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(ds);
                assertNotNull(dao.insert(outerItem));

                // Suspend outer Spring transaction with REQUIRES_NEW and roll back the participating scope while unbound.
                requiresNew.executeWithoutResult(innerStatus -> {
                    participating.rollback();
                    // Immediate ID restoration must already have happened on the suspended tracked owner's log!
                    assertNull(outerItem.getId(), "unbound participating rollback must immediately restore entity IDs");
                    assertFalse(innerStatus.isRollbackOnly());
                });

                assertTrue(outerStatus.isRollbackOnly());
            }));

            assertNull(outerItem.getId());
            assertEquals(0, countReviewItems(keeper));

            // Also verify an Error thrown by a rollback action propagates from unbound participating rollback.
            final AssertionError actionError = new AssertionError("unbound-action-error");
            assertThrows(UnexpectedRollbackException.class, () -> outer.executeWithoutResult(outerStatus -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(ds);
                assertTrue(JdbcUtil.registerSpringRollbackAction(ds, () -> {
                    throw actionError;
                }));

                requiresNew.executeWithoutResult(innerStatus -> {
                    assertSame(actionError, assertThrows(AssertionError.class, participating::rollback));
                    assertFalse(innerStatus.isRollbackOnly());
                });
            }));
        }
    }

    @Test
    void callAndRunInTransactionWithIsolationLevelValidateAndApplyIsolation() throws SQLException {
        final DataSource mockDs = mock(DataSource.class);

        // Validation happens before acquiring a connection.
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, null, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.NONE, () -> 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.READ_COMMITTED,
                (com.landawn.abacus.util.Throwables.Callable<Integer, RuntimeException>) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.callInTransaction(mockDs, IsolationLevel.NONE, (Connection c) -> 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, null, () -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, IsolationLevel.NONE, () -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runInTransaction(mockDs, IsolationLevel.NONE, (Connection c) -> {
        }));
        verify(mockDs, never()).getConnection();

        // Applies isolation on real H2 connection and commits.
        final JdbcDataSource ds = newH2DataSource();
        try (Connection keeper = ds.getConnection()) {
            final int seenCallable = JdbcUtil.callInTransaction(ds, IsolationLevel.SERIALIZABLE, () -> {
                final TransactionContext ctx = TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL);
                assertNotNull(ctx);
                return ctx.connection().getTransactionIsolation();
            });
            assertEquals(Connection.TRANSACTION_SERIALIZABLE, seenCallable);

            final int seenFunction = JdbcUtil.callInTransaction(ds, IsolationLevel.READ_COMMITTED, Connection::getTransactionIsolation);
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, seenFunction);

            final AtomicInteger seenRunnable = new AtomicInteger();
            JdbcUtil.runInTransaction(ds, IsolationLevel.REPEATABLE_READ, () -> {
                final TransactionContext ctx = TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL);
                assertNotNull(ctx);
                seenRunnable.set(ctx.connection().getTransactionIsolation());
            });
            assertEquals(Connection.TRANSACTION_REPEATABLE_READ, seenRunnable.get());

            final AtomicInteger seenConsumer = new AtomicInteger();
            JdbcUtil.runInTransaction(ds, IsolationLevel.SERIALIZABLE, conn -> seenConsumer.set(conn.getTransactionIsolation()));
            assertEquals(Connection.TRANSACTION_SERIALIZABLE, seenConsumer.get());
        }
    }

    @Test
    void createCacheKeyCatchesLinkageErrorAndUndeclaredCheckedThrowableButPropagatesAssertionError() {
        final var log = LoggerFactory.getLogger(SpringTransactionAndJdbcUtilReviewFixesTest.class);

        // Disable Kryo availability so JdbcUtil.createCacheKey exercises the JSON key-collection and serialization catch blocks.
        try (MockedStatic<com.landawn.abacus.parser.ParserFactory> pf = mockStatic(com.landawn.abacus.parser.ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(com.landawn.abacus.parser.ParserFactory::isKryoParserAvailable).thenReturn(false);

            final List<Object> linkageArg = new java.util.AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    throw new NoSuchMethodError("optional-method-missing");
                }
            };
            assertNull(JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { linkageArg }, log));

            final List<Object> interruptedArg = new java.util.AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    return sneakyThrow(new InterruptedException("cache-key-interrupted"));
                }
            };
            assertNull(JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { interruptedArg }, log));
            assertTrue(Thread.interrupted(), "interrupt flag must be restored when createCacheKey catches sneaky InterruptedException");

            final AssertionError assertionError = new AssertionError("cache-key-assertion");
            final List<Object> errorArg = new java.util.AbstractList<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object get(final int index) {
                    throw assertionError;
                }
            };
            assertSame(assertionError,
                    assertThrows(AssertionError.class, () -> JdbcUtil.createCacheKey("t", "Dao.find", "dao1", new Object[] { errorArg }, log)));
        }
    }

    @Test
    void c3p0ValidationOrderNullColumnIndexAndEmptyCatalogConsistency() throws SQLException {
        // createC3p0DataSource validates minPoolSize before maxPoolSize.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createC3p0DataSource("jdbc:h2:mem:c3p0test", "sa", "", -1, 0));
        assertTrue(ex.getMessage().contains("minPoolSize"), () -> "Expected minPoolSize error, got: " + ex.getMessage());

        // getColumnIndex(rsmd, null) returns -1 without touching rsmd.
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        assertEquals(-1, JdbcUtil.getColumnIndex(rsmd, null));
        verify(rsmd, never()).getColumnCount();

        // TableLookup normalizes empty conn.getCatalog() to null consistently between tableExists and getColumnNames.
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet tablesRs = mock(ResultSet.class);
        final ResultSet colsRs = mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getCatalog()).thenReturn("");
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getTables(null, "PUBLIC", "orders", null)).thenReturn(tablesRs);
        when(tablesRs.next()).thenReturn(true, false);
        when(meta.getColumns(null, "PUBLIC", "orders", null)).thenReturn(colsRs);
        when(colsRs.next()).thenReturn(true, false);
        when(colsRs.getString("TABLE_NAME")).thenReturn("orders");
        when(colsRs.getString("TABLE_SCHEM")).thenReturn("PUBLIC");
        when(colsRs.getString("TABLE_CAT")).thenReturn("MY_CAT");
        when(colsRs.getString("COLUMN_NAME")).thenReturn("id");

        assertTrue(JdbcUtil.tableExists(conn, "orders"));
        assertEquals(List.of("id"), JdbcUtil.getColumnNames(conn, "orders"));

        // SpringTransactionTracker.confirmSettled & SpringTransactionOwners.ofTransaction fast paths
        assertFalse(SpringTransactionTracker.confirmSettled(-999_999L));
        try {
            assertTrue(
                    List.of(SpringTransactionTracker.class.getMethod("confirmSettled", long.class).getExceptionTypes()).contains(IllegalStateException.class));
        } catch (final NoSuchMethodException e) {
            throw new AssertionError(e);
        }
        assertNull(SpringTransactionOwners.ofTransaction(null));
    }

    // -------------------------------------------------------------------------
    // Unsupported-feature fallbacks in iterateAllResultSets & isResultSetClosed
    // -------------------------------------------------------------------------

    @Test
    void jdbcUtilUnsupportedFeatureFallbacksInIterateAllResultSetsAndIsResultSetClosed() throws SQLException {
        final List<Throwable> unsupportedFailures = List.of(new SQLFeatureNotSupportedException("not supported"), new SQLException("sqlstate-0A000", "0A000"),
                new SQLException("sqlstate-HYC00", "HYC00"), new SQLException("sqlstate-S1C00", "S1C00"), new UnsupportedOperationException("unsupported"),
                new AbstractMethodError("legacy-jdbc"));

        // 1. JdbcUtil.isResultSetClosed(ResultSet)
        assertFalse(JdbcUtil.isResultSetClosed(null));
        final ResultSet closedRs = mock(ResultSet.class);
        when(closedRs.isClosed()).thenReturn(true);
        assertTrue(JdbcUtil.isResultSetClosed(closedRs));

        for (final Throwable unsupported : unsupportedFailures) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.isClosed()).thenThrow(unsupported);
            assertFalse(JdbcUtil.isResultSetClosed(rs), () -> "Expected false fallback for " + unsupported);
        }

        final ResultSet failingRs = mock(ResultSet.class);
        final SQLException connectionLoss = new SQLException("connection-lost", "08006");
        when(failingRs.isClosed()).thenThrow(connectionLoss);
        assertSame(connectionLoss, assertThrows(SQLException.class, () -> JdbcUtil.isResultSetClosed(failingRs)));

        // 2. JdbcUtil.iterateAllResultSets getMoreResults(Statement.KEEP_CURRENT_RESULT) fallback
        for (final Throwable unsupported : unsupportedFailures) {
            final Statement stmt = mock(Statement.class);
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData md = mock(DatabaseMetaData.class);
            final ResultSet rs1 = mock(ResultSet.class);
            final ResultSet rs2 = mock(ResultSet.class);

            when(stmt.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(md);
            when(md.supportsMultipleOpenResults()).thenReturn(true);
            when(stmt.getResultSet()).thenReturn(rs1, rs2);
            when(rs1.isClosed()).thenReturn(false);
            when(rs2.isClosed()).thenReturn(false);
            when(stmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(unsupported);
            when(stmt.getMoreResults()).thenReturn(true, false);
            when(stmt.getUpdateCount()).thenReturn(-1);

            final ObjIteratorEx<ResultSet> it = JdbcUtil.iterateAllResultSets(stmt, true);
            assertTrue(it.hasNext());
            assertNotNull(it.next());
            assertTrue(it.hasNext(), () -> "Expected fallback to getMoreResults() for " + unsupported);
            assertNotNull(it.next());
            assertFalse(it.hasNext());

            // KEEP_CURRENT_RESULT is attempted once, disabled after unsupported fallback, and not retried.
            verify(stmt, times(1)).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            verify(stmt, times(2)).getMoreResults();
        }

        // Non-unsupported SQLException from getMoreResults(KEEP_CURRENT_RESULT) must propagate without falling back.
        final Statement failingStmt = mock(Statement.class);
        final Connection failingConn = mock(Connection.class);
        final DatabaseMetaData failingMd = mock(DatabaseMetaData.class);
        final ResultSet firstRs = mock(ResultSet.class);
        final SQLException driverError = new SQLException("network-failure", "08006");

        when(failingStmt.getConnection()).thenReturn(failingConn);
        when(failingConn.getMetaData()).thenReturn(failingMd);
        when(failingMd.supportsMultipleOpenResults()).thenReturn(true);
        when(failingStmt.getResultSet()).thenReturn(firstRs);
        when(firstRs.isClosed()).thenReturn(false);
        when(failingStmt.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(driverError);

        final ObjIteratorEx<ResultSet> failingIt = JdbcUtil.iterateAllResultSets(failingStmt, true);
        assertTrue(failingIt.hasNext());
        assertNotNull(failingIt.next());
        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, failingIt::hasNext);
        assertSame(driverError, thrown.getCause());
        verify(failingStmt, never()).getMoreResults();
    }

    // -------------------------------------------------------------------------
    // TransactionContext appender-Error resilience (exitScope, leaked scopes, commit/rollback/actions)
    // -------------------------------------------------------------------------

    @Test
    void transactionContextExitScopeAndLeakedScopeAppenderErrorsPreserveStateAndPrimaryFailures() throws SQLException {
        // 1a. exitScope "Left nested transaction scope" on normal nested commit() -> marks scope committed, keeps ACTIVE.
        final Connection conn1 = mockTransactionConnection();
        final DataSource ds1 = mockDataSource(conn1);
        final SqlTransaction outer1 = JdbcUtil.beginTransaction(ds1, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner1 = JdbcUtil.beginTransaction(ds1, IsolationLevel.READ_COMMITTED);
        final AssertionError leftErr1 = new AssertionError("left-nested-normal");
        final AtomicInteger errors1 = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1, () -> leftErr1,
                () -> assertSame(leftErr1, assertThrows(AssertionError.class, inner1::commit)));
        assertEquals(1, errors1.get());
        assertTrue(inner1.isCompleted());
        assertTrue(inner1.isCommitted(), "nested scope must be marked committed even if debug exit log throws Error");
        assertEquals(SqlTransaction.Status.ACTIVE, outer1.status());
        assertEquals(1, outer1.context().depth());
        assertDoesNotThrow(inner1::close);
        outer1.commit();
        assertEquals(SqlTransaction.Status.COMMITTED, outer1.status());
        verify(conn1).commit();
        verify(conn1).close();

        // 1b. exitScope "Left nested transaction scope" on participating nested commit() after Spring tx completed ->
        // springCommitFailure() is NOT skipped and stays primary with debug log Error suppressed.
        final JdbcDataSource h2Ds = newH2DataSource();
        try (Connection keeper = h2Ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(h2Ds);
            final AtomicReference<SqlTransaction> pOuter = new AtomicReference<>();
            final AtomicReference<SqlTransaction> pInner = new AtomicReference<>();

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                pOuter.set(JdbcUtil.beginTransaction(h2Ds));
                pInner.set(JdbcUtil.beginTransaction(h2Ds));
            });

            final AssertionError leftSpringErr = new AssertionError("left-nested-spring");
            final AtomicInteger errorsSpring = new AtomicInteger();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errorsSpring, () -> leftSpringErr, () -> {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, pInner.get()::commit);
                assertTrue(List.of(thrown.getSuppressed()).contains(leftSpringErr));
            });
            assertEquals(1, errorsSpring.get());
            assertTrue(pInner.get().isCompleted());
            assertFalse(pInner.get().isCommitted());
            assertThrows(IllegalStateException.class, pOuter.get()::close);
            assertNull(TransactionContext.getTransaction(h2Ds, SqlTransaction.CreatedBy.JDBC_UTIL));
        }

        // 1c. exitScope "Left nested transaction scope" on leaked nested commit() -> leakedScopeException() stays primary.
        final Connection conn1c = mockTransactionConnection();
        final DataSource ds1c = mockDataSource(conn1c);
        final SqlTransaction outer1c = JdbcUtil.beginTransaction(ds1c);
        final SqlTransaction middle1c = JdbcUtil.beginTransaction(ds1c);
        final SqlTransaction leaked1c = JdbcUtil.beginTransaction(ds1c);
        final AtomicInteger errors1c = new AtomicInteger();
        final AssertionError leftErr1cA = new AssertionError("left-nested-leaked-a");
        final AssertionError leftErr1cB = new AssertionError("left-nested-leaked-b");

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1c, () -> errors1c.get() == 1 ? leftErr1cA : leftErr1cB, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, middle1c::commit);
            assertFalse(thrown instanceof RollbackOnlyException);
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1cA));
            assertTrue(List.of(leftErr1cA.getSuppressed()).contains(leftErr1cB));
        });
        assertEquals(2, errors1c.get());
        assertTrue(leaked1c.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer1c.status());
        assertEquals(1, outer1c.context().depth());
        outer1c.close();

        // 1d. exitScope "Left nested transaction scope" on leaked nested commit() with semantic leakExitFailure ->
        // leakExitFailure stays primary with leakedScopeException() and debug log Errors suppressed.
        final Connection conn1d = mockTransactionConnection();
        final DataSource ds1d = mockDataSource(conn1d);
        final SqlTransaction outer1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.READ_COMMITTED);
        final SqlTransaction middle1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.READ_COMMITTED);
        final SqlTransaction leaked1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.SERIALIZABLE);
        final RuntimeException isoRt = new RuntimeException("iso-restore-runtime");
        doThrow(isoRt).when(conn1d).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AtomicInteger errors1d = new AtomicInteger();
        final AssertionError leftErr1dA = new AssertionError("left-nested-iso-a");
        final AssertionError leftErr1dB = new AssertionError("left-nested-iso-b");

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1d, () -> errors1d.get() == 1 ? leftErr1dA : leftErr1dB, () -> {
            final RuntimeException thrown = assertThrows(RuntimeException.class, middle1d::commit);
            assertSame(isoRt, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1dA));
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1dB));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertTrue(leaked1d.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer1d.status());
        doNothing().when(conn1d).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outer1d.close();

        // 2a. exitScope "Failed to restore isolation level" on unforced exit (nested commit) -> UncheckedSQLException primary, scope stays open.
        final Connection conn2a = mockTransactionConnection();
        final DataSource ds2a = mockDataSource(conn2a);
        final SqlTransaction outer2a = JdbcUtil.beginTransaction(ds2a, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner2a = JdbcUtil.beginTransaction(ds2a, IsolationLevel.SERIALIZABLE);
        final SQLException restoreSql2a = new SQLException("restore-iso-unforced");
        doThrow(restoreSql2a).when(conn2a).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2a = new AssertionError("iso-warn-unforced");
        final AtomicInteger errors2a = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2a, () -> isoWarnErr2a, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, inner2a::commit);
            assertSame(restoreSql2a, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(isoWarnErr2a));
        });
        assertEquals(1, errors2a.get());
        assertFalse(inner2a.isCompleted(), "unforced exit isolation failure must leave scope open for retry");
        assertEquals(2, outer2a.context().depth());
        inner2a.close();
        outer2a.close();

        // 2b. exitScope "Failed to restore isolation level" on forced exit (nested rollback & leaked outermost commit).
        final Connection conn2b = mockTransactionConnection();
        final DataSource ds2b = mockDataSource(conn2b);
        final SqlTransaction outer2b = JdbcUtil.beginTransaction(ds2b, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner2b = JdbcUtil.beginTransaction(ds2b, IsolationLevel.SERIALIZABLE);
        final AtomicBoolean rbRan2b = new AtomicBoolean();
        outer2b.context().addRollbackAction(() -> rbRan2b.set(true));
        doThrow(new SQLException("restore-iso-forced")).when(conn2b).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2b = new AssertionError("iso-warn-forced");
        final AtomicInteger errors2b = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2b, () -> isoWarnErr2b,
                () -> assertSame(isoWarnErr2b, assertThrows(AssertionError.class, inner2b::rollback)));
        assertEquals(1, errors2b.get());
        assertTrue(inner2b.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer2b.status());
        assertEquals(1, outer2b.context().depth());
        assertTrue(rbRan2b.get());
        outer2b.close();

        final Connection conn2c = mockTransactionConnection();
        final DataSource ds2c = mockDataSource(conn2c);
        final SqlTransaction outer2c = JdbcUtil.beginTransaction(ds2c, IsolationLevel.READ_COMMITTED);
        final SqlTransaction leaked2c = JdbcUtil.beginTransaction(ds2c, IsolationLevel.SERIALIZABLE);
        doThrow(new SQLException("restore-iso-leaked")).when(conn2c).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2c = new AssertionError("iso-warn-leaked");
        final AtomicInteger errors2c = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2c, () -> isoWarnErr2c, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer2c::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoWarnErr2c), "forced-exit isolation log Error must not demote RollbackOnlyException");
        });
        assertTrue(leaked2c.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer2c.status());
        verify(conn2c).rollback();
        verify(conn2c).close();

        // 3a. exitLeakedScopesAbove "was never completed" on outermost commit() -> RollbackOnlyException stays primary.
        final Connection conn3a = mockTransactionConnection();
        final DataSource ds3a = mockDataSource(conn3a);
        final SqlTransaction outer3a = JdbcUtil.beginTransaction(ds3a);
        final SqlTransaction leaked3a = JdbcUtil.beginTransaction(ds3a);
        final AssertionError leakWarn3a = new AssertionError("leak-warn-commit-ok");
        final AtomicInteger errors3a = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3a, () -> leakWarn3a, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer3a::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3a));
        });
        assertEquals(1, errors3a.get());
        assertTrue(leaked3a.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer3a.status());
        verify(conn3a).rollback();
        verify(conn3a).close();

        // 3b. exitLeakedScopesAbove "was never completed" on outermost commit() when rollback fails -> UncheckedSQLException stays primary.
        final Connection conn3b = mockTransactionConnection();
        final DataSource ds3b = mockDataSource(conn3b);
        final SQLException rbBoom3b = new SQLException("rb-boom-3b");
        doThrow(rbBoom3b).when(conn3b).rollback();
        final SqlTransaction outer3b = JdbcUtil.beginTransaction(ds3b);
        JdbcUtil.beginTransaction(ds3b); // leaked
        final AssertionError leakWarn3b = new AssertionError("leak-warn-commit-fail");
        final AtomicInteger errors3b = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3b, () -> leakWarn3b, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outer3b::commit);
            assertSame(rbBoom3b, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3b));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer3b.status());
        verify(conn3b).close();

        // 3c. exitLeakedScopesAbove "was never completed" on outermost rollback() when rollback fails -> UncheckedSQLException stays primary.
        final Connection conn3c = mockTransactionConnection();
        final DataSource ds3c = mockDataSource(conn3c);
        final SQLException rbBoom3c = new SQLException("rb-boom-3c");
        doThrow(rbBoom3c).when(conn3c).rollback();
        final SqlTransaction outer3c = JdbcUtil.beginTransaction(ds3c);
        JdbcUtil.beginTransaction(ds3c); // leaked
        final AssertionError leakWarn3c = new AssertionError("leak-warn-rb-fail");
        final AtomicInteger errors3c = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3c, () -> leakWarn3c, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outer3c::rollback);
            assertSame(rbBoom3c, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3c));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer3c.status());
        verify(conn3c).close();

        // 3d. exitLeakedScopesAbove "was never completed" on outermost rollback() when rollback succeeds -> rollback & close run, log Error propagates.
        final Connection conn3d = mockTransactionConnection();
        final DataSource ds3d = mockDataSource(conn3d);
        final SqlTransaction outer3d = JdbcUtil.beginTransaction(ds3d);
        JdbcUtil.beginTransaction(ds3d); // leaked
        final AssertionError leakWarn3d = new AssertionError("leak-warn-rb-ok");
        final AtomicInteger errors3d = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3d, () -> leakWarn3d,
                () -> assertSame(leakWarn3d, assertThrows(AssertionError.class, outer3d::rollback)));
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer3d.status());
        verify(conn3d).rollback();
        verify(conn3d).close();
    }

    @Test
    void transactionContextCommitRollbackAndActionAppenderErrorsPreservePrimaryFailures() throws SQLException {
        // 1. commit on MARKED_ROLLBACK ("will be rolled back because it is marked for rollback only")
        final Connection connMrOk = mockTransactionConnection();
        final DataSource dsMrOk = mockDataSource(connMrOk);
        final SqlTransaction outerMrOk = JdbcUtil.beginTransaction(dsMrOk);
        final SqlTransaction innerMrOk = JdbcUtil.beginTransaction(dsMrOk);
        innerMrOk.rollback();
        final AssertionError mrLogErrOk = new AssertionError("marked-rollback-log-ok");
        final AtomicInteger mrErrorsOk = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "will be rolled back because it is marked for rollback only", mrErrorsOk, () -> mrLogErrOk, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerMrOk::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(mrLogErrOk));
        });
        assertEquals(1, mrErrorsOk.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerMrOk.status());
        verify(connMrOk).rollback();
        verify(connMrOk).close();

        final Connection connMrFail = mockTransactionConnection();
        final DataSource dsMrFail = mockDataSource(connMrFail);
        final SQLException mrRbSql = new SQLException("marked-rb-sql-fail");
        doThrow(mrRbSql).when(connMrFail).rollback();
        final SqlTransaction outerMrFail = JdbcUtil.beginTransaction(dsMrFail);
        final SqlTransaction innerMrFail = JdbcUtil.beginTransaction(dsMrFail);
        innerMrFail.rollback();
        final AssertionError mrLogErrFail = new AssertionError("marked-rollback-log-fail");
        final AtomicInteger mrErrorsFail = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "will be rolled back because it is marked for rollback only", mrErrorsFail, () -> mrLogErrFail, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outerMrFail::commit);
            assertSame(mrRbSql, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(mrLogErrFail));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outerMrFail.status());
        verify(connMrFail).close();

        // 2. Happy-path commit ("has been committed successfully") — alone & alongside commit action Error.
        final Connection connCommitOk = mockTransactionConnection();
        final DataSource dsCommitOk = mockDataSource(connCommitOk);
        final SqlTransaction txCommitOk = JdbcUtil.beginTransaction(dsCommitOk);
        final AtomicBoolean commitActionRan = new AtomicBoolean();
        txCommitOk.context().addCommitAction("k1", () -> commitActionRan.set(true));
        final AssertionError commitLogErr = new AssertionError("commit-success-log-err");
        final AtomicInteger commitLogErrors = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", commitLogErrors, () -> commitLogErr,
                () -> assertSame(commitLogErr, assertThrows(AssertionError.class, txCommitOk::commit)));
        assertEquals(1, commitLogErrors.get());
        assertTrue(commitActionRan.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitOk.status());
        verify(connCommitOk).commit();
        verify(connCommitOk).close();

        final Connection connCommitActionErr = mockTransactionConnection();
        final DataSource dsCommitActionErr = mockDataSource(connCommitActionErr);
        final SqlTransaction txCommitActionErr = JdbcUtil.beginTransaction(dsCommitActionErr);
        final AssertionError commitActionError = new AssertionError("commit-action-err");
        final AssertionError commitLogErr2 = new AssertionError("commit-success-log-err-2");
        txCommitActionErr.context().addCommitAction("k2", () -> {
            throw commitActionError;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", new AtomicInteger(), () -> commitLogErr2, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txCommitActionErr::commit);
            assertSame(commitActionError, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(commitLogErr2));
        });
        verify(connCommitActionErr).close();

        // 3. runCommitActions warning log Error -> unlogged non-Error action failure attached as suppressed, remaining actions still run.
        final Connection connRunCommit = mockTransactionConnection();
        final DataSource dsRunCommit = mockDataSource(connRunCommit);
        final SqlTransaction txRunCommit = JdbcUtil.beginTransaction(dsRunCommit);
        final RuntimeException commitActionEx = new RuntimeException("commit-action-runtime");
        final AtomicInteger commitActionsCompleted = new AtomicInteger();
        txRunCommit.context().addCommitAction("first", () -> {
            throw commitActionEx;
        });
        txRunCommit.context().addCommitAction("second", commitActionsCompleted::incrementAndGet);
        final AssertionError commitWarnErr = new AssertionError("commit-action-warn-err");
        final AtomicInteger commitWarnCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", commitWarnCount, () -> commitWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txRunCommit::commit);
            assertSame(commitWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(commitActionEx),
                    "unlogged non-Error commit action failure must be suppressed on appender Error");
        });
        assertEquals(1, commitWarnCount.get());
        assertEquals(1, commitActionsCompleted.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txRunCommit.status());
        verify(connRunCommit).close();

        // 4. runRollbackActions warning log Error -> unlogged non-Error action failure attached as suppressed, remaining actions still run.
        final Connection connRunRb = mockTransactionConnection();
        final DataSource dsRunRb = mockDataSource(connRunRb);
        final SqlTransaction txRunRb = JdbcUtil.beginTransaction(dsRunRb);
        final RuntimeException rbActionEx = new RuntimeException("rb-action-runtime");
        final AtomicInteger rbActionsCompleted = new AtomicInteger();
        txRunRb.context().addRollbackAction(rbActionsCompleted::incrementAndGet);
        txRunRb.context().addRollbackAction(() -> {
            throw rbActionEx;
        });
        final AssertionError rbWarnErr = new AssertionError("rb-action-warn-err");
        final AtomicInteger rbWarnCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", rbWarnCount, () -> rbWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txRunRb::rollback);
            assertSame(rbWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(rbActionEx), "unlogged non-Error rollback action failure must be suppressed on appender Error");
        });
        assertEquals(1, rbWarnCount.get());
        assertEquals(1, rbActionsCompleted.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRunRb.status());
        verify(connRunRb).rollback();
        verify(connRunRb).close();

        // 5. Nested rollback ("Marked nested transaction") — without and with rollback action Error.
        final Connection connNestedRb1 = mockTransactionConnection();
        final DataSource dsNestedRb1 = mockDataSource(connNestedRb1);
        final SqlTransaction outerNestedRb1 = JdbcUtil.beginTransaction(dsNestedRb1);
        final SqlTransaction innerNestedRb1 = JdbcUtil.beginTransaction(dsNestedRb1);
        final AtomicBoolean nestedRbActionRan = new AtomicBoolean();
        outerNestedRb1.context().addRollbackAction(() -> nestedRbActionRan.set(true));
        final AssertionError nestedRbLogErr1 = new AssertionError("nested-rb-log-err-1");
        final AtomicInteger nestedRbLogCount1 = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Marked nested transaction", nestedRbLogCount1, () -> nestedRbLogErr1,
                () -> assertSame(nestedRbLogErr1, assertThrows(AssertionError.class, innerNestedRb1::rollback)));
        assertEquals(1, nestedRbLogCount1.get());
        assertTrue(innerNestedRb1.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerNestedRb1.status());
        assertEquals(1, outerNestedRb1.context().depth());
        assertTrue(nestedRbActionRan.get());
        outerNestedRb1.close();

        final Connection connNestedRb2 = mockTransactionConnection();
        final DataSource dsNestedRb2 = mockDataSource(connNestedRb2);
        final SqlTransaction outerNestedRb2 = JdbcUtil.beginTransaction(dsNestedRb2);
        final SqlTransaction innerNestedRb2 = JdbcUtil.beginTransaction(dsNestedRb2);
        final AssertionError nestedRbActionErr = new AssertionError("nested-rb-action-err");
        final AssertionError nestedRbLogErr2 = new AssertionError("nested-rb-log-err-2");
        outerNestedRb2.context().addRollbackAction(() -> {
            throw nestedRbActionErr;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Marked nested transaction", new AtomicInteger(), () -> nestedRbLogErr2, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, innerNestedRb2::rollback);
            assertSame(nestedRbActionErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(nestedRbLogErr2));
        });
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerNestedRb2.status());
        outerNestedRb2.close();

        // 6. Participating commit ("Discarded" in discardLocalRollbackActions & "Completed transaction") +
        // participating executeRollback ("Marking..." & "Failed to mark").
        final JdbcDataSource h2Ds = newH2DataSource();
        try (Connection keeper = h2Ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(h2Ds);
            manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate template = new TransactionTemplate(manager);

            // 6a. Participating commit: both discardLocalRollbackActions warning and "Completed transaction" info throw Error.
            template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                participating.context().addRollbackAction(() -> {
                });
                final AssertionError discardErr = new AssertionError("discard-local-rb-err");
                final AssertionError completedErr = new AssertionError("completed-participating-err");
                final AtomicInteger pCommitCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "transaction(id=", pCommitCount, () -> pCommitCount.get() == 1 ? discardErr : completedErr,
                        () -> {
                            final AssertionError thrown = assertThrows(AssertionError.class, participating::commit);
                            assertSame(discardErr, thrown);
                            assertTrue(List.of(thrown.getSuppressed()).contains(completedErr));
                        });
                assertEquals(2, pCommitCount.get());
                assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
                assertEquals(0, participating.context().depth());
                assertEquals(0, participating.context().rollbackActionCount());
                assertNull(TransactionContext.getTransaction(h2Ds, SqlTransaction.CreatedBy.JDBC_UTIL));
            });

            // 6b. Participating commit: only "Completed transaction" throws Error.
            template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                final AssertionError completedOnlyErr = new AssertionError("completed-only-err");
                final AtomicInteger pCommitOnlyCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Completed transaction", pCommitOnlyCount, () -> completedOnlyErr,
                        () -> assertSame(completedOnlyErr, assertThrows(AssertionError.class, participating::commit)));
                assertEquals(1, pCommitOnlyCount.get());
                assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
                assertEquals(0, participating.context().depth());
            });

            // 6c. Participating executeRollback ("Marking...") when mark succeeds: Spring tx still marked rollback-only, rollback action still runs.
            final AtomicBoolean pRbActionRan = new AtomicBoolean();
            assertThrows(UnexpectedRollbackException.class, () -> template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                participating.context().addRollbackAction(() -> pRbActionRan.set(true));
                final AssertionError markingErr = new AssertionError("marking-spring-rb-err");
                final AtomicInteger markingCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", markingCount, () -> markingErr,
                        () -> assertSame(markingErr, assertThrows(AssertionError.class, participating::rollback)));
                assertEquals(1, markingCount.get());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, participating.status());
                assertTrue(status.isRollbackOnly());
                assertTrue(pRbActionRan.get());
            }));

            // 6d. Participating executeRollback ("Marking..." & "Failed to mark") when mark fails after Spring tx completed.
            final AtomicReference<SqlTransaction> lateParticipating = new AtomicReference<>();
            template.executeWithoutResult(status -> lateParticipating.set(JdbcUtil.beginTransaction(h2Ds)));

            final AssertionError markLogErr = new AssertionError("marking-log-err");
            final AssertionError failMarkLogErr = new AssertionError("failed-to-mark-log-err");
            final AtomicInteger markFailCount = new AtomicInteger();

            withLoggerThrowingErrorOn(SqlTransaction.class, "the Spring-managed transaction rollback-only", markFailCount,
                    () -> markFailCount.get() == 1 ? markLogErr : failMarkLogErr, () -> {
                        final IllegalStateException thrown = assertThrows(IllegalStateException.class, lateParticipating.get()::rollback);
                        assertTrue(List.of(thrown.getSuppressed()).contains(markLogErr));
                        assertTrue(List.of(thrown.getSuppressed()).contains(failMarkLogErr));
                    });
            assertEquals(2, markFailCount.get());
            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, lateParticipating.get().status());
            assertNull(TransactionContext.getTransaction(h2Ds, SqlTransaction.CreatedBy.JDBC_UTIL));
        }
    }

    @Test
    void failedIsolationChangeKeepsRestoreActionAndLoggingFailures() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final DataSource ds = mockDataSource(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SQLException change = new SQLException("change");
        final SQLException restore = new SQLException("restore");
        final IllegalStateException action = new IllegalStateException("action");
        final AssertionError log = new AssertionError("rollback action log");
        doThrow(change).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outer.context().addRollbackAction(() -> {
            throw action;
        });
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", new AtomicInteger(), () -> log, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
            assertSame(change, failure.getCause());
            assertEquals(List.of(restore, action, log), List.of(failure.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        outer.rollback();
        verify(conn).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "was never completed", "Failed to run a rollback action" })
    void failedNestedCommitRetainsLeakAndRollbackActionDiagnostics(final String failingWarning) throws SQLException {
        final Connection conn = mockTransactionConnection();
        final DataSource ds = mockDataSource(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final SQLException restore = new SQLException("restore");
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final IllegalStateException undo = new IllegalStateException("undo");
        nested.context().addRollbackAction(() -> {
            throw undo;
        });
        final AssertionError log = new AssertionError(failingWarning);
        withLoggerThrowingErrorOn(SqlTransaction.class, failingWarning, new AtomicInteger(), () -> log, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, nested::commit);
            assertSame(restore, failure.getCause());
            assertTrue(List.of(failure.getSuppressed()).contains(undo));
            assertTrue(List.of(failure.getSuppressed()).contains(log));
        });
        assertTrue(leaked.isExitedByEnclosingScope());
        assertFalse(nested.isCompleted());
        nested.rollback();
        outer.rollback();
        verify(conn).close();
    }

    @Test
    void rollbackWithLeakedScopeReportsDiagnosticFailuresInOrder() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final DataSource ds = mockDataSource(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
        final AssertionError leakLog = new AssertionError("leak");
        final AssertionError rollbackLog = new AssertionError("rollback");
        final AtomicInteger errors = new AtomicInteger();
        // Match both "A nested scope of transaction(id=...)" and "Transaction(id=...)".
        withLoggerThrowingErrorOn(SqlTransaction.class, "ransaction(id=", errors, () -> errors.get() == 1 ? leakLog : rollbackLog,
                () -> assertSame(leakLog, assertThrows(AssertionError.class, outer::rollback)));
        assertEquals(2, errors.get());
        assertEquals(List.of(rollbackLog), List.of(leakLog.getSuppressed()));
        assertTrue(leaked.isExitedByEnclosingScope());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void realCleanupFailureKeepsEarlierAndResetDiagnosticsInOrder() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final SQLException reset = new SQLException("auto-commit");
        final IllegalStateException cleanup = new IllegalStateException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(cleanup).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError committed = new AssertionError("commit log");
        final AssertionError warning = new AssertionError("reset log");
        final AtomicInteger count = new AtomicInteger();
        withLoggerThrowingErrorOn(SqlTransaction.class, "", count, () -> count.get() == 1 ? committed : warning,
                () -> assertSame(cleanup, assertThrows(IllegalStateException.class, tx::commit)));
        assertEquals(List.of(committed), List.of(cleanup.getSuppressed()));
        assertEquals(List.of(warning), List.of(committed.getSuppressed()));
        assertEquals(List.of(reset), List.of(warning.getSuppressed()));
        assertEquals(SqlTransaction.Status.COMMITTED, tx.status());
        verify(conn).close();
    }

    @Test
    void failedCommitKeepsTheLoggingFailureAndOriginalCacheInvalidationFailure() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final SQLException commit = new SQLException("commit");
        final RuntimeException invalidation = new IllegalStateException("cache invalidation");
        final AssertionError diagnostic = new AssertionError("commit action log");
        doThrow(commit).when(conn).commit();
        tx.context().addCommitAction("cache", () -> {
            throw invalidation;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx::commit);
            assertSame(commit, thrown.getCause());
            assertEquals(List.of(diagnostic), List.of(thrown.getSuppressed()));
            assertEquals(List.of(invalidation), List.of(diagnostic.getSuppressed()));
        });
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedRollbackKeepsBothTheFailedUndoAndItsDiagnostic() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final SQLException rollback = new SQLException("rollback");
        final RuntimeException undo = new IllegalStateException("undo");
        final AssertionError diagnostic = new AssertionError("rollback action log");
        doThrow(rollback).when(conn).rollback();
        tx.context().addRollbackAction(() -> {
            throw undo;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx::rollbackIfNotCommitted);
            assertSame(rollback, thrown.getCause());
            assertEquals(List.of(undo, diagnostic), List.of(thrown.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        verify(conn).close();
    }

    @Test
    void postCommitActionErrorRetainsTheDiagnosticFromConnectionReset() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final AssertionError action = new AssertionError("commit action");
        final AssertionError diagnostic = new AssertionError("auto-commit log");
        final SQLException reset = new SQLException("reset");
        doThrow(reset).when(conn).setAutoCommit(true);
        tx.context().addCommitAction(null, () -> {
            throw action;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(action, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(List.of(diagnostic), List.of(action.getSuppressed()));
        assertEquals(List.of(reset), List.of(diagnostic.getSuppressed()));
        assertEquals(SqlTransaction.Status.COMMITTED, tx.status());
        verify(conn).close();
    }

    @Test
    void reusedActionAndResetLoggingErrorDoesNotSuppressItselfThroughCleanup() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final AssertionError shared = new AssertionError("action and logger");
        final SQLException reset = new SQLException("auto-commit");
        final IllegalStateException cleanup = new IllegalStateException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(cleanup).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        tx.context().addCommitAction(null, () -> {
            throw shared;
        });
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> shared,
                () -> assertSame(shared, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(List.of(reset, cleanup), List.of(shared.getSuppressed()));
        assertEquals(0, cleanup.getSuppressed().length);
        verify(conn).close();
    }

    @Test
    void laterResetWarningCannotAttachThePrimaryToAnEarlierDiagnostic() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final AssertionError primary = new AssertionError("action and isolation logger");
        final AssertionError earlier = new AssertionError("auto-commit logger");
        final SQLException reset = new SQLException("auto-commit");
        final SQLException isolation = new SQLException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(isolation).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        tx.context().addCommitAction(null, () -> {
            throw primary;
        });
        final AtomicInteger count = new AtomicInteger();
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset", count, () -> count.get() == 1 ? earlier : primary,
                () -> assertSame(primary, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(2, count.get());
        assertEquals(List.of(isolation, earlier), List.of(primary.getSuppressed()));
        assertEquals(List.of(reset), List.of(earlier.getSuppressed()));
        verify(conn).close();
    }

    @Test
    void lookupWarningCannotStrandAnAlreadyLocatedStatement() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final SQLException lookup = new SQLException("connection lookup");
        final AssertionError diagnostic = new AssertionError("lookup logger");
        final LinkageError close = new LinkageError("statement close");
        when(rows.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenThrow(lookup);
        doThrow(close).when(stmt).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to get Statement", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> JdbcUtil.closeQuietly(rows, true, true))));

        verify(rows).close();
        verify(stmt).close();
        assertEquals(List.of(lookup, close), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void resultSetCloseWarningDoesNotPreventLaterCloses() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final SQLException failure = new SQLException("cursor close");
        final AssertionError diagnostic = new AssertionError("cursor logger");
        doThrow(failure).when(rows).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close ResultSet", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> JdbcUtil.closeQuietly(rows, stmt, conn))));

        verify(stmt).close();
        verify(conn).close();
        assertEquals(List.of(failure), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void statementCloseWarningCannotHideAnEarlierDriverError() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final LinkageError first = new LinkageError("cursor close");
        final SQLException second = new SQLException("statement close");
        final AssertionError diagnostic = new AssertionError("statement logger");
        doThrow(first).when(rows).close();
        doThrow(second).when(stmt).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close Statement", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(first, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(rows, stmt, conn))));

        verify(conn).close();
        assertEquals(List.of(diagnostic), List.of(first.getSuppressed()));
        assertEquals(List.of(second), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void closeWarningRetainsTheDriverFailureAndTheRollbackReason() throws SQLException {
        JdbcUtil.runIgnoringSpringTransaction(() -> {
            for (final boolean leaked : List.of(false, true)) {
                final Connection conn = mockTransactionConnection();
                final DataSource ds = mockDataSource(conn);
                final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
                final SqlTransaction nested = JdbcUtil.beginTransaction(ds);
                if (!leaked) {
                    nested.rollback();
                }
                final SQLException close = new SQLException("close");
                final AssertionError diagnostic = new AssertionError("close logger");
                doThrow(close).when(conn).close();
                withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close Connection", new AtomicInteger(), () -> diagnostic, () -> {
                    final RollbackOnlyException outcome = assertThrows(RollbackOnlyException.class, outer::commit);
                    assertEquals(List.of(diagnostic), List.of(outcome.getSuppressed()));
                    assertEquals(List.of(close), List.of(diagnostic.getSuppressed()));
                });
                assertEquals(leaked, nested.isExitedByEnclosingScope());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
                verify(conn).rollback();
                verify(conn).close();
            }
        });
    }

    @Test
    void failedRollbackPreservesAbortWarningAndClosesEvenWhenLoggerFails() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final SQLException rollback = new SQLException("rollback");
        final SQLException abort = new SQLException("abort");
        final AssertionError diagnostic = new AssertionError("abort logger");
        doThrow(rollback).when(conn).rollback();
        doThrow(abort).when(conn).abort(any());
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException primary = assertThrows(UncheckedSQLException.class, tx::rollback);
            assertSame(rollback, primary.getCause());
            assertEquals(List.of(diagnostic), List.of(primary.getSuppressed()));
            assertEquals(List.of(abort), List.of(diagnostic.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        verify(conn).close();
    }

    @Test
    void realCloseFailureTakesPrecedenceOverTheAbortDiagnostic() throws SQLException {
        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Connection conn = mockTransactionConnection();
            final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
            final SQLException rollback = new SQLException("rollback");
            final AbstractMethodError abort = new AbstractMethodError("old driver");
            final AssertionError diagnostic = new AssertionError("abort logger");
            final AssertionError close = new AssertionError("close");
            doThrow(rollback).when(conn).rollback();
            doThrow(abort).when(conn).abort(any());
            doThrow(close).when(conn).close();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagnostic, () -> {
                final UncheckedSQLException primary = assertThrows(UncheckedSQLException.class, tx::rollback);
                assertSame(rollback, primary.getCause());
                assertEquals(List.of(close), List.of(primary.getSuppressed()));
                assertEquals(List.of(diagnostic), List.of(close.getSuppressed()));
                assertEquals(List.of(abort), List.of(diagnostic.getSuppressed()));
            });
        });
    }

    @Test
    void leakedScopeIsolationRestoreFailureRetainsTheLeakDiagnosticAfterRollback() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final DataSource ds = mockDataSource(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final IllegalStateException restore = new IllegalStateException("restore");
        final AssertionError diagnostic = new AssertionError("leaked scope log");
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(restore, assertThrows(IllegalStateException.class, outer::rollbackIfNotCommitted)));
        assertEquals(List.of(diagnostic), List.of(restore.getSuppressed()));
        assertTrue(inner.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedCommitPreservesRollbackDiagnosticsAndPendingActionFailures() throws SQLException {
        final Connection conn = mockTransactionConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(mockDataSource(conn));
        final SQLException commit = new SQLException("commit");
        doThrow(commit).when(conn).commit();
        final AssertionError action = new AssertionError("commit action");
        tx.context().addCommitAction("cache", () -> {
            throw action;
        });
        final AssertionError rollbackLog = new AssertionError("rollback log");
        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", new AtomicInteger(), () -> rollbackLog, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, tx::commit);
            assertSame(commit, failure.getCause());
            assertEquals(List.of(rollbackLog, action), List.of(failure.getSuppressed()));
        });
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedResetWarningsPreserveTheCommitOutcomeAndBothSqlExceptions() throws SQLException {
        for (final boolean leaked : List.of(false, true)) {
            final Connection conn = mockTransactionConnection();
            final DataSource ds = mockDataSource(conn);
            final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
            final SqlTransaction inner = JdbcUtil.beginTransaction(ds);
            if (!leaked) {
                inner.rollback();
            }

            final SQLException autoCommit = new SQLException("auto-commit");
            final SQLException isolation = new SQLException("isolation");
            doThrow(autoCommit).when(conn).setAutoCommit(true);
            doThrow(isolation).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            final AssertionError first = new AssertionError("auto-commit log");
            final AssertionError second = new AssertionError("isolation log");
            final AtomicInteger count = new AtomicInteger();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset", count, () -> count.get() == 1 ? first : second, () -> {
                final RollbackOnlyException primary = assertThrows(RollbackOnlyException.class, outer::commit);
                assertEquals(List.of(first), List.of(primary.getSuppressed()));
                assertEquals(List.of(autoCommit, second), List.of(first.getSuppressed()));
                assertEquals(List.of(isolation), List.of(second.getSuppressed()));
            });
            assertEquals(2, count.get());
            assertEquals(leaked, inner.isExitedByEnclosingScope());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
            verify(conn).rollback();
            verify(conn).close();
        }
    }

    @Test
    void transactionContextExecuteRollbackActionAndCleanupAppenderErrorsKeepSemanticFailuresPrimary() throws SQLException {
        // (a) Appender Error inside executeRollback() during commit() on MARKED_ROLLBACK and leaked outermost scope ->
        // RollbackOnlyException stays primary with appender Error(s) suppressed in chronological order.
        final Connection connMrRbLog = mockTransactionConnection();
        final DataSource dsMrRbLog = mockDataSource(connMrRbLog);
        final SqlTransaction outerMrRbLog = JdbcUtil.beginTransaction(dsMrRbLog);
        final SqlTransaction innerMrRbLog = JdbcUtil.beginTransaction(dsMrRbLog);
        innerMrRbLog.rollback();
        final AssertionError mrWarnErr = new AssertionError("marked-rb-warn-err");
        final AssertionError rbSuccessErr = new AssertionError("rb-success-log-err");
        final AtomicInteger mrRbLogCount = new AtomicInteger();

        // Matches both "will be rolled back because it is marked for rollback only" and "has been rolled back successfully".
        withLoggerThrowingErrorOn(SqlTransaction.class, "rolled back", mrRbLogCount, () -> mrRbLogCount.get() == 1 ? mrWarnErr : rbSuccessErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerMrRbLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(mrWarnErr), "RollbackOnlyException must stay primary over appender Errors");
            assertTrue(List.of(mrWarnErr.getSuppressed()).contains(rbSuccessErr),
                    "executeRollback() logFailure must follow earlier commit() logFailure chronologically");
        });
        assertEquals(2, mrRbLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerMrRbLog.status());
        verify(connMrRbLog).rollback();
        verify(connMrRbLog).close();

        final Connection connLeakRbLog = mockTransactionConnection();
        final DataSource dsLeakRbLog = mockDataSource(connLeakRbLog);
        final SqlTransaction outerLeakRbLog = JdbcUtil.beginTransaction(dsLeakRbLog);
        final SqlTransaction leakedLeakRbLog = JdbcUtil.beginTransaction(dsLeakRbLog);
        final AssertionError leakRbSuccessErr = new AssertionError("leaked-rb-success-log-err");
        final AtomicInteger leakRbLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", leakRbLogCount, () -> leakRbSuccessErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerLeakRbLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakRbSuccessErr),
                    "appender Error inside executeRollback() on leaked outermost commit() must not demote RollbackOnlyException");
        });
        assertEquals(1, leakRbLogCount.get());
        assertTrue(leakedLeakRbLog.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerLeakRbLog.status());
        verify(connLeakRbLog).rollback();
        verify(connLeakRbLog).close();

        final JdbcDataSource springMrDs = newH2DataSource();
        try (Connection keeper = springMrDs.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(springMrDs);
            final TransactionTemplate template = new TransactionTemplate(manager);

            assertThrows(UnexpectedRollbackException.class, () -> template.executeWithoutResult(status -> {
                final SqlTransaction outer = JdbcUtil.beginTransaction(springMrDs);
                final SqlTransaction inner = JdbcUtil.beginTransaction(springMrDs);
                inner.rollback();
                final AssertionError markingErr = new AssertionError("spring-marking-rb-only-err");
                final AtomicInteger count = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", count, () -> markingErr, () -> {
                    final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer::commit);
                    assertTrue(List.of(thrown.getSuppressed()).contains(markingErr),
                            "appender Error inside participating executeRollback() must not demote RollbackOnlyException");
                });
                assertEquals(1, count.get());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
                assertTrue(status.isRollbackOnly());
            }));
        }

        // (b1) Appender Error during runRollbackActions in exitLeakedScopesAbove -> RollbackOnlyException stays primary.
        final Connection connLeakActionLog = mockTransactionConnection();
        final DataSource dsLeakActionLog = mockDataSource(connLeakActionLog);
        final SqlTransaction outerLeakActionLog = JdbcUtil.beginTransaction(dsLeakActionLog);
        final SqlTransaction leakedActionScope = JdbcUtil.beginTransaction(dsLeakActionLog);
        final RuntimeException leakedRbActionEx = new RuntimeException("leaked-rb-action-ex");
        outerLeakActionLog.context().addRollbackAction(() -> {
            throw leakedRbActionEx;
        });
        final AssertionError leakedRbActionWarnErr = new AssertionError("leaked-rb-action-warn-err");
        final AtomicInteger leakedRbActionLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", leakedRbActionLogCount, () -> leakedRbActionWarnErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerLeakActionLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakedRbActionWarnErr),
                    "appender Error during runRollbackActions in exitLeakedScopesAbove must not demote RollbackOnlyException");
            assertTrue(List.of(leakedRbActionWarnErr.getSuppressed()).contains(leakedRbActionEx),
                    "unlogged non-Error rollback action failure must be suppressed on appender Error");
        });
        assertEquals(1, leakedRbActionLogCount.get());
        assertTrue(leakedActionScope.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerLeakActionLog.status());
        verify(connLeakActionLog).rollback();
        verify(connLeakActionLog).close();

        // (b2) Appender Error on first rollback action (non-Error) before a second action throwing a real Error ->
        // real action Error stays primary without any suppression cycle.
        final Connection connRbRealErr = mockTransactionConnection();
        final DataSource dsRbRealErr = mockDataSource(connRbRealErr);
        final SqlTransaction txRbRealErr = JdbcUtil.beginTransaction(dsRbRealErr);
        final RuntimeException rbFirstEx = new RuntimeException("rb-action-first-ex");
        final AssertionError rbSecondRealErr = new AssertionError("rb-action-second-real-err");
        final AssertionError rbLogErr1 = new AssertionError("rb-action-log-err-1");
        final AssertionError rbLogErr2 = new AssertionError("rb-action-log-err-2");
        // RollbackActionLog runs newest-first: register real Error first (runs 2nd), RuntimeException second (runs 1st).
        txRbRealErr.context().addRollbackAction(() -> {
            throw rbSecondRealErr;
        });
        txRbRealErr.context().addRollbackAction(() -> {
            throw rbFirstEx;
        });
        final AtomicInteger rbRealErrLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", rbRealErrLogCount,
                () -> rbRealErrLogCount.get() == 1 ? rbLogErr1 : rbLogErr2, () -> {
                    final AssertionError thrown = assertThrows(AssertionError.class, txRbRealErr::rollback);
                    assertSame(rbSecondRealErr, thrown, "real rollback action Error must stay primary over earlier appender Error");
                    assertTrue(List.of(thrown.getSuppressed()).contains(rbLogErr1));
                    assertTrue(List.of(rbLogErr1.getSuppressed()).contains(rbFirstEx));
                    assertTrue(List.of(rbLogErr1.getSuppressed()).contains(rbLogErr2));
                    assertFalse(List.of(rbLogErr2.getSuppressed()).contains(rbSecondRealErr));
                });
        assertEquals(2, rbRealErrLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRbRealErr.status());
        verify(connRbRealErr).rollback();
        verify(connRbRealErr).close();

        // (b3) Appender Error on first commit action (non-Error) before a second action throwing a real Error ->
        // real commit action Error stays primary.
        final Connection connCommitRealErr = mockTransactionConnection();
        final DataSource dsCommitRealErr = mockDataSource(connCommitRealErr);
        final SqlTransaction txCommitRealErr = JdbcUtil.beginTransaction(dsCommitRealErr);
        final RuntimeException commitFirstEx = new RuntimeException("commit-action-first-ex");
        final AssertionError commitSecondRealErr = new AssertionError("commit-action-second-real-err");
        final AssertionError commitActionWarnErr = new AssertionError("commit-action-warn-err-first");
        // Commit actions run in registration order: RuntimeException 1st, real Error 2nd.
        txCommitRealErr.context().addCommitAction("first", () -> {
            throw commitFirstEx;
        });
        txCommitRealErr.context().addCommitAction("second", () -> {
            throw commitSecondRealErr;
        });
        final AtomicInteger commitRealErrLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", commitRealErrLogCount, () -> commitActionWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txCommitRealErr::commit);
            assertSame(commitSecondRealErr, thrown, "real commit action Error must stay primary over earlier appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(commitActionWarnErr));
            assertTrue(List.of(commitActionWarnErr.getSuppressed()).contains(commitFirstEx));
        });
        assertEquals(1, commitRealErrLogCount.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitRealErr.status());
        verify(connCommitRealErr).commit();
        verify(connCommitRealErr).close();

        // (c1) Connection cleanup failure in complete(...) stays primary over earlier appender logFailure during commit().
        final Connection connCommitCleanup = mockTransactionConnection();
        final DataSource dsCommitCleanup = mockDataSource(connCommitCleanup);
        final IllegalStateException commitCleanupFail = new IllegalStateException("commit-cleanup-fail");
        doThrow(commitCleanupFail).when(connCommitCleanup).setAutoCommit(true);
        final SqlTransaction txCommitCleanup = JdbcUtil.beginTransaction(dsCommitCleanup);
        final AssertionError commitSuccessLogErr = new AssertionError("commit-success-log-before-cleanup");
        final AtomicInteger commitCleanupLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", commitCleanupLogCount, () -> commitSuccessLogErr, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, txCommitCleanup::commit);
            assertSame(commitCleanupFail, thrown, "connection cleanup failure in commit() must stay primary over appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(commitSuccessLogErr));
        });
        assertEquals(1, commitCleanupLogCount.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitCleanup.status());
        verify(connCommitCleanup).commit();
        verify(connCommitCleanup).close();

        // (c2) Connection cleanup failure in complete(...) stays primary over earlier appender logFailure during executeRollback().
        final Connection connRbCleanup = mockTransactionConnection();
        final DataSource dsRbCleanup = mockDataSource(connRbCleanup);
        final IllegalStateException rbCleanupFail = new IllegalStateException("rollback-cleanup-fail");
        doThrow(rbCleanupFail).when(connRbCleanup).setAutoCommit(true);
        final SqlTransaction txRbCleanup = JdbcUtil.beginTransaction(dsRbCleanup);
        final AssertionError rbSuccessCleanupLogErr = new AssertionError("rb-success-log-before-cleanup");
        final AtomicInteger rbCleanupLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", rbCleanupLogCount, () -> rbSuccessCleanupLogErr, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, txRbCleanup::rollback);
            assertSame(rbCleanupFail, thrown, "connection cleanup failure in executeRollback() must stay primary over appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(rbSuccessCleanupLogErr));
        });
        assertEquals(1, rbCleanupLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRbCleanup.status());
        verify(connRbCleanup).rollback();
        verify(connRbCleanup).close();

        // (c3) Participating commit() and executeRollback(): connection release failure stays primary over appender logFailure.
        final Connection pConnCommit = mock(Connection.class);
        when(pConnCommit.getAutoCommit()).thenReturn(false);
        final DataSource pDsCommit = mockDataSource(pConnCommit);
        final IllegalStateException springCommitReleaseFail = new IllegalStateException("spring-commit-release-fail");
        final ConnectionHolder failingCommitHolder = new ConnectionHolder(pConnCommit) {
            {
                setTransactionActive(true);
            }

            @Override
            public void released() {
                throw springCommitReleaseFail;
            }
        };
        final SpringTransactionOwners.Owner ownerCommit = SpringTransactionOwners.began(new Object(), failingCommitHolder, () -> false, "tx-commit-cleanup");
        TransactionSynchronizationManager.bindResource(pDsCommit, failingCommitHolder);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            final SqlTransaction participating = JdbcUtil.beginTransaction(pDsCommit);
            assertTrue(participating.context().isSpringParticipating());
            TransactionSynchronizationManager.unbindResource(pDsCommit);
            final AssertionError completedLogErr = new AssertionError("spring-completed-log-before-release");

            withLoggerThrowingErrorOn(SqlTransaction.class, "Completed transaction", new AtomicInteger(), () -> completedLogErr, () -> {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, participating::commit);
                assertSame(springCommitReleaseFail, thrown, "participating commit() release failure must stay primary over appender Error");
                assertTrue(List.of(thrown.getSuppressed()).contains(completedLogErr));
            });
            assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
        } finally {
            ownerCommit.completed();
            TransactionSynchronizationManager.unbindResourceIfPossible(pDsCommit);
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        final Connection pConnRb = mock(Connection.class);
        when(pConnRb.getAutoCommit()).thenReturn(false);
        final DataSource pDsRb = mockDataSource(pConnRb);
        final IllegalStateException springRbReleaseFail = new IllegalStateException("spring-rb-release-fail");
        final ConnectionHolder failingRbHolder = new ConnectionHolder(pConnRb) {
            {
                setTransactionActive(true);
            }

            @Override
            public void released() {
                throw springRbReleaseFail;
            }
        };
        final SpringTransactionOwners.Owner ownerRb = SpringTransactionOwners.began(new Object(), failingRbHolder, () -> false, "tx-rb-cleanup");
        TransactionSynchronizationManager.bindResource(pDsRb, failingRbHolder);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            final SqlTransaction participating = JdbcUtil.beginTransaction(pDsRb);
            assertTrue(participating.context().isSpringParticipating());
            TransactionSynchronizationManager.unbindResource(pDsRb);
            final AssertionError markingLogErr = new AssertionError("spring-marking-log-before-release");

            withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", new AtomicInteger(), () -> markingLogErr,
                    () -> {
                        final IllegalStateException thrown = assertThrows(IllegalStateException.class, participating::rollback);
                        assertSame(springRbReleaseFail, thrown, "participating executeRollback() release failure must stay primary over appender Error");
                        assertTrue(List.of(thrown.getSuppressed()).contains(markingLogErr));
                    });
            assertEquals(SqlTransaction.Status.ROLLED_BACK, participating.status());
            assertTrue(failingRbHolder.isRollbackOnly());
        } finally {
            ownerRb.completed();
            TransactionSynchronizationManager.unbindResourceIfPossible(pDsRb);
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        // (d) exitScope(scope, true) preserves unlogged SQLException on appender Error without creating a cycle for non-SQLException.
        final Connection connIsoSql = mockTransactionConnection();
        final DataSource dsIsoSql = mockDataSource(connIsoSql);
        final SqlTransaction outerIsoSql = JdbcUtil.beginTransaction(dsIsoSql, IsolationLevel.READ_COMMITTED);
        final SqlTransaction innerIsoSql = JdbcUtil.beginTransaction(dsIsoSql, IsolationLevel.SERIALIZABLE);
        final SQLException isoSqlEx = new SQLException("forced-exit-iso-sql");
        doThrow(isoSqlEx).when(connIsoSql).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoSqlWarnErr = new AssertionError("forced-exit-iso-warn-err");
        final AtomicInteger isoSqlLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", isoSqlLogCount, () -> isoSqlWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, innerIsoSql::rollback);
            assertSame(isoSqlWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoSqlEx), "unlogged SQLException from forced exitScope must be suppressed on appender Error");
        });
        assertEquals(1, isoSqlLogCount.get());
        assertTrue(innerIsoSql.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerIsoSql.status());
        doNothing().when(connIsoSql).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outerIsoSql.close();

        final Connection connIsoRt = mockTransactionConnection();
        final DataSource dsIsoRt = mockDataSource(connIsoRt);
        final SqlTransaction outerIsoRt = JdbcUtil.beginTransaction(dsIsoRt, IsolationLevel.READ_COMMITTED);
        final SqlTransaction innerIsoRt = JdbcUtil.beginTransaction(dsIsoRt, IsolationLevel.SERIALIZABLE);
        final RuntimeException isoRtEx = new RuntimeException("forced-exit-iso-runtime");
        doThrow(isoRtEx).when(connIsoRt).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoRtWarnErr = new AssertionError("forced-exit-iso-rt-warn-err");
        final AtomicInteger isoRtLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", isoRtLogCount, () -> isoRtWarnErr, () -> {
            final RuntimeException thrown = assertThrows(RuntimeException.class, innerIsoRt::rollback);
            assertSame(isoRtEx, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoRtWarnErr));
            assertFalse(List.of(isoRtWarnErr.getSuppressed()).contains(isoRtEx),
                    "non-SQLException forced exit failure must not be attached back onto warnLogError");
        });
        assertEquals(1, isoRtLogCount.get());
        assertTrue(innerIsoRt.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerIsoRt.status());
        doNothing().when(connIsoRt).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outerIsoRt.close();
    }

    // -------------------------------------------------------------------------
    // SpringTransactionTracker & SpringTransactionOwners edge-case coverage
    // -------------------------------------------------------------------------

    @Test
    void springTransactionTrackerHandlesNullExecutionStatusWithoutTransactionAndRegistersSingleton() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();

        // 1. All callbacks tolerate null TransactionExecution.
        assertDoesNotThrow(() -> tracker.beforeBegin(null));
        assertDoesNotThrow(() -> tracker.afterBegin(null, null));
        assertDoesNotThrow(() -> tracker.afterBegin(null, new RuntimeException("begin-failed")));
        assertDoesNotThrow(() -> tracker.beforeCommit(null));
        assertDoesNotThrow(() -> tracker.afterCommit(null, null));
        assertDoesNotThrow(() -> tracker.afterCommit(null, new RuntimeException("commit-failed")));
        assertDoesNotThrow(() -> tracker.beforeRollback(null));
        assertDoesNotThrow(() -> tracker.afterRollback(null, null));
        assertDoesNotThrow(() -> tracker.afterRollback(null, new RuntimeException("rollback-failed")));

        // 2. afterBegin with DefaultTransactionStatus where isNewTransaction() == true && !hasTransaction().
        final DefaultTransactionStatus statusWithoutTx = new DefaultTransactionStatus("no-tx", null, true, false, false, false, false, null) {
            @Override
            public boolean isNewTransaction() {
                return true;
            }
        };
        assertTrue(statusWithoutTx.isNewTransaction());
        assertFalse(statusWithoutTx.hasTransaction());
        assertThrows(IllegalStateException.class, statusWithoutTx::getTransaction);
        assertDoesNotThrow(() -> tracker.afterBegin(statusWithoutTx, null));
        assertNull(SpringTransactionOwners.ofTransaction(statusWithoutTx));

        // 3. register(tm1, tm2) installs the same singleton INSTANCE first on both managers and replaces prior trackers.
        final DataSource ds = mock(DataSource.class);
        final DataSourceTransactionManager tm1 = new DataSourceTransactionManager(ds);
        final DataSourceTransactionManager tm2 = new DataSourceTransactionManager(ds);
        final TransactionExecutionListener customListener = new TransactionExecutionListener() {
        };
        tm1.setTransactionExecutionListeners(List.of(customListener));
        tm2.setTransactionExecutionListeners(List.of(new SpringTransactionTracker(), customListener));

        SpringTransactionTracker.register(tm1, tm2);

        final List<TransactionExecutionListener> listeners1 = new ArrayList<>(tm1.getTransactionExecutionListeners());
        final List<TransactionExecutionListener> listeners2 = new ArrayList<>(tm2.getTransactionExecutionListeners());
        assertEquals(2, listeners1.size());
        assertEquals(2, listeners2.size());
        assertTrue(listeners1.get(0) instanceof SpringTransactionTracker);
        assertSame(listeners1.get(0), listeners2.get(0), "register(tm1, tm2) must install the same singleton INSTANCE");
        assertSame(customListener, listeners1.get(1));
        assertSame(customListener, listeners2.get(1));
    }

    @Test
    void springTransactionOwnersForEachParticipantLogWorksAfterClearedSyncWeakRefAndGuardsNullReservation() throws Exception {
        // 1. Owner.forEachParticipantLog still invokes participant logs when synchronization is a cleared WeakReference.
        final JdbcDataSource ds = newH2DataSource();
        try (Connection keeper = ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(ds);
                try {
                    final SpringTransactionOwners.Owner owner = SpringTransactionOwners.of(JdbcUtil.boundSpringResource(ds));
                    assertNotNull(owner);
                    assertNotNull(owner.synchronization());

                    final var syncField = SpringTransactionOwners.Owner.class.getDeclaredField("synchronization");
                    syncField.setAccessible(true);
                    final WeakReference<?> syncRef = (WeakReference<?>) syncField.get(owner);
                    assertNotNull(syncRef);
                    syncRef.clear();

                    assertNotNull(syncField.get(owner), "WeakReference wrapper stays non-null while referent is cleared");
                    assertNull(owner.synchronization());

                    final AtomicInteger invoked = new AtomicInteger();
                    owner.forEachParticipantLog(true, log -> invoked.incrementAndGet());
                    assertEquals(1, invoked.get(), "forEachParticipantLog must check synchronization() == null, not synchronization == null");
                } catch (final ReflectiveOperationException e) {
                    throw new AssertionError(e);
                } finally {
                    participating.commit();
                }
            });
        }

        // 2. UnsynchronizedNestedEntry.matchesReservation & confirmUnsynchronizedPendingReservation guard null reservations.
        final SpringTransactionOwners.Owner owner = new SpringTransactionOwners.Owner(() -> false, "null-reservation-guard");
        final Object liveScope = new Object();
        final Object clearedScope = new Object();
        final RollbackActionLog.SavepointReservation liveReservation = new RollbackActionLog.SavepointReservation(liveScope);
        final RollbackActionLog.SavepointReservation clearedReservation = new RollbackActionLog.SavepointReservation(clearedScope);
        owner.addUnsynchronizedPendingReservation(clearedReservation);
        owner.addUnsynchronizedPendingReservation(liveReservation);
        java.lang.ref.Reference.reachabilityFence(clearedScope);

        // Clear the WeakReference inside the first UnsynchronizedNestedEntry so reservationRef.refersTo(null) == true.
        final var entriesField = SpringTransactionOwners.Owner.class.getDeclaredField("unsynchronizedNestedEntries");
        entriesField.setAccessible(true);
        final List<?> entries = (List<?>) entriesField.get(owner);
        final Object firstEntry = entries.get(0);
        final var resRefField = firstEntry.getClass().getDeclaredField("reservationRef");
        resRefField.setAccessible(true);
        ((WeakReference<?>) resRefField.get(firstEntry)).clear();

        final var matchesReservation = firstEntry.getClass().getDeclaredMethod("matchesReservation", RollbackActionLog.SavepointReservation.class);
        matchesReservation.setAccessible(true);
        assertFalse((Boolean) matchesReservation.invoke(firstEntry, new Object[] { null }),
                "matchesReservation(null) must return false even when reservationRef is cleared");

        // confirmUnsynchronizedPendingReservation(null, null) is a safe no-op; (null, confirmedScope) confirms the scope cleanly.
        owner.confirmUnsynchronizedPendingReservation(null, null);
        final Object confirmedScope = new Object();
        owner.confirmUnsynchronizedPendingReservation(null, confirmedScope);
        assertEquals(List.of(liveReservation, confirmedScope), owner.activeUnsynchronizedNestedEntries());
        java.lang.ref.Reference.reachabilityFence(liveScope);
    }

    // -------------------------------------------------------------------------
    // Helpers & test fixtures
    // -------------------------------------------------------------------------

    private static JdbcDataSource newH2DataSource() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:review_fixes_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static Connection mockTransactionConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        return conn;
    }

    private static DataSource mockDataSource(final Connection conn) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        return ds;
    }

    private static DataSource wrapFailingSavepointRollback(final DataSource delegate, final AtomicBoolean failSavepointRollback) {
        return new DelegatingDataSource(delegate) {
            @Override
            public Connection getConnection() throws SQLException {
                return wrapConnection(super.getConnection(), failSavepointRollback);
            }

            @Override
            public Connection getConnection(final String username, final String password) throws SQLException {
                return wrapConnection(super.getConnection(username, password), failSavepointRollback);
            }
        };
    }

    private static Connection wrapConnection(final Connection delegate, final AtomicBoolean failSavepointRollback) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            if ("rollback".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof Savepoint && failSavepointRollback.get()) {
                throw new SQLException("simulated savepoint rollback failure");
            }
            try {
                return method.invoke(delegate, args);
            } catch (final java.lang.reflect.InvocationTargetException ite) {
                throw ite.getCause();
            }
        });
    }

    private static TransactionTemplate nestedTemplate(final DataSourceTransactionManager manager) {
        final TransactionTemplate template = new TransactionTemplate(manager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return template;
    }

    private static void createItemsTable(final Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE review_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
        }
    }

    private static int countReviewItems(final Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM review_item")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static ReviewItem item(final String name) {
        final ReviewItem item = new ReviewItem();
        item.setName(name);
        return item;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable, R> R sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }

    public interface ReviewItemDao extends UncheckedCrudDao<ReviewItem, Long, ReviewItemDao> {
    }

    @Table("review_item")
    public static class ReviewItem {
        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class CompositeWithGeneratedId {
        @Id
        private Long tenantId;
        @ReadOnlyId
        private Long seqId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getSeqId() {
            return seqId;
        }

        public void setSeqId(final Long seqId) {
            this.seqId = seqId;
        }
    }

    public static class CompositeWithoutGeneratedId {
        @Id
        private Long tenantId;
        @Id
        private Long seqId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getSeqId() {
            return seqId;
        }

        public void setSeqId(final Long seqId) {
            this.seqId = seqId;
        }
    }

    public static class DateIdEntity {
        @Id
        private Date id;

        public Date getId() {
            return id;
        }

        public void setId(final Date id) {
            this.id = id;
        }
    }
}
