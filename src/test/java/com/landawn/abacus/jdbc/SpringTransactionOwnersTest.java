package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.ConnectionHandle;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.JdbcTransactionObjectSupport;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;

// The completion records SpringTransactionTracker reports to, and the tracker's reports.
class SpringTransactionOwnersTest extends TestBase {

    @ParameterizedTest(name = "reservation first = {0}")
    @ValueSource(booleans = { true, false })
    void confirmUnsynchronizedPendingReservation_keepsTheEarliestPositionAndDeduplicatesByIdentity(final boolean reservationFirst) {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "nested");
        final Object scope = new String("same");
        final Object sibling = new String("same");
        final var reservation = new RollbackActionLog.SavepointReservation(scope);
        if (reservationFirst) {
            owner.addUnsynchronizedPendingReservation(reservation);
        } else {
            owner.addUnsynchronizedNestedScope(scope);
        }
        owner.addUnsynchronizedNestedScope(sibling);
        owner.addUnsynchronizedNestedScope(scope);
        owner.addUnsynchronizedPendingReservation(reservation);
        owner.addUnsynchronizedPendingReservation(reservation);
        owner.addUnsynchronizedNestedScope(scope);
        assertEquals(3, owner.activeUnsynchronizedNestedEntries().size());

        reservation.confirm();
        owner.confirmUnsynchronizedPendingReservation(reservation, scope);
        owner.confirmUnsynchronizedPendingReservation(reservation, scope);
        final List<Object> active = owner.activeUnsynchronizedNestedEntries();
        assertEquals(2, active.size());
        assertSame(scope, active.getFirst());
        assertSame(sibling, active.getLast());

