package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;

import java.lang.ref.Reference;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.AbstractTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcUtil.SpringRollbackActions;
import com.landawn.abacus.jdbc.SpringTransactionOwners.Owner;

class SpringRollbackActionsTest extends TestBase {
    private final Owner owner = new Owner(() -> false, "outer");
    private final Object source = new Object();
    private final List<String> calls = new ArrayList<>();
    private SpringRollbackActions actions;

    @BeforeEach
    void startSynchronization() {
        TransactionSynchronizationManager.initSynchronization();
        actions = SpringRollbackActions.registerFirst(owner);
    }

    @AfterEach
    void clearSynchronization() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void nestedActionsWaitForTheOutcomeOfTheHeldSavepoint(final boolean rolledBack) {
        final Object held = new Object();
        final Object manual = new Object();
        final AbstractTransactionStatus scope = holding(held);
        onRollback("outer");
        SpringRollbackActions.preparingNestedScope(owner, scope);
        actions.savepoint(held);
        onRollback("before manual");
        actions.savepoint(manual);
        onRollback("after manual");
        SpringRollbackActions.nestedScopeStarted(owner, scope, true);

        actions.savepointRollback(manual);
        assertEquals(List.of("after manual"), calls);
        if (rolledBack) {
            actions.savepointRollback(held);
            assertEquals(List.of("after manual"), calls);
            actions.nestedScopeRolledBack(scope);
            assertEquals(List.of("after manual", "before manual"), calls);
        } else {
            actions.nestedScopeCompleted(scope);
            assertEquals(List.of("after manual"), calls);
        }

        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("after manual", "before manual", "outer"), calls);
    }

    @Test
    void nestedRollbackDefersAWarningErrorUntilCompletion() {
        final Object held = new Object();
        final var scope = holding(held);
        final var actionFailure = new IllegalStateException("ID setter");
        onRollback("outer");
        SpringRollbackActions.preparingNestedScope(owner, scope);
        actions.savepoint(held);
        onRollback("first");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw actionFailure;
        }));
        SpringRollbackActions.nestedScopeStarted(owner, scope, true);
        actions.savepointRollback(held);

        final AtomicInteger warnings = new AtomicInteger();
        final var diagnostic = new AssertionError("warning");
        FailingLogAppender.withLoggerThrowingErrorOn(JdbcUtil.class, "rolled back to a savepoint", warnings, () -> diagnostic,
                () -> actions.nestedScopeRolledBack(scope));

        assertEquals(1, warnings.get());
        assertEquals(List.of("first"), calls);
        assertSame(diagnostic, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
        assertEquals(List.of(actionFailure), List.of(diagnostic.getSuppressed()));
        assertEquals(List.of("first", "outer"), calls);
    }

    @Test
    void anUnrecognizedHeldSavepointLeavesManualSavepointsIndependent() {
        final Object first = new Object();
        final var scope = holding(new Object());
        SpringRollbackActions.preparingNestedScope(owner, scope);
        actions.savepoint(first);
        onRollback("first");
        actions.savepoint(new Object());
        onRollback("second");
        SpringRollbackActions.nestedScopeStarted(owner, scope, true);

        actions.nestedScopeRolledBack(scope);
        assertTrue(calls.isEmpty());
        actions.savepointRollback(first);
        assertEquals(List.of("second", "first"), calls);
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
    }

    @Test
    void abandonedNestedBeginsCancelReservationsOnCompletion() {
        final var participant = new Owner(() -> false, "participant");
        final Object scope = new Object();
        SpringRollbackActions.preparingNestedScope(participant, scope);
        actions.savepoint(new Object());
        actions.savepoint(new Object());
        final List<Object> pending = participant.activeUnsynchronizedNestedEntries();
        assertEquals(2, pending.size());

        onRollback("outer");
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("outer"), calls);
        assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
        for (final Object entry : pending) {
            assertTrue(((RollbackActionLog.SavepointReservation) entry).isObsolete());
        }
    }

    @Test
    void nextSavepointCancelsAnAbandonedNestedBeginBeforeRecordingNewWork() throws ReflectiveOperationException {
        final var participant = new Owner(() -> false, "participant");
        final Object scope = new Object();
        SpringRollbackActions.preparingNestedScope(participant, scope);
        actions.savepoint(new Object());
        final var reservation = (RollbackActionLog.SavepointReservation) participant.activeUnsynchronizedNestedEntries().getFirst();
        assertFalse(reservation.isObsolete());

        pendingScope().clear();
        final Object manual = new Object();
        actions.savepoint(manual);
        assertTrue(reservation.isObsolete());
        assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
        onRollback("manual");
        actions.savepointRollback(manual);
        assertEquals(List.of("manual"), calls);
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        Reference.reachabilityFence(scope);
    }

    @Test
    void abandonedEnclosingBeginDoesNotReserveTheLiveInnerSavepoint() throws ReflectiveOperationException {
        final var participant = new Owner(() -> false, "participant");
        final Object outer = new Object();
        final Object inner = new Object();
        SpringRollbackActions.preparingNestedScope(participant, outer);
        final Reference<?> enclosing = pendingScope();
        SpringRollbackActions.preparingNestedScope(participant, inner);
        enclosing.clear();
        actions.savepoint(new Object());

        assertEquals(1, participant.activeUnsynchronizedNestedEntries().size());
        SpringRollbackActions.nestedScopeStarted(participant, inner, true);
        actions.savepoint(new Object());
        assertEquals(List.of(inner), participant.activeUnsynchronizedNestedEntries());
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        Reference.reachabilityFence(outer);
    }

    // Clear just the weak scope reference to simulate collection at a known point in the begin callbacks.
    private Reference<?> pendingScope() throws ReflectiveOperationException {
        final var head = SpringRollbackActions.class.getDeclaredField("nestedBegin");
        head.setAccessible(true);
        final Object begin = head.get(actions);
        final var scope = begin.getClass().getDeclaredField("scope");
        scope.setAccessible(true);
        return (Reference<?>) scope.get(begin);
    }

    @Test
    void nestedParticipantKeepsOnlyItsOwnConfirmedScopeWhenBeginsOverlap() {
        final var participant = new Owner(() -> false, "participant");
        final Object outer = new Object();
        final Object inner = new Object();
        SpringRollbackActions.preparingNestedScope(participant, outer);
        actions.savepoint(new Object());
        SpringRollbackActions.preparingNestedScope(participant, inner);
        actions.savepoint(new Object());

        SpringRollbackActions.nestedScopeStarted(participant, inner, true);
        final List<Object> entries = participant.activeUnsynchronizedNestedEntries();
        assertEquals(2, entries.size());
        assertSame(inner, entries.getLast());
        SpringRollbackActions.nestedScopeStarted(participant, outer, true);
        assertEquals(List.of(outer, inner), participant.activeUnsynchronizedNestedEntries());
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
    }

    @Test
    void finishingAnEnclosingBeginDiscardsUnfinishedInnerReservations() {
        final var participant = new Owner(() -> false, "participant");
        final Object outer = new Object();
        final Object inner = new Object();
        SpringRollbackActions.preparingNestedScope(participant, outer);
        SpringRollbackActions.preparingNestedScope(participant, inner);
        actions.savepoint(new Object());
        assertEquals(2, participant.activeUnsynchronizedNestedEntries().size());

        SpringRollbackActions.nestedScopeStarted(participant, outer, false);
        assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
        SpringRollbackActions.nestedScopeStarted(participant, inner, true);
        assertEquals(List.of(inner), participant.activeUnsynchronizedNestedEntries());
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
    }

    @Test
    void failedSavepointDiscardStillCancelsTheOtherOwnersReservation() {
        actions.suspend();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
        final var observer = SpringRollbackActions.registerFirst(new Owner(() -> false, "observer"));
        final var participant = new Owner(() -> false, "participant");
        final Object outer = new Object();
        final Object inner = new Object();
        final var discardFailure = new IllegalStateException("discard");
        final var cancelFailure = new IllegalArgumentException("cancel");

        SpringRollbackActions.preparingNestedScope(owner, outer);
        SpringRollbackActions.preparingNestedScope(participant, inner);
        // An aborted begin must release both the suspended owner's mark and the local participant's reservation.
        try (var marks = mockConstruction(RollbackActionLog.SavepointMark.class, (mark, context) -> doThrow(discardFailure).when(mark).discard())) {
            observer.savepoint(new Object());
        }
        final var reservation = (RollbackActionLog.SavepointReservation) participant.activeUnsynchronizedNestedEntries().getFirst();
        reservation.onCancellation(() -> {
            calls.add("cancel");
            throw cancelFailure;
        });

        assertSame(discardFailure, assertThrows(IllegalStateException.class, () -> SpringRollbackActions.nestedScopeStarted(owner, outer, false)));
        assertEquals(List.of(cancelFailure), List.of(discardFailure.getSuppressed()));
        assertTrue(reservation.isObsolete());
        assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
        observer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        resumeOuterTransaction();
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("cancel"), calls);
        Reference.reachabilityFence(inner);
    }

    @Test
    void cancelledReservationsDetachBeforeCallbacksAndRetainBothFailures() {
        final var participant = new Owner(() -> false, "participant");
        final Object scope = new Object();
        SpringRollbackActions.preparingNestedScope(participant, scope);
        actions.savepoint(new Object());
        actions.savepoint(new Object());
        final List<Object> pending = participant.activeUnsynchronizedNestedEntries();
        assertEquals(2, pending.size());
        final var earlier = (RollbackActionLog.SavepointReservation) pending.getFirst();
        final var later = (RollbackActionLog.SavepointReservation) pending.getLast();
        final var latestFailure = new IllegalStateException("latest reservation");
        final var earlierFailure = new IllegalArgumentException("earlier reservation");
        later.onCancellation(() -> {
            assertTrue(participant.activeUnsynchronizedNestedEntries().isEmpty());
            calls.add("later");
            throw latestFailure;
        });
        earlier.onCancellation(() -> {
            calls.add("earlier");
            throw earlierFailure;
        });
        earlier.onCancellation(() -> calls.add("last callback"));

        assertSame(latestFailure, assertThrows(IllegalStateException.class, () -> SpringRollbackActions.nestedScopeStarted(participant, scope, false)));
        assertEquals(List.of(earlierFailure), List.of(latestFailure.getSuppressed()));
        assertTrue(earlier.isObsolete());
        assertTrue(later.isObsolete());
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("later", "earlier", "last callback"), calls);
    }

    @Test
    void onlyAnActualCompletingSynchronizationReportsCompletion() {
        assertFalse(JdbcUtil.hasSpringSynchronizationCompletionStarted(null));
        assertFalse(JdbcUtil.hasSpringSynchronizationCompletionStarted(new TransactionSynchronization() {
        }));
        assertFalse(JdbcUtil.hasSpringSynchronizationCompletionStarted(actions));

        actions.afterCommit();
        assertTrue(JdbcUtil.hasSpringSynchronizationCompletionStarted(actions));
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertTrue(JdbcUtil.hasSpringSynchronizationCompletionStarted(actions));
    }

    @Test
    void missingCallbacksAndNullSavepointsDoNotConsumeOuterActions() {
        final Object scope = new Object();
        actions.nestedScopeRolledBack(scope);
        actions.nestedScopeCompleted(scope);
        onRollback("outer");
        SpringRollbackActions.preparingNestedScope(owner, scope);
        actions.savepoint(null);
        actions.savepointRollback(null);
        SpringRollbackActions.nestedScopeStarted(owner, scope, true);
        actions.nestedScopeRolledBack(scope);
        actions.savepointRollback(new Object());

        assertTrue(calls.isEmpty());
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("outer"), calls);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void commitActionsRunOnceAndReportErrorsAfterAllCallbacks(final boolean afterCommitInvoked) {
        final AssertionError first = new AssertionError("first");
        final AssertionError second = new AssertionError("second");
        final Object key = new Object();
        assertTrue(SpringRollbackActions.registerCommitAction(source, key, () -> {
            calls.add("first");
            throw first;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, key, () -> calls.add("duplicate")));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            calls.add("second");
            throw second;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));
        onRollback("rollback");

        if (afterCommitInvoked) {
            actions.afterCommit();
            assertEquals(List.of("first", "second", "last"), calls);
        }

        assertSame(first, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
        assertEquals(List.of(second), List.of(first.getSuppressed()));
        assertEquals(List.of("first", "second", "last"), calls);
        assertTrue(owner.isDeciding());
        assertFalse(SpringRollbackActions.register(source, () -> calls.add("late rollback")));
        assertFalse(SpringRollbackActions.registerCommitAction(source, key, () -> calls.add("late commit")));
    }

    @Test
    void suspendedOwnerReceivesOnlyItsHeldSavepointsFromTheObservingTransaction() {
        onRollback("outer");
        actions.suspend();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
        final var observer = SpringRollbackActions.registerFirst(new Owner(() -> false, "observer"));
        final Object held = new Object();
        final var outer = holding(held);
        final Object inner = new Object();

        SpringRollbackActions.preparingNestedScope(owner, outer);
        observer.savepoint(held);
        observer.savepoint(new Object());
        SpringRollbackActions.preparingNestedScope(owner, inner);
        observer.savepoint(new Object());
        SpringRollbackActions.nestedScopeStarted(owner, inner, true);
        SpringRollbackActions.nestedScopeStarted(owner, outer, true);
        onRollback("observer");
        observer.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("observer"), calls);

        resumeOuterTransaction();
        onRollback("inner");
        actions.nestedScopeRolledBack(inner);
        assertEquals(List.of("observer", "inner"), calls);
        onRollback("after inner");
        actions.nestedScopeRolledBack(outer);
        assertEquals(List.of("observer", "inner", "after inner"), calls);
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("observer", "inner", "after inner", "outer"), calls);
    }

    @Test
    void registerFirstPromotesAnExistingSynchronizationWithoutDuplicatingIt() {
        final TransactionSynchronization earlier = new TransactionSynchronization() {
            @Override
            public int getOrder() {
                return actions.getOrder();
            }
        };
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.registerSynchronization(earlier);
        TransactionSynchronizationManager.registerSynchronization(actions);

        assertSame(actions, SpringRollbackActions.registerFirst(owner));
        assertEquals(List.of(actions, earlier), TransactionSynchronizationManager.getSynchronizations());
    }

    @Test
    void nonFatalSavepointAndRollbackFailuresLeaveOlderActionsRunnable() {
        onRollback("outer");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw new IllegalStateException("outer failure");
        }));
        final Object savepoint = new Object();
        actions.savepoint(savepoint);
        onRollback("inner");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw new IllegalStateException("inner failure");
        }));

        actions.savepointRollback(savepoint);
        assertEquals(List.of("inner"), calls);
        actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(List.of("inner", "outer"), calls);
    }

    @Test
    void nonFatalCommitFailureDoesNotSkipOrRepeatRemainingCallbacks() {
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            calls.add("first");
            throw new IllegalStateException("failed callback");
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("second")));

        actions.afterCommit();
        assertEquals(List.of("first", "second"), calls);
        actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertEquals(List.of("first", "second"), calls);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void warningFailureCannotSkipCacheInvalidationsOrReplaceACommitActionError(final boolean committed) {
        final IllegalStateException action = new IllegalStateException("first invalidation");
        final AssertionError diagnostic = new AssertionError("failed appender");
        final AssertionError later = new AssertionError("later invalidation");
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            throw action;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            calls.add("second");
            throw later;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

        try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
            util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
            if (committed) {
                actions.afterCommit(); // Spring does not catch failures here and would skip later synchronizations.
            }
            final int status = committed ? TransactionSynchronization.STATUS_COMMITTED : TransactionSynchronization.STATUS_UNKNOWN;
            assertSame(later, assertThrows(AssertionError.class, () -> actions.afterCompletion(status)));
        }

        assertEquals(List.of("second", "last"), calls);
        assertEquals(List.of(diagnostic), List.of(later.getSuppressed()));
        assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void warningFailureAfterMarkingRollbackOnlyIsReportedAsAnActionFailure() {
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final IllegalStateException action = new IllegalStateException("ID setter");
        final AssertionError diagnostic = new AssertionError("failed appender");
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            onRollback("remaining");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw action;
            }));
            try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
                // A thrown failure here means the holder was not marked. A returned error is propagated after scope cleanup.
                assertSame(diagnostic, SpringRollbackActions.markRollbackOnly(source));
            }
            assertTrue(holder.isRollbackOnly());
            assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("remaining"), calls);
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void manualSavepointWarningFailureIsDeferredUntilAfterTheActualRollback() {
        final Object savepoint = new Object();
        final IllegalStateException action = new IllegalStateException("ID setter");
        final AssertionError diagnostic = new AssertionError("failed appender");
        onRollback("outer");
        actions.savepoint(savepoint);
        onRollback("inner");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw action;
        }));

        try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
            util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(diagnostic);
            // Spring dispatches this callback before asking the driver to roll back the savepoint.
            actions.savepointRollback(savepoint);
        }
        assertEquals(List.of("inner"), calls);
        assertSame(diagnostic, assertThrows(AssertionError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
        assertEquals(List.of("inner", "outer"), calls);
        assertEquals(List.of(action), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void unknownOutcomeRunsCommitCallbacksAndOnlyRollsBackMarkedResources() {
        final Object other = new Object();
        final Object unbound = new Object();
        final ConnectionHolder marked = new ConnectionHolder(mock(Connection.class));
        marked.setRollbackOnly();
        TransactionSynchronizationManager.bindResource(source, marked);
        TransactionSynchronizationManager.bindResource(other, new ConnectionHolder(mock(Connection.class)));
        try {
            onRollback("first");
            assertTrue(SpringRollbackActions.register(other, () -> calls.add("unmarked")));
            assertTrue(SpringRollbackActions.register(unbound, () -> calls.add("unbound")));
            onRollback("second");
            assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("commit")));

            actions.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);

            assertEquals(List.of("commit", "second", "first"), calls);
            assertFalse(SpringRollbackActions.register(source, () -> calls.add("late")));
        } finally {
            TransactionSynchronizationManager.unbindResource(other);
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void markingRollbackOnlyReportsOnlyErrorsAndRunsRemainingActions() {
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final AssertionError failure = new AssertionError("rollback callback");
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            onRollback("last");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw failure;
            }));
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw new IllegalStateException("non-fatal callback");
            }));

            assertSame(failure, SpringRollbackActions.markRollbackOnly(source));
            assertTrue(holder.isRollbackOnly());
            assertEquals(List.of("last"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("last"), calls);
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void failureToCompleteTheOwnerDoesNotSkipCallbacksOrHideAFatalCallbackFailure() {
        final var failingOwner = mock(Owner.class);
        final var ownerFailure = new IllegalStateException("owner completion");
        final var callbackFailure = new StackOverflowError("commit callback");
        doThrow(ownerFailure).when(failingOwner).completed();
        assertSame(actions, SpringRollbackActions.registerFirst(failingOwner));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            throw callbackFailure;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

        assertSame(callbackFailure, assertThrows(StackOverflowError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
        assertEquals(List.of(ownerFailure), List.of(callbackFailure.getSuppressed()));
        assertEquals(List.of("last"), calls);
    }

    @Test
    void commitReportsTheFirstVmErrorAfterRunningAllCallbacks() {
        final var ordinary = new AssertionError("first action");
        final var fatal = new InternalError("second action");
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            throw ordinary;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> {
            throw fatal;
        }));
        assertTrue(SpringRollbackActions.registerCommitAction(source, null, () -> calls.add("last")));

        actions.afterCommit();
        assertEquals(List.of("last"), calls);
        assertSame(fatal, assertThrows(InternalError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_COMMITTED)));
        assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()));
    }

    @Test
    void rollbackOnlyMarkReportsTheFirstVmErrorAfterRunningAllCallbacks() {
        final var ordinary = new AssertionError("first undo");
        final var fatal = new InternalError("second undo");
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            onRollback("last");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw fatal;
            }));
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw ordinary;
            }));

            assertSame(fatal, SpringRollbackActions.markRollbackOnly(source));
            assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()));
            assertTrue(holder.isRollbackOnly());
            assertEquals(List.of("last"), calls);
            actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertEquals(List.of("last"), calls);
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void rollbackDefersVmErrorUntilCompletionEvenAtASavepoint(final boolean savepoint) {
        final var fatal = new InternalError("rollback action");
        final Object point = new Object();
        if (savepoint) {
            actions.savepoint(point);
        }
        onRollback("last");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw fatal;
        }));

        if (savepoint) {
            actions.savepointRollback(point);
            assertEquals(List.of("last"), calls);
        }
        assertSame(fatal, assertThrows(InternalError.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)));
        assertEquals(List.of("last"), calls);
    }

    @ParameterizedTest
    @ValueSource(strings = { "rolledBack", "unknownOutcome", "manualSavepoint", "nestedScope" })
    void rollbackPropagatesAnOrdinaryActionErrorAfterTheRemainingActions(final String path) {
        final var failure = new AssertionError("ID setter");
        final Object held = new Object();
        final var scope = holding(held);
        final boolean unknownOutcome = "unknownOutcome".equals(path);
        if (unknownOutcome) {
            // An unknown outcome undoes only the work on a connection marked rollback-only.
            final ConnectionHolder marked = new ConnectionHolder(mock(Connection.class), true);
            marked.setRollbackOnly();
            TransactionSynchronizationManager.bindResource(source, marked);
        }
        try {
            onRollback("outer");
            if ("nestedScope".equals(path)) {
                SpringRollbackActions.preparingNestedScope(owner, scope);
            }
            if (path.endsWith("Savepoint") || "nestedScope".equals(path)) {
                actions.savepoint(held);
            }
            onRollback("first");
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw failure;
            }));
            assertTrue(SpringRollbackActions.register(source, () -> {
                throw new IllegalStateException("logged only");
            }));
            onRollback("last");

            if ("manualSavepoint".equals(path)) {
                // Returns normally: Spring rolls the database back to the savepoint only after this callback.
                actions.savepointRollback(held);
                assertEquals(List.of("last", "first"), calls);
            } else if ("nestedScope".equals(path)) {
                SpringRollbackActions.nestedScopeStarted(owner, scope, true);
                actions.savepointRollback(held);
                assertTrue(calls.isEmpty());
                actions.nestedScopeRolledBack(scope);
                assertEquals(List.of("last", "first"), calls);
            }

            final int status = unknownOutcome ? TransactionSynchronization.STATUS_UNKNOWN : TransactionSynchronization.STATUS_ROLLED_BACK;
            assertSame(failure, assertThrows(AssertionError.class, () -> actions.afterCompletion(status)));
            assertEquals(0, failure.getSuppressed().length);
            assertEquals(List.of("last", "first", "outer"), calls);
        } finally {
            if (unknownOutcome) {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void theFirstOrdinaryRollbackActionErrorIsPrimaryUnlessAVmErrorFollows(final boolean fatalLater) {
        final var first = new AssertionError("newest undo");
        final Error later = fatalLater ? new InternalError("oldest undo") : new NoClassDefFoundError("oldest undo");
        final Object point = new Object();
        assertTrue(SpringRollbackActions.register(source, () -> {
            calls.add("oldest");
            throw later;
        }));
        actions.savepoint(point);
        onRollback("middle");
        assertTrue(SpringRollbackActions.register(source, () -> {
            throw first;
        }));

        actions.savepointRollback(point);
        assertEquals(List.of("middle"), calls);

        final Error thrown = assertThrows(Error.class, () -> actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        assertEquals(List.of("middle", "oldest"), calls);
        if (fatalLater) {
            assertSame(later, thrown);
            assertEquals(List.of(first), List.of(later.getSuppressed()));
        } else {
            assertSame(first, thrown);
            assertEquals(List.of(later), List.of(first.getSuppressed()));
        }
    }

    @Test
    void unsynchronizedNestedRollbackThrowsAnOrdinaryActionErrorAfterTheRemainingActions() {
        final var log = new RollbackActionLog();
        final Object nested = new Object();
        final var failure = new AssertionError("ID setter");
        log.add(() -> calls.add("outer"));
        log.mark(nested);
        log.add(() -> calls.add("first"));
        log.add(() -> {
            throw failure;
        });
        log.add(() -> {
            throw new IllegalStateException("logged only");
        });
        log.add(() -> calls.add("last"));

        // SYNCHRONIZATION_NEVER: reported from afterRollback, once the database savepoint rollback succeeded.
        assertSame(failure, assertThrows(AssertionError.class, () -> log.completeNestedRollback(nested, JdbcUtil.SpringRollbackActions::logSavepointFailure)));
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(List.of("last", "first"), calls);
    }

    private void resumeOuterTransaction() {
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.registerSynchronization(actions);
        actions.resume();
    }

    private void onRollback(final String action) {
        assertTrue(SpringRollbackActions.register(source, () -> calls.add(action)));
    }

    private static AbstractTransactionStatus holding(final Object savepoint) {
        return new AbstractTransactionStatus() {
            @Override
            public boolean isNewTransaction() {
                return false;
            }

            @Override
            protected Object getSavepoint() {
                return savepoint;
            }
        };
    }
}