        owner.removeUnsynchronizedNestedScope(scope);
        assertEquals(1, owner.activeUnsynchronizedNestedEntries().size());
        assertSame(sibling, owner.activeUnsynchronizedNestedEntries().getFirst());
    }

    @Test
    void removeUnsynchronizedNestedScope_removesOnlyReservationsForThatScope() {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "nested");
        final Object first = new Object();
        final Object second = new Object();
        final var pending = new RollbackActionLog.SavepointReservation(first);
        final var sibling = new RollbackActionLog.SavepointReservation(second);
        owner.removeUnsynchronizedNestedScope(first);
        owner.removeUnsynchronizedPendingReservation(pending);
        owner.addUnsynchronizedPendingReservation(pending);
        owner.addUnsynchronizedPendingReservation(sibling);
        owner.removeUnsynchronizedNestedScope(null);
        owner.removeUnsynchronizedPendingReservation(null);
        assertEquals(List.of(pending, sibling), owner.activeUnsynchronizedNestedEntries());

        owner.removeUnsynchronizedNestedScope(first);
        assertEquals(List.of(sibling), owner.activeUnsynchronizedNestedEntries());
        assertTrue(pending.isFor(first), "another owner can still use the reservation");
        owner.removeUnsynchronizedPendingReservation(sibling);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
        Reference.reachabilityFence(second);
    }

    @Test
    void confirmUnsynchronizedPendingReservation_handlesLateRegistrationAndMissingScopes() {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "late");
        final Object outer = new Object();
        final Object inner = new Object();
        final var first = new RollbackActionLog.SavepointReservation(outer);
        final var second = new RollbackActionLog.SavepointReservation(inner);
        owner.confirmUnsynchronizedPendingReservation(first, null);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
        owner.addUnsynchronizedPendingReservation(first);
        owner.confirmUnsynchronizedPendingReservation(first, null);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());

        owner.confirmUnsynchronizedPendingReservation(first, outer);
        owner.confirmUnsynchronizedPendingReservation(second, inner);
        assertEquals(List.of(outer, inner), owner.activeUnsynchronizedNestedEntries());
        owner.removeUnsynchronizedPendingReservation(second);
        assertEquals(List.of(outer, inner), owner.activeUnsynchronizedNestedEntries());
    }

    @Test
    void cancelledReservations_arePrunedOnRegistrationConfirmationAndRead() {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "cancel");
        final Object scope = new Object();
        final var first = new RollbackActionLog.SavepointReservation(scope);
        final var second = new RollbackActionLog.SavepointReservation(scope);
        final var third = new RollbackActionLog.SavepointReservation(scope);
        owner.addUnsynchronizedPendingReservation(null);
        owner.addUnsynchronizedPendingReservation(first);
        first.cancel();
        owner.addUnsynchronizedPendingReservation(second);
        owner.addUnsynchronizedPendingReservation(first);
        assertEquals(List.of(second), owner.activeUnsynchronizedNestedEntries());
        owner.addUnsynchronizedPendingReservation(third);
        second.cancel();
        owner.confirmUnsynchronizedPendingReservation(first, scope);
        assertEquals(List.of(third, scope), owner.activeUnsynchronizedNestedEntries());
        owner.removeUnsynchronizedNestedScope(scope);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());

        owner.addUnsynchronizedPendingReservation(third);
        third.cancel();
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
        Reference.reachabilityFence(scope);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void removingACancelledReservationPreservesSiblingScopes(final boolean removeByScope) {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "siblings");
        final Object outer = new Object();
        final Object inner = new Object();
        final Object sibling = new Object();
        final var cancelled = new RollbackActionLog.SavepointReservation(inner);
        final var pending = new RollbackActionLog.SavepointReservation(sibling);
        owner.addUnsynchronizedNestedScope(outer);
        owner.addUnsynchronizedPendingReservation(cancelled);
        owner.addUnsynchronizedPendingReservation(pending);

        cancelled.cancel();
        if (removeByScope) {
            owner.removeUnsynchronizedNestedScope(inner);
        } else {
            owner.removeUnsynchronizedPendingReservation(cancelled);
        }
        assertEquals(List.of(outer, pending), owner.activeUnsynchronizedNestedEntries());

        owner.confirmUnsynchronizedPendingReservation(pending, null);
        assertEquals(List.of(outer), owner.activeUnsynchronizedNestedEntries());
        assertTrue(pending.isFor(sibling));
    }

    private enum OwnerState {
        SYNCHRONIZED, DECIDING, UNCERTAIN, COMPLETED
    }

    @ParameterizedTest
    @EnumSource(OwnerState.class)
    void nestedRegistrations_areIgnoredAfterTheOwnerStopsTrackingLocalScopes(final OwnerState state) {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "inactive");
        final Object scope = new Object();
        final var pending = new RollbackActionLog.SavepointReservation(scope);
        switch (state) {
            case SYNCHRONIZED -> owner.attachSynchronization(scope);
            case DECIDING -> owner.deciding();
            case UNCERTAIN -> owner.uncertain();
            case COMPLETED -> owner.completed();
        }
        owner.addUnsynchronizedNestedScope(scope);
        owner.addUnsynchronizedPendingReservation(pending);
        owner.confirmUnsynchronizedPendingReservation(pending, scope);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
        assertTrue(pending.isFor(scope));
    }

    @Test
    void cacheWrite_afterAnUnreportedEnd_warnsOnceAndBlocksUntilSettlement() {
        final var owner = new SpringTransactionOwners.Owner(() -> true, null);
        try {
            assertNull(owner.snapshot());
            assertFalse(owner.isBlockingUnresolved());
            assertTrue(owner.needsWarning());
            owner.cacheWrite(null);
            assertFalse(owner.needsWarning());
            assertTrue(owner.isBlockingUnresolved());
            assertEquals("", owner.snapshot().transactionName());
            assertEquals(List.of(""), owner.snapshot().tables());
            assertEquals("no completion report", owner.snapshot().failure());
            assertEquals(List.of(), SpringTransactionOwners.confirmSettled(List.of()));
            assertTrue(owner.isBlockingUnresolved());
            assertTrue(SpringTransactionOwners.confirmSettled(owner.id()));
            assertFalse(owner.isBlockingUnresolved());
            assertNull(owner.snapshot());
        } finally {
            owner.completed();
        }
    }

    // External review (tests): a failed commit or rollback leaves the outcome uncertain, also after Spring's cleanup has
    // finished, until a clean completion report or a confirmed settlement; a clean completion reported for the same
    // transaction wins, whichever is reported first: a commit failure that the transaction manager then rolled back cleanly
    // left nothing pending on the connection.
    @ParameterizedTest(name = "failureReportedFirst={0}")
    @ValueSource(booleans = { true, false })
    void aCleanCompletion_winsOverAFailureReportedForTheSameTransaction(final boolean failureReportedFirst) {
        final Object holder = ownHandleHolder();
        final SpringTransactionOwners.Owner owner = began(new Object(), holder);
        assertFalse(owner.isDeciding());
        assertFalse(owner.isCompleted());

        if (failureReportedFirst) {
            owner.uncertain();
            assertTrue(owner.isDeciding(), "the transaction manager has decided");
            assertFalse(owner.isCompleted(), "uncertain until a clean completion report or a confirmed settlement");
            owner.completed();
        } else {
            owner.completed();
            owner.uncertain();
        }

        assertTrue(owner.isDeciding());
        assertTrue(owner.isCompleted(), "the clean completion wins");
        assertSame(owner, SpringTransactionOwners.of(holder), "kept until its holder is collected");
        Reference.reachabilityFence(holder);
    }

    // Spring clears the holder even when restoring auto-commit fails. That cannot confirm settlement.
    @Test
    void aFailureOnAHolderWithSpringsOwnHandle_remainsPendingAfterTheHolderIsCleared() {
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final SpringTransactionOwners.Owner owner = began(new Object(), holder);
        owner.uncertain();

        assertTrue(owner.isDeciding());
        assertFalse(owner.isCompleted());

        holder.clear(); // also happens when resetting the connection failed
        assertFalse(owner.isCompleted());
    }

    // A holder's collection says nothing about a connection independently owned by an entity manager.
    @Test
    void aFailureOnAHolderThatTellsNothing_remainsPendingAfterItsHolderIsCollected() throws InterruptedException {
        ConnectionHolder holder = ownHandleHolder();
        final SpringTransactionOwners.Owner owner = began(new Object(), holder);
        owner.uncertain();

        holder.clear();
        assertFalse(owner.isCompleted(), "the holder's state tells nothing");
        Reference.reachabilityFence(holder);

        final WeakReference<Object> collected = new WeakReference<>(holder);
        holder = null;
        awaitCollected(collected);

        assertFalse(owner.isCompleted(), "GC is not settlement");
    }

    // External review: a report reaches the record of the transaction it is about, made when that transaction began, not
    // whichever record the holder's entry holds when it comes: an old transaction's reports, from its listener callbacks or
    // its synchronization, can't complete a newer transaction on the same holder.
    @Test
    void anOldTransactionsReports_reachOnlyItsOwnRecord() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final DefaultTransactionStatus older = newStatus(transactionObject(holder), true);
        final DefaultTransactionStatus newer = newStatus(transactionObject(holder), true);

        try {
            TransactionSynchronizationManager.initSynchronization();
            tracker.afterBegin(older, null);
            final SpringTransactionOwners.Owner olderOwner = SpringTransactionOwners.of(holder);
            final TransactionSynchronization olderSynchronization = TransactionSynchronizationManager.getSynchronizations().get(0);
            TransactionSynchronizationManager.clearSynchronization();

            tracker.afterBegin(newer, null);
            final SpringTransactionOwners.Owner newerOwner = SpringTransactionOwners.of(holder);
            assertNotSame(olderOwner, newerOwner);

            tracker.beforeCommit(older);
            tracker.afterCommit(older, new IllegalStateException("simulated commit failure"));
            olderSynchronization.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);

            assertTrue(olderOwner.isCompleted());
            assertFalse(newerOwner.isDeciding(), "the newer transaction is untouched");
            assertFalse(newerOwner.isCompleted());
            assertSame(newerOwner, SpringTransactionOwners.of(holder));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }

    // External review: the owner is kept through its transaction's completion and cleanup, also once its holder is
    // transaction-active again with a Spring transaction active on the thread (which a connection hook inside the cleanup
    // may begin on another data source): only a tracked transaction beginning with the holder replaces it.
    @Test
    void anOwner_isKeptUntilATrackedTransactionBeginsWithItsHolder() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();
        final ReusableHolder holder = new ReusableHolder(mock(Connection.class));
        final DefaultTransactionStatus first = newStatus(transactionObject(holder), true);
        tracker.afterBegin(first, null);
        final SpringTransactionOwners.Owner owner = SpringTransactionOwners.of(holder);
        tracker.afterCommit(first, null);
        first.setCompleted(); // the first step of Spring's cleanup

        try {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            assertSame(owner, SpringTransactionOwners.of(holder), "inside the cleanup, another transaction active on the thread");

            holder.clear();
            holder.reuse();
            assertSame(owner, SpringTransactionOwners.of(holder), "reused by a transaction of a transaction manager without a tracker");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        tracker.afterBegin(newStatus(transactionObject(holder), true), null);
        assertNotSame(owner, SpringTransactionOwners.of(holder), "replaced by a tracked transaction");
        assertTrue(owner.isCompleted());
    }

    // A scope participating in a transaction, or a savepoint of one, is no new transaction: it is not recorded, and reports
    // about it reach no record.
    @Test
    void reportsAboutAnExecutionThatIsNoNewTransaction_areIgnored() {
        final SpringTransactionTracker tracker = new SpringTransactionTracker();
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final DefaultTransactionStatus participating = newStatus(transactionObject(holder), false);

        tracker.afterBegin(participating, null);
        tracker.beforeCommit(participating);
        tracker.afterCommit(participating, null);

        assertNull(SpringTransactionOwners.of(holder));
        assertNull(SpringTransactionOwners.ofTransaction(participating));
    }

    @Test
    void ownersAreKeyedByReferenceIdentityRatherThanEqualsAndHashCode() {
        record EqualByValueKey(String logicalId) {
        }

        final Object holder1 = new EqualByValueKey("same-holder");
        final Object holder2 = new EqualByValueKey("same-holder");
        final Object tx1 = new EqualByValueKey("same-tx");
        final Object tx2 = new EqualByValueKey("same-tx");

        final SpringTransactionOwners.Owner owner1 = began(tx1, holder1);
        final SpringTransactionOwners.Owner owner2 = began(tx2, holder2);

        assertSame(owner1, SpringTransactionOwners.of(holder1));
        assertSame(owner2, SpringTransactionOwners.of(holder2));
        assertSame(owner1, SpringTransactionOwners.ofTransaction(tx1));
        assertSame(owner2, SpringTransactionOwners.ofTransaction(tx2));
        Reference.reachabilityFence(holder1);
        Reference.reachabilityFence(holder2);
        Reference.reachabilityFence(tx1);
        Reference.reachabilityFence(tx2);
    }

    // The records are found by the identity of the holder and of the execution object (a custom holder or transaction status
    // may define equals/hashCode by value): a transaction beginning with a holder replaces the owner of that very holder
    // only, and the transaction that began with it before still reports to its own record, also when the newer
    // transaction's execution object equals it. A map keyed by equals() handed one transaction the record of another.
    @Test
    void beganWithTheSameHolder_replacesItsOwnerAndKeepsTheOlderTransactionsRecord() {
        record EqualByValueKey(String logicalId) {
        }

        final Object holder = new EqualByValueKey("same-holder");
        final Object equalHolder = new EqualByValueKey("same-holder");
        final Object olderTx = new EqualByValueKey("same-tx");
        final Object newerTx = new EqualByValueKey("same-tx");
        final Object otherTx = new EqualByValueKey("same-tx");
        assertEquals(holder, equalHolder);
        assertEquals(holder.hashCode(), equalHolder.hashCode());
        assertEquals(olderTx, newerTx);

        final SpringTransactionOwners.Owner olderOwner = began(olderTx, holder);
        final SpringTransactionOwners.Owner otherOwner = began(otherTx, equalHolder);
        assertSame(olderOwner, SpringTransactionOwners.of(holder), "an equal holder beginning a transaction replaces nothing");

        final SpringTransactionOwners.Owner newerOwner = began(newerTx, holder);

        assertNotSame(olderOwner, newerOwner);
        assertSame(newerOwner, SpringTransactionOwners.of(holder), "replaced by the transaction that began with this holder");
        assertSame(otherOwner, SpringTransactionOwners.of(equalHolder), "the equal holder keeps its own owner");
        assertSame(olderOwner, SpringTransactionOwners.ofTransaction(olderTx), "the older transaction still reports to its own record");
        assertSame(newerOwner, SpringTransactionOwners.ofTransaction(newerTx));
        assertSame(otherOwner, SpringTransactionOwners.ofTransaction(otherTx));

        // The reports of each reach only its own record.
        olderOwner.completed();
        assertTrue(olderOwner.isCompleted());
        assertFalse(newerOwner.isCompleted());
        assertFalse(otherOwner.isCompleted());

        Reference.reachabilityFence(holder);
        Reference.reachabilityFence(equalHolder);
        Reference.reachabilityFence(olderTx);
        Reference.reachabilityFence(newerTx);
        Reference.reachabilityFence(otherTx);
    }

    // Many live keys that are all equal with one hashCode (one bucket of an equals-based map): each lookup still finds the
    // record of the very instance, and an unknown equal instance finds none.
    @Test
    void equalHoldersAndTransactionsInBulk_eachResolveToTheirOwnRecord() {
        record EqualByValueKey(String logicalId) {
        }

        final int count = 200;
        final Object[] holders = new Object[count];
        final Object[] transactions = new Object[count];
        final SpringTransactionOwners.Owner[] recorded = new SpringTransactionOwners.Owner[count];

        for (int i = 0; i < count; i++) {
            holders[i] = new EqualByValueKey("bulk-holder");
            transactions[i] = new EqualByValueKey("bulk-tx");
            recorded[i] = began(transactions[i], holders[i]);
        }

        for (int i = 0; i < count; i++) {
            assertSame(recorded[i], SpringTransactionOwners.of(holders[i]));
            assertSame(recorded[i], SpringTransactionOwners.ofTransaction(transactions[i]));
        }

        assertNull(SpringTransactionOwners.of(new EqualByValueKey("bulk-holder")));
        assertNull(SpringTransactionOwners.ofTransaction(new EqualByValueKey("bulk-tx")));
        Reference.reachabilityFence(holders);
        Reference.reachabilityFence(transactions);
    }

    // The strong cache registry must survive collection of both weak map keys and all application references to the owner.
    @Test
    void aCacheBlock_survivesCollectionUntilItsOwnSettlementIsConfirmed() throws Exception {
        Object holder = ownHandleHolder();
        Object transaction = new Object();
        SpringTransactionOwners.Owner owner = began(transaction, holder);
        owner.cacheWrite("owner_gc_test");
        owner.uncertain();
        final long id = owner.id();
        final WeakReference<Object> holderRef = new WeakReference<>(holder);
        final WeakReference<Object> transactionRef = new WeakReference<>(transaction);
        final WeakReference<SpringTransactionOwners.Owner> ownerRef = new WeakReference<>(owner);
        holder = null;
        transaction = null;
        owner = null;
        try {
            awaitCollected(holderRef);
            awaitCollected(transactionRef);
            assertNotNull(ownerRef.get(), "the cache registry retains only the lightweight owner");
            assertFalse(ownerRef.get().isCompleted());
            assertTrue(isListed(id));
            assertTrue(SpringTransactionTracker.confirmSettled(id));
            assertTrue(ownerRef.get().isCompleted());
            assertFalse(SpringTransactionTracker.confirmSettled(id), "idempotent");
            assertFalse(isListed(id));
        } finally {
            SpringTransactionTracker.confirmSettled(id);
        }
    }

    // A snapshot taken for A must never release B, including when B fails after the snapshot on another thread.
    @Test
    void confirmingASnapshotId_leavesAConcurrentFailureBlocked() throws Exception {
        final SpringTransactionOwners.Owner a = began(new Object(), new Object());
        a.cacheWrite("same_table");
        a.uncertain();
        final var snapshot = SpringTransactionTracker.unresolvedTransactions();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.clear());
        final var snapshotOfA = snapshot.stream().filter(record -> record.id() == a.id()).toList();
        assertEquals(1, snapshotOfA.size());
        assertThrows(UnsupportedOperationException.class, () -> snapshotOfA.get(0).tables().add("other"));
        final SpringTransactionOwners.Owner b = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            final var owner = began(new Object(), new Object());
            owner.cacheWrite("same_table");
            owner.uncertain();
            return owner;
        }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        try {
            assertTrue(SpringTransactionTracker.confirmSettled(snapshotOfA.get(0).id()));
            assertFalse(b.isCompleted());
            assertFalse(isListed(a.id()));
            assertTrue(isListed(b.id()));
        } finally {
            a.completed();
            b.completed();
        }
        assertFalse(isListed(b.id()));
    }

    @Test
    void aLateCleanCompletion_releasesTheRegistryAndALateFailureCannotReinsertIt() {
        final var owner = began(new Object(), new Object());
        owner.cacheWrite("late_completion");
        owner.uncertain();
        final long id = owner.id();
        assertTrue(isListed(id));
        owner.completed();
        owner.uncertain();
        owner.cacheWrite("late_write_notification");
        assertTrue(owner.isCompleted());
        assertFalse(SpringTransactionTracker.confirmSettled(id));
        assertFalse(isListed(id));
    }

    // A missing callback is detected after the execution ends, but that observation only enters the unresolved state.
    @Test
    void aMissingCompletionReport_keepsACacheBlockButTransactionsWithoutCacheWritesAreNotRetained() {
        final var ended = new java.util.concurrent.atomic.AtomicBoolean();
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), ended::get, "missing-report");
        owner.cacheWrite("missing_report_table");
        assertFalse(isListed(owner.id()), "active transactions are excluded");
        ended.set(true);
        final var snapshot = recordOf(owner.id());
        assertEquals("missing-report", snapshot.transactionName());
        assertEquals("no completion report", snapshot.failure());
        assertFalse(owner.isCompleted());
        assertTrue(owner.isDeciding());
        assertTrue(SpringTransactionTracker.confirmSettled(owner.id()));
        final var noWrite = SpringTransactionOwners.began(new Object(), new Object(), () -> true, "no-cache-write");
        noWrite.uncertain();
        assertFalse(isListed(noWrite.id()));
    }

    // External review: a transaction still active with no failure report can't have its settlement confirmed (its work may
    // still change): one-by-one and in bulk, and in bulk nothing is then confirmed.
    @Test
    void confirmingAnActiveTransaction_throwsAndConfirmsNothing() {
        final var active = began(new Object(), new Object());
        active.cacheWrite("active_table");
        final var failed = began(new Object(), new Object());
        failed.cacheWrite("active_table");
        failed.uncertain();

        try {
            assertThrows(IllegalStateException.class, () -> SpringTransactionTracker.confirmSettled(active.id()));
            assertThrows(IllegalStateException.class, () -> SpringTransactionTracker.confirmSettled(List.of(failed.id(), active.id())));
            assertTrue(isListed(failed.id()), "nothing confirmed");
            assertFalse(active.isCompleted());
        } finally {
            active.completed();
            failed.completed();
        }
    }

    // External review: bulk confirmation confirms exactly the IDs given (those of a verified snapshot), skips an unknown or
    // resolved one, and leaves a transaction that became unresolved meanwhile blocked; its arguments are checked first.
    @Test
    void confirmingSettledTransactionsInBulk_confirmsOnlyTheGivenIds() throws Exception {
        final var a = began(new Object(), new Object());
        a.cacheWrite("bulk_table");
        a.uncertain();
        final var b = began(new Object(), new Object());
        b.cacheWrite("bulk_table");
        b.uncertain();
        final var resolved = began(new Object(), new Object());
        resolved.cacheWrite("bulk_table");
        resolved.uncertain();
        resolved.completed();
        final List<Long> verified = SpringTransactionTracker.unresolvedTransactions()
                .stream()
                .map(SpringTransactionTracker.UnresolvedTransaction::id)
                .filter(id -> id == a.id() || id == b.id())
                .toList();
        final var concurrent = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            final var owner = began(new Object(), new Object());
            owner.cacheWrite("bulk_table");
            owner.uncertain();
            return owner;
        }).get(10, java.util.concurrent.TimeUnit.SECONDS);

        try {
            assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.confirmSettled((java.util.Collection<Long>) null));
            assertThrows(IllegalArgumentException.class, () -> SpringTransactionTracker.confirmSettled(java.util.Arrays.asList(a.id(), null)));
            assertTrue(isListed(a.id()), "nothing confirmed by a rejected call");

            final List<Long> ids = new java.util.ArrayList<>(verified);
            ids.add(resolved.id());
            ids.add(-1L);
            ids.add(a.id());
            assertEquals(List.of(a.id(), b.id()), SpringTransactionTracker.confirmSettled(ids));
            assertTrue(a.isCompleted());
            assertTrue(b.isCompleted());
            assertTrue(isListed(concurrent.id()), "unresolved after the snapshot: stays blocked");
            assertEquals(SpringTransactionTracker.unresolvedTransactions().size(), SpringTransactionTracker.unresolvedTransactionCount());
            assertEquals(List.of(), SpringTransactionTracker.confirmSettled(ids), "idempotent");
        } finally {
            a.completed();
            b.completed();
            concurrent.completed();
        }
    }

    // External review: bulk confirmation read the completion flag twice when it checked a supplied ID, so a transaction that
    // completed between the two reads (a late clean report, or a confirmation by another caller) looked active, and the whole
    // batch was rejected with IllegalStateException, leaving its other IDs unconfirmed. No hook sits between those reads, so
    // the race is run many times, the completion delayed by a random spin to sweep the window: the bulk call never throws,
    // and confirms the other supplied ID every time.
    @Test
    void confirmingInBulk_whileASuppliedTransactionCompletesConcurrently_neverRejectsTheBatch() throws Exception {
        final int rounds = 20_000;
        final java.util.concurrent.atomic.AtomicReference<SpringTransactionOwners.Owner> target = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicInteger finished = new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicReference<Throwable> completerFailure = new java.util.concurrent.atomic.AtomicReference<>();
        final Thread completer = new Thread(() -> {
            final java.util.Random random = new java.util.Random(42);

            try {
                for (int round = 0; round < rounds; round++) {
                    while (started.get() < round) {
                        if (Thread.currentThread().isInterrupted()) {
                            return;
                        }

                        Thread.onSpinWait();
                    }

                    final SpringTransactionOwners.Owner owner = target.get();

                    for (int spin = random.nextInt(64); spin > 0; spin--) {
                        Thread.onSpinWait();
                    }

                    if (round % 2 == 0) {
                        owner.completed(); // a late clean report
                    } else {
                        SpringTransactionTracker.confirmSettled(owner.id()); // another caller's confirmation
                    }

                    finished.set(round);
                }
            } catch (final Throwable e) {
                completerFailure.set(e);
                finished.set(Integer.MAX_VALUE);
            }
        }, "concurrent-completer");
        completer.setDaemon(true);

        // Each round leaves two transactions unresolved for a moment, and each logs its warning: 40,000 console lines made
        // the test take seconds. Quietened for the loop only (the tests' log4j2 configuration logs this package at debug).
        // Change the logger directly. Configurator.setLevel creates a named LoggerConfig that survives
        // restoring an inherited level and can prevent the next test from installing its own appender.
        final Logger logger = (Logger) LogManager.getLogger(SpringTransactionOwners.class);
        final Level level = logger.getLevel();

        int rejected = 0;

        try {
            logger.setLevel(Level.ERROR);
            completer.start();
            for (int round = 0; round < rounds; round++) {
                final SpringTransactionOwners.Owner a = began(new Object(), new Object());
                a.cacheWrite("bulk_race_table");
                a.uncertain();
                final SpringTransactionOwners.Owner b = began(new Object(), new Object());
                b.cacheWrite("bulk_race_table");
                b.uncertain();
                target.set(a);
                started.set(round);

                try {
                    SpringTransactionTracker.confirmSettled(List.of(a.id(), b.id()));
                    assertTrue(b.isCompleted(), "the other supplied transaction is confirmed, round " + round);
                } catch (final IllegalStateException e) {
                    rejected++;
                }

                while (finished.get() < round) {
                    Thread.onSpinWait();
                }

                a.completed();
                b.completed();
            }
        } finally {
            logger.setLevel(level);
            completer.interrupt();
            completer.join(10_000);
        }

        assertNull(completerFailure.get());
        assertEquals(0, rejected, "batches rejected because a supplied transaction completed concurrently");
    }

    // External review: the snapshot tells when the transaction began, when its outcome was first seen unresolved, and what
    // left it unresolved, as a compact description: the reported failure's class and one-line message, truncated, or the
    // unknown outcome Spring reported without an exception; the first failure with an exception wins.
    @Test
    void anUnresolvedTransaction_describesWhenAndWhy() {
        final long before = System.currentTimeMillis();
        final var unknown = began(new Object(), new Object());
        unknown.cacheWrite("diagnosed_table");
        unknown.uncertain();
        final var failed = began(new Object(), new Object());
        failed.cacheWrite("diagnosed_table");
        failed.uncertain(); // the synchronization's unknown outcome comes first
        failed.uncertain(new IllegalStateException("first line\n" + "x".repeat(500)));
        failed.uncertain(new IllegalArgumentException("a later failure"));

        try {
            final var unknownRecord = recordOf(unknown.id());
            assertEquals("unknown outcome", unknownRecord.failure());
            assertTrue(unknownRecord.beganAt().toEpochMilli() >= before);
            assertFalse(unknownRecord.unresolvedSince().isBefore(unknownRecord.beganAt()));

            final String failure = recordOf(failed.id()).failure();
            assertTrue(failure.startsWith("java.lang.IllegalStateException: first line x"), failure);
            assertTrue(failure.endsWith("..."), failure);
            assertEquals("java.lang.IllegalStateException: ".length() + SpringTransactionOwners.MAX_FAILURE_MESSAGE_LENGTH + 3, failure.length());
            assertFalse(failure.contains("\n"));
            assertEquals("java.lang.RuntimeException", SpringTransactionOwners.describe(new RuntimeException()));
            assertEquals("java.lang.RuntimeException", SpringTransactionOwners.describe(new RuntimeException("")));
        } finally {
            unknown.completed();
            failed.completed();
        }
    }

    // External review: no exception object is retained by an owner or its snapshot: one can retain application objects
    // through its cause or fields for as long as the transaction stays unresolved.
    @Test
    void anUnresolvedTransaction_retainsNoException() {
        for (final java.lang.reflect.Field field : SpringTransactionOwners.Owner.class.getDeclaredFields()) {
            assertFalse(Throwable.class.isAssignableFrom(field.getType()), field.toString());
        }

        for (final java.lang.reflect.RecordComponent component : SpringTransactionTracker.UnresolvedTransaction.class.getRecordComponents()) {
            assertFalse(Throwable.class.isAssignableFrom(component.getType()), component.toString());
        }
    }

    // External review: an owner is deciding once Spring has ended its transaction's execution, also when no report came,
    // so work no longer joins its connection.
    @Test
    void anOwner_isDecidingOnceTheExecutionEndedWithoutAReport() {
        final var ended = new java.util.concurrent.atomic.AtomicBoolean();
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), ended::get, "");

        assertFalse(owner.isDeciding());
        ended.set(true);
        assertTrue(owner.isDeciding());
        assertFalse(owner.isCompleted(), "no clean report");
    }

    @Test
    void failedNestedBeginDoesNotPromoteAPendingSavepoint() {
        final var tracker = new SpringTransactionTracker();
        final var holder = new ConnectionHolder(mock(Connection.class), true);
        final var transaction = transactionObject(holder);
        final var outer = newStatus(transaction, true);
        final var nested = new DefaultTransactionStatus("nested", transaction, false, false, true, false, false, null) {
            @Override
            public boolean hasSavepoint() {
                throw new AssertionError("the begin failed, its savepoint cannot be used");
            }
        };
        tracker.afterBegin(outer, null);
        final var owner = SpringTransactionOwners.of(holder);

        TransactionSynchronizationManager.initSynchronization();
        try {
            tracker.beforeBegin(nested);
            final var observer = TransactionSynchronizationManager.getSynchronizations().getFirst();
            observer.savepoint(new Object());
            assertEquals(1, owner.activeUnsynchronizedNestedEntries().size());

            tracker.afterBegin(nested, new IllegalStateException("begin failed"));
            assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
            assertFalse(owner.isDeciding());
            observer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            tracker.afterRollback(outer, null);
        }
    }

    @Test
    void failedNestedCommitLeavesItsActionsToTheEnclosingTransaction() {
        final var tracker = new SpringTransactionTracker();
        final var holder = new ConnectionHolder(mock(Connection.class), true);
        final var transaction = transactionObject(holder);
        final var outer = newStatus(transaction, true);
        final Object held = new Object();
        final var nested = new DefaultTransactionStatus("nested", transaction, false, false, true, false, false, null) {
            @Override
            public boolean hasSavepoint() {
                return true;
            }

            @Override
            protected Object getSavepoint() {
                return held;
            }
        };
        final List<String> calls = new ArrayList<>();
        final Object source = new Object();

        TransactionSynchronizationManager.initSynchronization();
        try {
            tracker.afterBegin(outer, null);
            final var actions = (JdbcUtil.SpringRollbackActions) SpringTransactionOwners.of(holder).synchronization();
            assertTrue(JdbcUtil.SpringRollbackActions.register(source, () -> calls.add("outer")));
            tracker.beforeBegin(nested);
            actions.savepoint(held);
            tracker.afterBegin(nested, null);
            assertTrue(JdbcUtil.SpringRollbackActions.register(source, () -> calls.add("inner")));

            // Spring's last report about a scope whose savepoint release failed.
            tracker.afterCommit(nested, new TransactionSystemException("release failed"));
            assertTrue(calls.isEmpty());
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("inner", "outer"), calls);
        } finally {
            tracker.afterRollback(outer, null);
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @ParameterizedTest(name = "Spring synchronization active={0}")
    @ValueSource(booleans = { false, true })
    void participantLogsAreVisitedOnlyWhileALocalScopeNeedsThem(final boolean synchronizedOwner) {
        final var tracker = new SpringTransactionTracker();
        final DataSource source = mock(DataSource.class);
        final var holder = new ConnectionHolder(mock(Connection.class), true);
        final var status = newStatus(transactionObject(holder), true);
        final List<RollbackActionLog> logs = new ArrayList<>();

        TransactionSynchronizationManager.bindResource(source, holder);
        if (synchronizedOwner) {
            TransactionSynchronizationManager.initSynchronization();
        }
        try {
            tracker.afterBegin(status, null);
            final var owner = SpringTransactionOwners.of(holder);
            final SqlTransaction scope = JdbcUtil.beginTransaction(source);
            try {
                owner.forEachParticipantLog(true, logs::add);
                assertEquals(synchronizedOwner ? 0 : 1, logs.size());
                scope.commit();
            } finally {
                scope.rollbackIfNotCommitted();
            }

            logs.clear();
            owner.forEachParticipantLog(true, logs::add);
            assertTrue(logs.isEmpty());
            assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(source));
        } finally {
            tracker.afterRollback(status, null);
            if (synchronizedOwner) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void nestedBeginWithoutASavepointCallbackStillSeparatesParticipantActions() throws SQLException {
        final var tracker = new SpringTransactionTracker();
        final DataSource ds = mock(DataSource.class);
        final var participant = suspendParticipant(ds, tracker);
        final var owner = SpringTransactionOwners.of(participant.holder);
        final List<String> calls = new ArrayList<>();
        final boolean[] savepointHeld = { true };
        final var nested = new DefaultTransactionStatus("nested", transactionObject(participant.holder), false, false, true, false, false, null) {
            @Override
            public boolean hasSavepoint() {
                return savepointHeld[0];
            }
        };

        TransactionSynchronizationManager.bindResource(ds, participant.holder);
        TransactionSynchronizationManager.initSynchronization();
        try {
            participant.context.addRollbackAction(() -> calls.add("outer"));
            tracker.beforeBegin(nested);
            // A held savepoint was reported only by afterBegin, with no intervening synchronization callback.
            tracker.afterBegin(nested, null);
            assertEquals(List.of(nested), owner.activeUnsynchronizedNestedEntries());
            participant.context.addRollbackAction(() -> calls.add("inner"));

            // A successful rollback to the held savepoint clears it before Spring reports afterRollback.
            savepointHeld[0] = false;
            tracker.afterRollback(nested, null);
            assertEquals(List.of("inner"), calls);
            assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
            owner.forEachParticipantLog(false, log -> log.runNewestFirst(failure -> {
                throw new AssertionError(failure);
            }));
            assertEquals(List.of("inner", "outer"), calls);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.unbindResource(ds);
            tracker.afterRollback(participant.status, null);
            SqlTransaction.CreatedBy.JDBC_UTIL.replace(ds, null);
        }
    }

    @Test
    void aMissingReportDropsOnlyTheEndedParticipantsWhileResumingTheirOwner() throws SQLException {
        final var tracker = new SpringTransactionTracker();
        final var registry = SqlTransaction.CreatedBy.JDBC_UTIL;
        final DataSource ds = mock(DataSource.class);

        try {
            final var outer = suspendParticipant(ds, tracker);
            final var middle = suspendParticipant(ds, tracker);
            final var inner = suspendParticipant(ds, tracker);

            // Simulate a transaction manager that ended a status without notifying its listeners.
            // Lookup has to unlink a stale entry even below a suspended, still-live participant.
            middle.status.setCompleted();
            TransactionSynchronizationManager.bindResource(ds, outer.holder);
            assertSame(outer.context, TransactionContext.getTransaction(ds, registry));
            assertSame(inner.context, registry.current(ds));

            TransactionSynchronizationManager.unbindResource(ds);
            TransactionSynchronizationManager.bindResource(ds, inner.holder);
            assertSame(inner.context, TransactionContext.getTransaction(ds, registry));
            inner.status.setCompleted();
            assertNull(TransactionContext.getTransaction(ds, registry), "a completed holder can still be bound");
            assertSame(outer.context, registry.current(ds), "the suspended owner is the only participant left");

            TransactionSynchronizationManager.unbindResource(ds);
            TransactionSynchronizationManager.bindResource(ds, outer.holder);
            assertSame(outer.context, TransactionContext.getTransaction(ds, registry));
            outer.status.setCompleted();
            assertNull(TransactionContext.getTransaction(ds, registry));
            assertNull(registry.current(ds));
        } finally {
            registry.replace(ds, null);
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
        }
    }

    private record Participant(DefaultTransactionStatus status, ConnectionHolder holder, TransactionContext context) {
    }

    private static Participant suspendParticipant(final DataSource ds, final SpringTransactionTracker tracker) throws SQLException {
        final var holder = new ConnectionHolder(mock(Connection.class), true);
        final var status = newStatus(transactionObject(holder), true);
        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            tracker.afterBegin(status, null);
            final var context = new TransactionContext(ds, holder.getConnection(), IsolationLevel.DEFAULT, SqlTransaction.CreatedBy.JDBC_UTIL, false, true);
            context.enterScope(IsolationLevel.DEFAULT);
            TransactionContext.putTransaction(context);
            return new Participant(status, holder, context);
        } finally {
            TransactionSynchronizationManager.unbindResource(ds);
        }
    }

    // External review (efficiency): the completion check runs for every cache read of a table a pending transaction wrote. It
    // takes no lock while the transaction is in flight, nor once the warning about an unresolved outcome has been logged: it
    // called a synchronized method on every such read, so the readers of the table contended for the owner's monitor. White
    // box, deliberately: a helper thread holds that monitor, the lock the readers used to take, while the check runs on
    // another thread, which must return without waiting for it.
    @Test
    void isCompleted_takesNoLockWhileInFlightOrOnceWarned() throws Exception {
        final var inFlight = began(new Object(), new Object());
        inFlight.cacheWrite("lock_free_table");
        final var alreadyWarned = began(new Object(), new Object());
        alreadyWarned.cacheWrite("lock_free_table");
        alreadyWarned.uncertain(); // logs the warning, once

        try {
            assertFalse(checkWhileLocked(inFlight, inFlight::isCompleted), "in flight");
            assertFalse(checkWhileLocked(alreadyWarned, alreadyWarned::isCompleted), "unresolved, its warning logged already");
        } finally {
            inFlight.completed();
            alreadyWarned.completed();
        }
    }

    /**
     * Runs {@code check} on another thread while a helper thread holds {@code monitor}, failing if the check waits for it.
     * Released in any case, so that a failure leaves no thread blocked.
     */
    private static boolean checkWhileLocked(final Object monitor, final java.util.function.BooleanSupplier check) throws Exception {
        final java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            synchronized (monitor) {
                locked.countDown();

                try {
                    release.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "owner-monitor-holder");
        holder.setDaemon(true);
        holder.start();
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();

        try {
            assertTrue(locked.await(10, java.util.concurrent.TimeUnit.SECONDS), "the helper thread took the monitor");
            final java.util.concurrent.Future<Boolean> result = executor.submit(check::getAsBoolean);

            try {
                return result.get(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (final java.util.concurrent.TimeoutException e) {
                return org.junit.jupiter.api.Assertions.fail("the completion check waited for the owner's lock");
            }
        } finally {
            release.countDown();
            holder.join(10_000);
            executor.shutdownNow();
        }
    }

    // The weak identity maps drop an owner's entries once its holder and its transaction (the status) are garbage-collected,
    // at the next lookup or registration: the registry must not retain an owner per completed transaction.
    @Test
    void theEntriesOfAnOwner_areDroppedOnceItsHolderAndTransactionAreCollected() throws Exception {
        Object holder = new Object();
        Object transaction = new Object();
        final SpringTransactionOwners.Owner owner = began(transaction, holder);

        assertTrue(registryHolds("owners", owner));
        assertTrue(registryHolds("ownersByTransaction", owner));
        assertSame(owner, SpringTransactionOwners.of(holder));
        assertSame(owner, SpringTransactionOwners.ofTransaction(transaction));
        Reference.reachabilityFence(holder);
        Reference.reachabilityFence(transaction);

        final WeakReference<Object> collectedHolder = new WeakReference<>(holder);
        final WeakReference<Object> collectedTransaction = new WeakReference<>(transaction);
        holder = null;
        transaction = null;
        awaitCollected(collectedHolder);
        awaitCollected(collectedTransaction);

        // The cleared keys reach the reference queue asynchronously (the reference handler thread): poll with a bounded wait,
        // each lookup expunging the keys enqueued so far.
        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);

        while ((registryHolds("owners", owner) || registryHolds("ownersByTransaction", owner)) && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(10);
            assertNull(SpringTransactionOwners.of(new Object()));
            assertNull(SpringTransactionOwners.ofTransaction(new Object()));
        }

        assertFalse(registryHolds("owners", owner), "the holder's entry is dropped");
        assertFalse(registryHolds("ownersByTransaction", owner), "the transaction's entry is dropped");
    }

    /** Returns whether the weak identity map in the static field {@code fieldName} has an entry whose value is {@code owner}. */
    private static boolean registryHolds(final String fieldName, final SpringTransactionOwners.Owner owner) throws ReflectiveOperationException {
        final java.lang.reflect.Field registryField = SpringTransactionOwners.class.getDeclaredField(fieldName);
        registryField.setAccessible(true);
        final Object registry = registryField.get(null);
        final java.lang.reflect.Field mapField = registry.getClass().getDeclaredField("map");
        mapField.setAccessible(true);

        return ((java.util.Map<?, ?>) mapField.get(registry)).values().stream().anyMatch(value -> value == owner);
    }

    @Test
    void failedWarningCannotReplaceTheTransactionFailureOrPreventRecovery() {
        final var owner = began(new Object(), new Object());
        final var failures = new java.util.concurrent.atomic.AtomicInteger();
        try {
            owner.cacheWrite("example");
            FailingLogAppender.withLoggerFailingOn(SpringTransactionOwners.class, "no confirmed settlement", failures,
                    () -> owner.uncertain(new SQLException("commit failed")));

            assertEquals(1, failures.get());
            assertEquals("java.sql.SQLException: commit failed", recordOf(owner.id()).failure());
            assertTrue(SpringTransactionTracker.confirmSettled(owner.id()));
        } finally {
            owner.completed();
        }
    }

    @Test
    void exceptionMessageIsReadOutsideTheOwnerMonitorAndCannotBreakCompletion() {
        final var owner = began(new Object(), new Object());
        final var failure = new RuntimeException() {
            @Override
            public String getMessage() {
                assertFalse(Thread.holdsLock(owner));
                throw new IllegalStateException("message unavailable");
            }
        };

        try {
            owner.cacheWrite("example");
            owner.uncertain(failure);
            assertEquals(failure.getClass().getName(), recordOf(owner.id()).failure());
            assertTrue(SpringTransactionTracker.confirmSettled(owner.id()));
        } finally {
            owner.completed();
        }
    }

    @Test
    void completionDuringFailureReportingClearsThePendingTransaction() {
        final var owner = began(new Object(), new Object());
        owner.cacheWrite("item");
        owner.warnIfUnresolved();
        assertFalse(owner.isCompleted());
        final SQLException reported = new SQLException() {
            @Override
            public String getMessage() {
                owner.completed();
                return "the connection closed";
            }
        };

        try {
            owner.uncertain(reported);
            assertTrue(owner.isCompleted());
            assertFalse(owner.needsWarning());
            assertFalse(SpringTransactionTracker.confirmSettled(owner.id()));
        } finally {
            owner.completed();
        }
    }

    @Test
    void aFailureReportedAfterCleanCompletionDoesNotReadExceptionDetails() {
        final var owner = began(new Object(), new Object());
        owner.completed();
        owner.uncertain(new RuntimeException() {
            @Override
            public String getMessage() {
                throw new AssertionError("Late failure after completion");
            }
        });
        assertTrue(owner.isCompleted());
    }

    @Test
    void truncatingADiagnosticDoesNotSplitASupplementaryCharacter() {
        final int limit = SpringTransactionOwners.MAX_FAILURE_MESSAGE_LENGTH;
        final String prefix = "a".repeat(limit - 1);
        final String message = prefix + "\ud83d\ude00" + "x".repeat(1000);

        assertEquals("java.sql.SQLException: " + prefix + "...", SpringTransactionOwners.describe(new SQLException(message)));
    }

    @Test
    void bulkConfirmationUsesOnlyTheIdsItValidated() {
        final var verified = began(new Object(), new Object());
        final var other = began(new Object(), new Object());
        try {
            verified.cacheWrite("example");
            other.cacheWrite("example");
            verified.uncertain();
            other.uncertain();

            // A weakly consistent collection can expose different IDs on a second pass.
            final List<Long> ids = new java.util.AbstractList<>() {
                private boolean first = true;

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Long get(final int index) {
                    java.util.Objects.checkIndex(index, size());
                    if (first) {
                        first = false;
                        return verified.id();
                    }
                    return other.id();
                }
            };

            assertEquals(List.of(verified.id()), SpringTransactionTracker.confirmSettled(ids));
            assertFalse(other.isCompleted());
        } finally {
            verified.completed();
            other.completed();
        }
    }

    // ---- Failure warning diagnostics ----

    private static final String DEADLOCK_FAILURE = "java.sql.SQLException: deadlock detected";

    @Test
    void unknownOutcomeReportedBeforeTheException_stillLogsTheException() {
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final AtomicInteger failureLines = new AtomicInteger();

        try {
            owner.cacheWrite("warned_table");
            FailingLogAppender.withAppender(SpringTransactionOwners.class, DEADLOCK_FAILURE, failureLines, () -> {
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
            assertTrue(recordOf(owner.get().id()).failure().startsWith(TransactionSystemException.class.getName()));
        } finally {
            if (owner.get() != null) {
                owner.get().completed();
            }
        }
    }

    @Test
    void exceptionReportedFirst_isNamedByTheSingleWarning() {
        final var owner = SpringTransactionOwners.began(new Object(), new Object(), () -> false, "tx");
        final AtomicInteger failureLines = new AtomicInteger();

        try {
            owner.cacheWrite("warned_table");
            FailingLogAppender.withAppender(SpringTransactionOwners.class, DEADLOCK_FAILURE, failureLines, () -> {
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

    @Test
    void ofTransaction_returnsNullForNullExecution() {
        assertNull(SpringTransactionOwners.ofTransaction(null));
    }

    @Test
    void forEachParticipantLog_invokesParticipantAfterClearedSyncWeakRefAndGuardsNullReservation() throws Exception {
        // 1. Owner.forEachParticipantLog still invokes participant logs when synchronization is a cleared WeakReference.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:owners_weak_ref_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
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
        Reference.reachabilityFence(clearedScope);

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
        Reference.reachabilityFence(liveScope);
    }

    @Test
    void unsynchronizedNestedTracking_ignoresNullScopeAndPrunesClearedReservations() throws Exception {
        final var owner = new SpringTransactionOwners.Owner(() -> false, "cleared-reservation");
        owner.addUnsynchronizedNestedScope(null);
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());

        final Object scope1 = new Object();
        final Object scope2 = new Object();
        final var res1 = new RollbackActionLog.SavepointReservation(scope1);
        final var res2 = new RollbackActionLog.SavepointReservation(scope2);
        owner.addUnsynchronizedPendingReservation(res1);
        owner.addUnsynchronizedPendingReservation(res2);

        final var entriesField = SpringTransactionOwners.Owner.class.getDeclaredField("unsynchronizedNestedEntries");
        entriesField.setAccessible(true);
        final List<?> entries = (List<?>) entriesField.get(owner);
        final var resRefField = entries.get(0).getClass().getDeclaredField("reservationRef");
        resRefField.setAccessible(true);

        // Clear the first reservation's WeakReference and invoke removeUnsynchronizedNestedScope (hits matchesScope with null reservation).
        ((WeakReference<?>) resRefField.get(entries.get(0))).clear();
        owner.removeUnsynchronizedNestedScope(new Object());
        assertEquals(List.of(res2), owner.activeUnsynchronizedNestedEntries());

        // Clear the remaining reservation's WeakReference and read activeUnsynchronizedNestedEntries (hits null reservation in read path).
        final List<?> remaining = (List<?>) entriesField.get(owner);
        ((WeakReference<?>) resRefField.get(remaining.get(0))).clear();
        assertTrue(owner.activeUnsynchronizedNestedEntries().isEmpty());
        Reference.reachabilityFence(scope1);
        Reference.reachabilityFence(scope2);
    }

    @Test
    void activeOwnerWithCacheWrite_isNotCountedAsUnresolved() {
        final var active = began(new Object(), new Object());
        final var unresolved = began(new Object(), new Object());
        try {
            active.cacheWrite("active_count_table");
            unresolved.cacheWrite("unresolved_count_table");
            unresolved.uncertain();

            assertFalse(active.isBlockingUnresolved());
            assertTrue(unresolved.isBlockingUnresolved());
            final int countWithActive = SpringTransactionOwners.unresolvedTransactionCount();
            assertTrue(countWithActive >= 1);

            active.completed();
            assertEquals(countWithActive, SpringTransactionOwners.unresolvedTransactionCount(),
                    "completing an active owner must not change the unresolved transaction count");
        } finally {
            active.completed();
            unresolved.completed();
        }
    }

    @Test
    void concurrentWarnIfUnresolved_logsOnlyOnceWhenAnotherThreadAlreadyWarned() throws Exception {
        final var ended = new java.util.concurrent.atomic.AtomicBoolean(false);
        final var owner = new SpringTransactionOwners.Owner(ended::get, "concurrent-warn");
        final AtomicInteger warnings = new AtomicInteger();
        final var monitorAcquired = new java.util.concurrent.CountDownLatch(1);
        final var waiterStarted = new java.util.concurrent.CountDownLatch(1);

        try {
            owner.cacheWrite("concurrent_warn_table");
            ended.set(true);

            FailingLogAppender.withAppender(SpringTransactionOwners.class, "has no confirmed settlement", warnings, () -> {
            }, () -> {
                final Thread waiter = new Thread(() -> {
                    waiterStarted.countDown();
                    owner.warnIfUnresolved();
                }, "owner-warn-waiter");
                waiter.setDaemon(true);
                synchronized (owner) {
                    monitorAcquired.countDown();
                    waiter.start();
                    try {
                        assertTrue(waiterStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                        while (waiter.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.yield();
                        }
                        assertEquals(Thread.State.BLOCKED, waiter.getState(), "waiter should block after passing outer warned check");
                        owner.warnIfUnresolved();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                try {
                    waiter.join(5_000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                assertFalse(waiter.isAlive());
            });

            assertEquals(1, warnings.get());
        } finally {
            owner.completed();
        }
    }

    @Test
    void truncatingADiagnosticKeepsUnpairedHighSurrogateAtTheLimit() {
        final int limit = SpringTransactionOwners.MAX_FAILURE_MESSAGE_LENGTH;
        final String prefix = "a".repeat(limit - 1) + "\ud83d";
        final String message = prefix + "x".repeat(50);

        assertEquals("java.sql.SQLException: " + prefix + "...", SpringTransactionOwners.describe(new SQLException(message)));
    }

    /** Records a tracked transaction that is never reported ended by its status, with no name. */
    private static SpringTransactionOwners.Owner began(final Object transaction, final Object holder) {
        return SpringTransactionOwners.began(transaction, holder, () -> false, "");
    }

    /** Returns whether {@link SpringTransactionTracker#unresolvedTransactions()} lists {@code id}: the registry is process-wide. */
    private static boolean isListed(final long id) {
        return SpringTransactionTracker.unresolvedTransactions().stream().anyMatch(record -> record.id() == id);
    }

    private static SpringTransactionTracker.UnresolvedTransaction recordOf(final long id) {
        return SpringTransactionTracker.unresolvedTransactions().stream().filter(record -> record.id() == id).findFirst().orElseThrow();
    }

    private static void awaitCollected(final WeakReference<?> reference) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && reference.get() != null; attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertNull(reference.get(), "not garbage collected");
    }

    private static DefaultTransactionStatus newStatus(final Object transaction, final boolean newTransaction) {
        return new DefaultTransactionStatus(null, transaction, newTransaction, newTransaction, false, false, false, null);
    }

    /** A transaction object exposing {@code holder}, as DataSourceTransactionManager's does. */
    private static JdbcTransactionObjectSupport transactionObject(final ConnectionHolder holder) {
        final JdbcTransactionObjectSupport transactionObject = new JdbcTransactionObjectSupport() {
            @Override
            public boolean isRollbackOnly() {
                return false;
            }
        };

        transactionObject.setConnectionHolder(holder);

        return transactionObject;
    }

    /** A holder with a connection handle of its own, as a JPA transaction manager binds. */
    private static ConnectionHolder ownHandleHolder() {
        return new ConnectionHolder((ConnectionHandle) () -> {
            throw new UnsupportedOperationException("not used");
        });
    }

    /** A connection holder that a transaction manager reuses, as it does one bound before its transaction. */
    private static final class ReusableHolder extends ConnectionHolder {
        ReusableHolder(final Connection connection) {
            super(connection, true);
        }

        void reuse() {
            setTransactionActive(true);
        }
    }
}
