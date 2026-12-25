package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;

class RollbackActionLogTest extends TestBase {

    private static final List<String> KEY_ID_PROPS = Arrays.asList("orderId", "lineNum");
    private static final BeanInfo KEY_INFO = ParserUtil.getBeanInfo(Key.class);

    @Test
    void addRejectsMissingActionsBeforeChangingTheLog() {
        final RollbackActionLog log = new RollbackActionLog();
        assertThrows(IllegalArgumentException.class, () -> log.add(null));
        assertThrows(IllegalArgumentException.class, () -> log.add("tag", null));
        assertEquals(0, log.size());
    }

    @Test
    void reportingFailuresDoNotSkipOlderActions() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<Integer> restored = new ArrayList<>();
        final RuntimeException actionFailure = new IllegalArgumentException("restore");
        final RuntimeException reportFailure = new IllegalStateException("report");
        log.add(() -> restored.add(1));
        log.add(() -> {
            throw actionFailure;
        });
        log.add(() -> restored.add(2));

        assertEquals(reportFailure, assertThrows(IllegalStateException.class, () -> log.runNewestFirst(failure -> {
            throw reportFailure;
        })));

        assertEquals(List.of(2, 1), restored);
        assertEquals(List.of(actionFailure), List.of(reportFailure.getSuppressed()));
        assertEquals(0, log.size());
    }

    @Test
    void reportingFailuresPreserveTheFatalErrorAndContinueRestoringIds() {
        final RollbackActionLog log = new RollbackActionLog();
        final AssertionError first = new AssertionError("first warning");
        final InternalError fatal = new InternalError("fatal warning");
        final AtomicInteger calls = new AtomicInteger();
        log.add(calls::incrementAndGet);
        log.add(() -> {
            throw new IllegalStateException("older");
        });
        log.add(() -> {
            throw new IllegalStateException("newer");
        });

        assertSame(fatal, assertThrows(InternalError.class, () -> log.runNewestFirst(failure -> {
            throw "older".equals(failure.getMessage()) ? fatal : first;
        })));
        assertEquals(1, calls.get());
        assertEquals("older", fatal.getSuppressed()[0].getMessage());
        assertSame(first, fatal.getSuppressed()[1]);
        assertEquals("newer", first.getSuppressed()[0].getMessage());
    }

    @Test
    void reportingAnActionFailureCannotHideItsFatalError() {
        final RollbackActionLog log = new RollbackActionLog();
        final InternalError fatal = new InternalError("restore");
        final AssertionError warning = new AssertionError("warning");
        log.add(() -> {
            throw fatal;
        });

        assertSame(fatal, assertThrows(InternalError.class, () -> log.runNewestFirst(failure -> {
            throw warning;
        })));
        assertArrayEquals(new Throwable[] { warning }, fatal.getSuppressed());
    }

    @Test
    void cancellingAReservationPromotesAFatalErrorAndCompletesOtherCancellations() {
        final var reservation = new RollbackActionLog.SavepointReservation(new Object());
        final AssertionError first = new AssertionError("first");
        final InternalError fatal = new InternalError("fatal");
        final AtomicInteger done = new AtomicInteger();
        reservation.onCancellation(() -> {
            throw first;
        });
        reservation.onCancellation(() -> {
            throw fatal;
        });
        reservation.onCancellation(done::incrementAndGet);

        assertSame(fatal, assertThrows(InternalError.class, reservation::cancel));
        assertArrayEquals(new Throwable[] { first }, fatal.getSuppressed());
        reservation.cancel();
        assertEquals(1, done.get());
    }

    @Test
    void partialCollectionReleasesBothSnapshotsOfTheMissingEntity() throws Exception {
        final Key first = key(1L, 2);
        final Key second = key(3L, 4);
        final var snapshot = RollbackActionLog.captureIdValues(List.of(first, second), KEY_ID_PROPS, KEY_INFO);
        first.setOrderId(5L);
        second.setOrderId(6L);
        snapshot.recordWrittenValues();

        // Simulate collection of the second row without a GC or a timing assumption.
        final var refs = snapshot.getClass().getDeclaredField("entityRefs");
        refs.setAccessible(true);
        ((WeakReference<?>[]) refs.get(snapshot))[1].clear();
        final RollbackActionLog log = new RollbackActionLog();
        log.add(snapshot);
        for (int i = 0; i < RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            log.add(() -> {
            });
        }

        for (final String name : List.of("idValues", "writtenValues")) {
            final var values = snapshot.getClass().getDeclaredField(name);
            values.setAccessible(true);
            final Object[] ids = (Object[]) values.get(snapshot);
            assertNull(ids[2], name);
            assertNull(ids[3], name);
        }

        log.runNewestFirst(failure -> fail(failure));
        assertEquals(1L, first.getOrderId());
        assertEquals(6L, second.getOrderId());
    }

    @Test
    void rollbackReadsTheCurrentBinaryIdOnlyOnce() {
        final BinaryIdEntity entity = new BinaryIdEntity();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), ParserUtil.getBeanInfo(BinaryIdEntity.class));
        entity.setId(new byte[65_536]);
        snapshot.recordWrittenValues();
        entity.getterCalls = 0;

        snapshot.run();

        assertEquals(1, entity.getterCalls);
        assertNull(entity.storedId);
    }

    @Test
    void runsActionsNewestFirstAndAtMostOnce() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<Integer> ran = new ArrayList<>();

        log.add(() -> ran.add(1));
        log.add(() -> ran.add(2));
        log.add(() -> ran.add(3));
        log.runNewestFirst(e -> fail(e));

        assertEquals(List.of(3, 2, 1), ran);
        assertEquals(0, log.size());

        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of(3, 2, 1), ran);
    }

    @Test
    void failingActionDoesNotStopTheOthers() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();
        final IllegalStateException failure = new IllegalStateException("restore failed");

        log.add(() -> ran.add("first"));
        log.add(() -> {
            throw failure;
        });
        log.add(() -> ran.add("last"));
        log.runNewestFirst(failures::add);

        assertEquals(List.of("last", "first"), ran);
        assertEquals(List.of(failure), failures);
    }

    // Only RuntimeException | Error was caught: a checked exception an action threw without declaring it (a Kotlin ID setter,
    // a sneaky throw) escaped, skipping the remaining actions (and, from a rollback's finally block, the connection cleanup).
    @Test
    void undeclaredCheckedFailureOfAnActionDoesNotStopTheOthers() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();
        final java.io.IOException failure = new java.io.IOException("restore failed");

        log.add(() -> ran.add("first"));
        log.add(() -> sneakyThrow(failure));
        log.add(() -> ran.add("last"));
        log.runNewestFirst(failures::add);

        assertEquals(List.of("last", "first"), ran);
        assertEquals(List.of(failure), failures);
    }

    @Test
    void interruptedExceptionOfAnActionResetsTheInterruptFlag() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<Throwable> failures = new ArrayList<>();
        final InterruptedException failure = new InterruptedException("interrupted");

        log.add(() -> sneakyThrow(failure));

        try {
            log.runNewestFirst(failures::add);

            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt reported by the action must not be lost");
            assertEquals(List.of(failure), failures);
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    // Every changed part of a composite ID is put back, and an unchanged ID is not written (so immutable entities don't fail).
    @Test
    void idSnapshotRestoresOnlyChangedIdParts() {
        final Key changed = key(10L, 0);
        final Key unchanged = key(20L, 2);

        final Runnable restorer = RollbackActionLog.captureIdValues(List.of(changed, unchanged), KEY_ID_PROPS, KEY_INFO);
        changed.setOrderId(11L);
        changed.setLineNum(7);
        restorer.run();

        assertEquals(10L, changed.getOrderId());
        assertEquals(0, changed.getLineNum());
        assertEquals(20L, unchanged.getOrderId());
        assertEquals(2, unchanged.getLineNum());

        final BeanInfo recordInfo = ParserUtil.getBeanInfo(KeyRecord.class);
        final KeyRecord immutable = new KeyRecord(30L, 3);
        assertThrows(RuntimeException.class, () -> recordInfo.getPropInfo("orderId").setPropValue(immutable, 30L));
        assertDoesNotThrow(() -> RollbackActionLog.captureIdValues(List.of(immutable), KEY_ID_PROPS, recordInfo).run());
    }

    // Once the values an insert wrote are recorded, a restore leaves an entity alone whose ID has changed since (the application
    // set another one); a later record replaces the earlier one, and an entity collected meanwhile needs nothing.
    @Test
    void idSnapshotLeavesAnIdChangedSinceTheRecordedWrite() {
        final Key changed = key(null, 0);
        final Key kept = key(null, 0);
        final RollbackActionLog.IdSnapshot snapshot = RollbackActionLog.captureIdValues(List.of(changed, kept), KEY_ID_PROPS, KEY_INFO);

        changed.setOrderId(1L);
        kept.setOrderId(2L);
        snapshot.recordWrittenValues();
        kept.setOrderId(3L); // a second write by the same insert (e.g. the database's keys after generated ones)
        snapshot.recordWrittenValues();
        changed.setOrderId(99L); // set by the application since

        snapshot.run();

        assertEquals(99L, changed.getOrderId(), "the ID the application set is kept");
        assertNull(kept.getOrderId(), "the written ID is put back");

        // Without a recorded write (an ID setter that failed part-way), every captured value is put back.
        final Key partial = key(null, 0);
        final RollbackActionLog.IdSnapshot unrecorded = RollbackActionLog.captureIdValues(List.of(partial), KEY_ID_PROPS, KEY_INFO);
        partial.setOrderId(5L);
        unrecorded.run();
        assertNull(partial.getOrderId());
    }

    // Two snapshots of one entity (inserted twice in a transaction), run newest first, put back the ID it had before each insert.
    @Test
    void idSnapshotsOfOneEntityRunNewestFirst() {
        final Key entity = key(null, 0);
        final RollbackActionLog log = new RollbackActionLog();

        final RollbackActionLog.IdSnapshot first = RollbackActionLog.captureIdValues(List.of(entity), KEY_ID_PROPS, KEY_INFO);
        log.add(first);
        entity.setOrderId(1L);
        first.recordWrittenValues();

        final RollbackActionLog.IdSnapshot second = RollbackActionLog.captureIdValues(List.of(entity), KEY_ID_PROPS, KEY_INFO);
        log.add(second);
        entity.setOrderId(2L);
        second.recordWrittenValues();

        log.runNewestFirst(e -> fail(e));
        assertNull(entity.getOrderId());
    }

    // A null entity failed with a NullPointerException while its ID values were read; it is an invalid argument.
    @Test
    void captureIdValuesRejectsANullEntity() {
        assertThrows(IllegalArgumentException.class, () -> RollbackActionLog.captureIdValues(Arrays.asList(key(1L, 1), null), KEY_ID_PROPS, KEY_INFO));
    }

    // The snapshots of an entity changed twice overlap: run oldest first, the second one put back the ID written by the first
    // (rolled-back) insert. Run newest first, the value from before both changes wins.
    @Test
    void overlappingIdSnapshotsRestoreTheValueFromBeforeTheFirstChange() {
        final RollbackActionLog log = new RollbackActionLog();
        final Key key = new Key();

        log.add(RollbackActionLog.captureIdValues(List.of(key), KEY_ID_PROPS, KEY_INFO));
        key.setOrderId(1L);
        key.setLineNum(1);
        log.add(RollbackActionLog.captureIdValues(List.of(key, key), KEY_ID_PROPS, KEY_INFO));
        key.setOrderId(2L);
        key.setLineNum(2);
        log.runNewestFirst(e -> fail(e));

        assertNull(key.getOrderId());
        assertEquals(0, key.getLineNum());
    }

    // Snapshots hold their entities weakly: once nothing else references them there is nothing to restore, and a long
    // transaction that inserts many short-lived entities drops their snapshots instead of keeping one per insert.
    @Test
    void snapshotsOfCollectedEntitiesArePurged() throws InterruptedException {
        final RollbackActionLog log = new RollbackActionLog();
        final Key live = new Key();
        log.add(RollbackActionLog.captureIdValues(List.of(live), KEY_ID_PROPS, KEY_INFO));
        final List<WeakReference<Key>> collected = addSnapshotsOfUnreferencedKeys(log, RollbackActionLog.MIN_PURGE_THRESHOLD - 1);
        assertEquals(RollbackActionLog.MIN_PURGE_THRESHOLD, log.size());

        for (int attempt = 0; attempt < 100 && collected.stream().anyMatch(ref -> ref.get() != null); attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertTrue(collected.stream().allMatch(ref -> ref.get() == null), "the unreferenced keys were not collected");

        live.setOrderId(5L);
        log.add(() -> {
        });

        assertEquals(2, log.size(), "only the live entity's snapshot and the new action remain");
        log.runNewestFirst(e -> fail(e));
        assertNull(live.getOrderId());
    }

    @Test
    void aTransferredMarkUndoesOnlyTheOwnersLaterWork() {
        final RollbackActionLog owner = new RollbackActionLog();
        final RollbackActionLog observer = new RollbackActionLog();
        final Object savepoint = new Object();
        final List<String> restored = new ArrayList<>();

        owner.add(() -> restored.add("earlier"));
        final RollbackActionLog.SavepointMark local = observer.mark(savepoint);
        final RollbackActionLog.SavepointMark pending = owner.mark(savepoint, false);
        owner.add(() -> restored.add("callback"));
        observer.add(() -> restored.add("independent"));
        assertFalse(owner.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        local.transferTo(pending);
        owner.add(() -> restored.add("body"));

        assertFalse(observer.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        assertTrue(owner.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        assertEquals(List.of("body", "callback"), restored);
        assertEquals(1, observer.size());
        assertEquals(1, owner.size());
    }

    @Test
    void liveSavepointStopsDeferringRollbackWhenItsNestedScopeExpires() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> restored = new ArrayList<>();
        final Object savepoint = new Object();
        final Object status = new Object();
        final WeakReference<Object> scope = new WeakReference<>(status);
        log.add(() -> restored.add("outer"));
        log.mark(savepoint).bindToScope(scope);
        log.add(() -> restored.add("inner"));

        assertTrue(log.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        assertTrue(restored.isEmpty());

        scope.clear();
        assertTrue(log.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        assertEquals(List.of("inner"), restored);
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("inner", "outer"), restored);
        java.lang.ref.Reference.reachabilityFence(status);
    }

    @Test
    void transferWithoutARecipientReleasesPendingRollbackUpToThePreviousMarkOnce() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> restored = new ArrayList<>();
        final Object outer = new Object();
        final Object inner = new Object();
        log.add(() -> restored.add("before"));
        log.mark(outer);
        log.add(() -> restored.add("between"));
        final var pending = log.mark(inner, false);
        log.add(() -> restored.add("after"));

        log.runNewestFirstSinceNewestMark(null, e -> fail(e));
        assertEquals(List.of("after"), restored);
        pending.transferTo(null);
        assertTrue(pending.isObsolete());
        log.releaseMark(inner);
        assertEquals(List.of("after", "between"), restored);
        assertTrue(log.runNewestFirstSinceKnownMark(outer, e -> fail(e)));
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("after", "between", "before"), restored);
    }

    @Test
    void onlyUnconfirmedReservationsExpireWithTheBeginStatus() {
        final RollbackActionLog log = new RollbackActionLog();
        final Object savepoint = new Object();
        final Object status = new Object();
        final WeakReference<Object> scope = new WeakReference<>(status);
        final RollbackActionLog.SavepointMark reserved = log.mark(savepoint, false);
        final RollbackActionLog.SavepointMark confirmed = log.mark(savepoint, false);
        reserved.bindToScope(scope);
        confirmed.bindToScope(scope);
        new RollbackActionLog().mark(savepoint).transferTo(confirmed);
        assertFalse(reserved.isObsolete());
        scope.clear();
        assertTrue(reserved.isObsolete());
        assertFalse(confirmed.isObsolete());
        assertTrue(confirmed.isFor(savepoint));
    }

    @Test
    void completeNestedRollback_ignoresUnrelatedAndRepeatedNotifications() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> restored = new ArrayList<>();
        final Object scope = new Object();
        final var reservation = new RollbackActionLog.SavepointReservation(scope);
        log.add(() -> restored.add("outer"));
        log.completeNestedRollback(scope, e -> fail(e));
        final var mark = log.mark(reservation);
        log.add(() -> restored.add("inner"));

        log.completeNestedRollback(scope, e -> fail(e));
        assertFalse(mark.isFor(scope));
        reservation.confirm();
        log.releaseMark(null);
        log.releaseMark(new Object());
        log.completeNestedRollback(null, e -> fail(e));
        log.completeNestedRollback(new Object(), e -> fail(e));
        assertTrue(log.runNewestFirstSinceKnownMark(scope, e -> fail(e)));
        assertTrue(restored.isEmpty());

        log.completeNestedRollback(scope, e -> fail(e));
        log.add(() -> restored.add("later"));
        log.completeNestedRollback(scope, e -> fail(e));
        assertTrue(mark.isObsolete());
        assertEquals(List.of("inner"), restored);
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("inner", "later", "outer"), restored);
    }

    @Test
    void cancel_failingParticipantsAreReportedInOrderAndNeverRunAgain() {
        final Object scope = new Object();
        final var reservation = new RollbackActionLog.SavepointReservation(scope);
        final IllegalStateException first = new IllegalStateException("first");
        final IllegalArgumentException second = new IllegalArgumentException("second");
        final AtomicInteger completed = new AtomicInteger();
        reservation.onCancellation(() -> {
            throw first;
        });
        reservation.onCancellation(completed::incrementAndGet);
        reservation.onCancellation(() -> {
            throw second;
        });

        assertTrue(reservation.isFor(scope));
        assertFalse(reservation.isFor(null));
        assertSame(first, assertThrows(IllegalStateException.class, reservation::cancel));
        assertArrayEquals(new Throwable[] { second }, first.getSuppressed());
        reservation.cancel();
        reservation.confirm();
        assertEquals(1, completed.get());
        assertFalse(reservation.isConfirmed());
        assertFalse(reservation.isFor(scope));
        assertTrue(reservation.isObsolete());
    }

    @Test
    void confirm_dropsDeferredCancellationsAndCancelInvalidatesTheConfirmedMark() {
        final Object scope = new Object();
        final var reservation = new RollbackActionLog.SavepointReservation(scope);
        final var mark = new RollbackActionLog().mark(reservation);
        reservation.onCancellation(() -> fail("confirmation should release pending callbacks"));
        reservation.confirm();
        assertFalse(mark.isFor(null));
        assertTrue(mark.isFor(scope));
        reservation.cancel();
        assertFalse(mark.isFor(scope));
        assertTrue(mark.isObsolete());
    }

    @Test
    void aParticipatingRollbackDuringSavepointCreationProtectsEarlierWork() {
        final RollbackActionLog log = new RollbackActionLog();
        final Object savepoint = new Object();
        final Object source = new Object();
        final List<String> restored = new ArrayList<>();
        log.add(source, () -> restored.add("earlier"));
        log.mark(savepoint, false);
        log.add(source, () -> restored.add("later"));
        log.runNewestFirstSinceNewestMark(source, e -> fail(e));
        assertEquals(List.of("later"), restored);
        assertFalse(log.runNewestFirstSinceKnownMark(savepoint, e -> fail(e)));
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("later", "earlier"), restored);
    }

    @Test
    void failingReporterCannotSkipOtherReservationCancellations() {
        final RollbackActionLog first = new RollbackActionLog();
        final RollbackActionLog second = new RollbackActionLog();
        final List<String> events = new ArrayList<>();
        first.add(() -> {
            throw new IllegalArgumentException("setter");
        });
        second.add(() -> events.add("restored"));
        final Object scope = new Object();
        final var reservation = first.mark(scope, false);
        second.addMark(reservation);
        first.runNewestFirstSinceNewestMark(null, failure -> {
            throw new IllegalStateException("reporter");
        });
        second.runNewestFirstSinceNewestMark(null, failure -> fail(failure));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, reservation::discard);
        assertEquals(List.of("restored"), events);
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    @Test
    void cancellingASharedReservationFinishesEachLocalRollbackOnceUpToItsOwnPreviousMark() {
        final RollbackActionLog first = new RollbackActionLog();
        final RollbackActionLog second = new RollbackActionLog();
        final Object outer = new Object();
        final Object scope = new Object();
        final List<String> restored = new ArrayList<>();
        first.add(() -> restored.add("outer"));
        first.mark(outer);
        first.add(() -> restored.add("first"));
        second.add(() -> restored.add("second"));
        final RollbackActionLog.SavepointMark reservation = first.mark(scope, false);
        second.addMark(reservation);
        first.add(() -> restored.add("callback"));
        first.runNewestFirstSinceNewestMark(null, e -> fail(e));
        second.runNewestFirstSinceNewestMark(null, e -> fail(e));
        assertEquals(List.of("callback"), restored);

        reservation.discard();
        reservation.discard();
        assertEquals(List.of("callback", "first", "second"), restored);
        assertEquals(1, first.size());
        assertEquals(0, second.size());
        assertTrue(first.runNewestFirstSinceKnownMark(outer, e -> fail(e)));
        assertFalse(first.runNewestFirstSinceKnownMark(scope, e -> fail(e)));
    }

    @Test
    void releasingAConfirmedReservationDoesNotReplayTheLocalRollback() {
        final RollbackActionLog local = new RollbackActionLog();
        final RollbackActionLog observer = new RollbackActionLog();
        final List<String> restored = new ArrayList<>();
        final Object scope = new Object();
        final Object savepoint = new Object();
        local.add(() -> restored.add("earlier"));
        final RollbackActionLog.SavepointMark reservation = local.mark(scope, false);
        local.add(() -> restored.add("callback"));
        local.runNewestFirstSinceNewestMark(null, e -> fail(e));
        observer.mark(savepoint).transferTo(reservation);
        assertTrue(local.runNewestFirstSinceKnownMark(scope, e -> fail(e)));

        local.releaseMark(scope);
        assertFalse(local.runNewestFirstSinceKnownMark(scope, e -> fail(e)));
        assertEquals(List.of("callback"), restored);
        assertEquals(1, local.size());
    }

    // A rollback to a savepoint undoes the work since it: the actions added after its mark run (newest first) and go, those
    // added before stay for the transaction's outcome, and so do the marks of other savepoints.
    @Test
    void runNewestFirstSinceRunsOnlyTheActionsAddedAfterTheSavepointMark() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object outerSavepoint = new Object();
        final Object savepoint = new Object();
        final Object laterSavepoint = new Object();

        log.add(() -> ran.add("before"));
        log.mark(outerSavepoint);
        log.add(() -> ran.add("outer"));
        log.mark(savepoint);
        log.add("ds", () -> ran.add("first"));
        log.mark(laterSavepoint); // a savepoint created, and released or rolled back, inside the nested transaction
        log.add(() -> ran.add("second"));
        assertEquals(4, log.size(), "marks are not actions");

        log.runNewestFirstSince(savepoint, e -> fail(e));

        assertEquals(List.of("second", "first"), ran);
        assertEquals(2, log.size());

        // The mark stays (a programmatic savepoint stays usable after a rollback to it): a second rollback to the savepoint runs
        // only what was added since, never the actions before the mark (the mark used to go with the actions, and the second
        // rollback then ran everything).
        ran.clear();
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertTrue(ran.isEmpty());
        log.add(() -> ran.add("third"));
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("third"), ran);
        assertEquals(2, log.size());

        ran.clear();
        log.runNewestFirstSince(outerSavepoint, e -> fail(e));
        assertEquals(List.of("outer"), ran);
        assertEquals(1, log.size());

        // A savepoint the log has no mark for (created before the log existed): every action belongs to work since it.
        ran.clear();
        log.runNewestFirstSince(new Object(), e -> fail(e));
        assertEquals(List.of("before"), ran);
        assertEquals(0, log.size());

        assertThrows(IllegalArgumentException.class, () -> log.mark(null));
    }

    @Test
    void runNewestFirstSinceNullSavepointIsNoOpAndPreservesActionsAndMarks() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object savepoint = new Object();

        log.add(() -> ran.add("before"));
        log.mark(savepoint);
        log.add(() -> ran.add("after"));

        log.runNewestFirstSince(null, e -> fail(e));

        assertTrue(ran.isEmpty(), "null savepoint must not run or clear live actions");
        assertEquals(2, log.size());
        assertEquals(1, log.markCount());

        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("after"), ran);
        assertEquals(1, log.size());
    }

    // The tagged run and the purge leave the savepoint marks in place, so a later rollback to the savepoint still finds them.
    @Test
    void savepointMarksSurviveTaggedRunsAndPurges() throws InterruptedException {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object savepoint = new Object();
        final Key live = new Key();

        log.add(() -> ran.add("before"));
        log.mark(savepoint);
        log.add("ds", () -> ran.add("tagged"));
        log.add(RollbackActionLog.captureIdValues(List.of(live), KEY_ID_PROPS, KEY_INFO));

        log.runNewestFirst("ds", e -> fail(e));
        assertEquals(List.of("tagged"), ran);

        // Fills the log up to the purge threshold (the mark counts as an entry there); the next add purges.
        final List<WeakReference<Key>> collected = addSnapshotsOfUnreferencedKeys(log, RollbackActionLog.MIN_PURGE_THRESHOLD - 3);

        for (int attempt = 0; attempt < 100 && collected.stream().anyMatch(ref -> ref.get() != null); attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertTrue(collected.stream().allMatch(ref -> ref.get() == null), "the unreferenced keys were not collected");
        live.setOrderId(7L);
        log.add(() -> ran.add("after purge")); // triggers the purge
        assertEquals(3, log.size(), "'before', the live snapshot and the new action");

        ran.clear();
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("after purge"), ran);
        assertNull(live.getOrderId(), "the snapshot since the savepoint was restored");
        assertEquals(1, log.size(), "'before' stays");

        ran.clear();
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("before"), ran);
    }

    // runNewestFirstWhere skips the savepoint marks explicitly. The production filters (a data source key, a rollback-only
    // transaction) never match a mark's null tag, so a filter that does must still leave the marks in place and uncounted: a
    // later rollback to the savepoint then finds its mark and runs only the actions since it, not those before it, whose rows
    // survive (without the guard the mark would be run as a no-op and dropped, and size() would count a mark that is gone).
    @Test
    void savepointMarksSurviveARunWhoseFilterMatchesTheirNullTag() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object savepoint = new Object();

        log.add("ds", () -> ran.add("before"));
        log.mark(savepoint);
        log.add(() -> ran.add("untagged"));
        log.add("ds", () -> ran.add("tagged"));
        assertEquals(3, log.size());

        log.runNewestFirstWhere(tag -> tag == null, e -> fail(e));
        assertEquals(List.of("untagged"), ran, "the mark is not an action to run");
        assertEquals(2, log.size(), "'before', 'tagged' and the mark stay");

        ran.clear();
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("tagged"), ran, "the mark stayed: only the action since the savepoint runs");
        assertEquals(1, log.size(), "'before' stays");

        // A filter matching every tag: only the mark stays, still counted as a mark and not as an action.
        ran.clear();
        log.add(() -> ran.add("since"));
        log.runNewestFirstWhere(tag -> true, e -> fail(e));
        assertEquals(List.of("since", "before"), ran);
        assertEquals(0, log.size());

        ran.clear();
        log.add(() -> ran.add("after"));
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("after"), ran);
        assertEquals(0, log.size());
    }

    // A participating transaction rolled back inside an open savepoint scope (PROPAGATION_NESTED) dooms that scope only: the
    // tagged actions since the newest mark run right away, those before it (and the other tags, and every mark) stay for the
    // transaction's outcome or a later rollback to their savepoint. Running every tagged action put back the IDs of the
    // enclosing transaction's inserts although it could still commit their rows.
    @Test
    void runNewestFirstSinceNewestMarkRunsOnlyTheTaggedActionsSinceTheNewestMark() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object outerSavepoint = new Object();
        final Object savepoint = new Object();

        log.add("ds", () -> ran.add("before"));
        log.add("other", () -> ran.add("other before"));
        log.mark(outerSavepoint);
        log.add("ds", () -> ran.add("outer"));
        log.mark(savepoint);
        log.add("ds", () -> ran.add("first"));
        log.add("other", () -> ran.add("other since"));
        log.add("ds", () -> ran.add("second"));
        assertEquals(6, log.size());

        log.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertEquals(List.of("second", "first"), ran);
        assertEquals(4, log.size(), "'before', 'other before', 'outer' and 'other since' stay");
        assertEquals(2, log.markCount(), "the marks stay");

        // The rollback to the savepoint that follows still finds its mark, and only the other tag's action since it is left.
        ran.clear();
        log.runNewestFirstSince(savepoint, e -> fail(e));
        assertEquals(List.of("other since"), ran);
        assertEquals(3, log.size());

        // Nothing since the newest mark: nothing runs, nothing is dropped.
        ran.clear();
        log.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertTrue(ran.isEmpty());
        assertEquals(3, log.size());

        // A rollback to the outer savepoint takes the inner mark with the actions since it: the outer mark is the newest then.
        log.add("ds", () -> ran.add("third"));
        log.runNewestFirstSince(outerSavepoint, e -> fail(e));
        assertEquals(List.of("third", "outer"), ran);
        assertEquals(1, log.markCount());

        ran.clear();
        log.add("ds", () -> ran.add("fourth"));
        log.add("other", () -> ran.add("other fourth"));
        log.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertEquals(List.of("fourth"), ran);
        assertEquals(3, log.size(), "'before', 'other before' and 'other fourth' stay");

        // Without a mark, every action with the tag runs, as runNewestFirst(tag) does.
        final RollbackActionLog unmarked = new RollbackActionLog();
        ran.clear();
        unmarked.add("ds", () -> ran.add("a"));
        unmarked.add("other", () -> ran.add("b"));
        unmarked.add("ds", () -> ran.add("c"));
        unmarked.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertEquals(List.of("c", "a"), ran);
        assertEquals(1, unmarked.size());
    }

    // Spring reports no savepoint release, so a transaction looping over nested scopes kept one mark per scope for its whole
    // life. A mark holds its savepoint weakly: once the savepoint object is collected (nothing can roll back to it any more)
    // the mark is purged with the obsolete snapshots, is no longer counted, and no longer confines a participating rollback
    // to the work since it; a mark whose savepoint is still referenced stays.
    @Test
    void marksOfCollectedSavepointsArePurged() throws InterruptedException {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object live = new Object();

        log.add("ds", () -> ran.add("before"));
        log.mark(live);
        log.add("ds", () -> ran.add("since live"));
        final WeakReference<Object> released = markAnUnreferencedSavepoint(log);
        log.add("ds", () -> ran.add("since released"));
        assertEquals(2, log.markCount());

        // Fills the log up to the purge threshold (the marks count as entries there); the next add purges.
        final List<WeakReference<Key>> collected = addSnapshotsOfUnreferencedKeys(log, RollbackActionLog.MIN_PURGE_THRESHOLD - 5);

        for (int attempt = 0; attempt < 100 && (released.get() != null || collected.stream().anyMatch(ref -> ref.get() != null)); attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertNull(released.get(), "the unreferenced savepoint was not collected");
        assertTrue(collected.stream().allMatch(ref -> ref.get() == null), "the unreferenced keys were not collected");

        log.add("ds", () -> ran.add("after purge")); // triggers the purge
        assertEquals(1, log.markCount(), "the mark of the collected savepoint is purged, the live one stays");
        assertEquals(4, log.size(), "the purged mark is no longer counted");

        // The newest mark that counts is the live one: a participating rollback undoes everything since it.
        log.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertEquals(List.of("after purge", "since released", "since live"), ran);
        assertEquals(1, log.size(), "'before' stays");

        ran.clear();
        log.runNewestFirstSince(live, e -> fail(e));
        assertTrue(ran.isEmpty(), "the live mark is still found: nothing since it");
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("before"), ran);
    }

    // A mark whose savepoint was collected matches no rollback, not even one naming null (it used to be compared by identity).
    @Test
    void aCollectedMarkIsSkippedByAParticipatingRollbackEvenBeforeThePurge() throws InterruptedException {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();

        log.add("ds", () -> ran.add("before"));
        final WeakReference<Object> released = markAnUnreferencedSavepoint(log);
        log.add("ds", () -> ran.add("since released"));

        for (int attempt = 0; attempt < 100 && released.get() != null; attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertNull(released.get(), "the unreferenced savepoint was not collected");
        assertEquals(1, log.markCount(), "not purged yet (below the threshold)");

        log.runNewestFirstSinceNewestMark("ds", e -> fail(e));
        assertEquals(List.of("since released", "before"), ran, "no live mark: every action with the tag runs");
        assertEquals(0, log.size());
    }

    // Only an added action used to purge the log, so a transaction that looped over nested scopes without inserting anything
    // kept the mark of every savepoint and grew without limit. Adding a mark purges obsolete entries too.
    @Test
    void marksAlonePurgeTheLogToo() throws InterruptedException {
        final RollbackActionLog log = new RollbackActionLog();
        final List<WeakReference<Object>> released = new ArrayList<>();

        for (int i = 0; i < RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            released.add(markAnUnreferencedSavepoint(log));
        }

        assertEquals(RollbackActionLog.MIN_PURGE_THRESHOLD, log.markCount());

        for (int attempt = 0; attempt < 100 && released.stream().anyMatch(ref -> ref.get() != null); attempt++) {
            System.gc();
            Thread.sleep(10);
        }

        assertTrue(released.stream().allMatch(ref -> ref.get() == null), "the unreferenced savepoints were not collected");

        final Object live = new Object();
        log.mark(live); // triggers the purge
        assertEquals(1, log.markCount(), "only the live mark stays");
        assertEquals(0, log.size());
    }

    private static WeakReference<Object> markAnUnreferencedSavepoint(final RollbackActionLog log) {
        final Object savepoint = new Object();
        log.mark(savepoint);
        return new WeakReference<>(savepoint);
    }

    private static List<WeakReference<Key>> addSnapshotsOfUnreferencedKeys(final RollbackActionLog log, final int count) {
        final List<WeakReference<Key>> refs = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            final Key key = key(null, 0);
            log.add(RollbackActionLog.captureIdValues(List.of(key), KEY_ID_PROPS, KEY_INFO));
            refs.add(new WeakReference<>(key));
        }

        return refs;
    }

    private static Key key(final Long orderId, final int lineNum) {
        final Key key = new Key();
        key.setOrderId(orderId);
        key.setLineNum(lineNum);
        return key;
    }

    public static class Key {
        private Long orderId;
        private int lineNum;

        public Long getOrderId() {
            return orderId;
        }

        public void setOrderId(final Long orderId) {
            this.orderId = orderId;
        }

        public int getLineNum() {
            return lineNum;
        }

        public void setLineNum(final int lineNum) {
            this.lineNum = lineNum;
        }
    }

    record KeyRecord(long orderId, int lineNum) {
    }

    @Test
    void runNewestFirstWhere_runsTheMatchingActionsNewestFirstAndKeepsTheOthers() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object a = new Object();
        final Object b = new Object();
        log.add(a, () -> ran.add("a1"));
        log.add(b, () -> ran.add("b1"));
        log.add(() -> ran.add("untagged"));
        log.add(a, () -> ran.add("a2"));

        log.runNewestFirstWhere(tag -> tag == a || tag == null, e -> {
            throw new AssertionError(e);
        });

        assertEquals(List.of("a2", "untagged", "a1"), ran);
        assertEquals(1, log.size());

        log.runNewestFirst(e -> {
            throw new AssertionError(e);
        });

        assertEquals(List.of("a2", "untagged", "a1", "b1"), ran);
    }

    // The filter was tested twice per action, once to select the actions to run and once to remove them: a filter whose answer
    // changes between calls ran one set of actions and removed another, dropping actions that never ran.
    @Test
    void runNewestFirstWhere_testsTheFilterOncePerAction_andRemovesExactlyTheActionsItRuns() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        log.add("first", () -> ran.add("first"));
        log.add("second", () -> ran.add("second"));
        final List<Object> tested = new ArrayList<>();

        // Matches only the first action it is asked about.
        log.runNewestFirstWhere(tag -> {
            tested.add(tag);
            return tested.size() == 1;
        }, e -> {
            throw new AssertionError(e);
        });

        assertEquals(List.of("first", "second"), tested);
        assertEquals(List.of("first"), ran);
        assertEquals(1, log.size());

        log.runNewestFirst(e -> {
            throw new AssertionError(e);
        });

        assertEquals(List.of("first", "second"), ran);
    }

    @Test
    void taggedRollbackDetachesMatchesBeforeCallbacksRun() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<Integer> ran = new ArrayList<>();
        final Object tag = new Object();
        log.add(tag, () -> ran.add(1));
        log.add(tag, () -> {
            ran.add(2);
            log.add(tag, () -> ran.add(3));
            log.runNewestFirst(tag, e -> fail(e));
        });

        log.runNewestFirst(tag, e -> fail(e));

        assertEquals(List.of(2, 3, 1), ran);
        assertEquals(0, log.size());
    }

    @Test
    void savepointRollbackDetachesTheSuffixBeforeReentrantCallbacks() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<Integer> ran = new ArrayList<>();
        final Object point = new Object();
        log.add(() -> ran.add(0));
        log.mark(point);
        log.add(() -> ran.add(1));
        log.mark(new Object());
        log.add(() -> {
            ran.add(2);
            assertEquals(1, log.markCount());
            log.add(() -> ran.add(3));
            log.runNewestFirstSince(point, e -> fail(e));
        });

        log.runNewestFirstSince(point, e -> fail(e));
        assertEquals(List.of(2, 3, 1), ran);
        assertEquals(1, log.size());
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of(2, 3, 1, 0), ran);
    }

    @lombok.Data
    public static final class NestedBinaryKey {
        private byte[][] id;
        private Integer version;
    }

    @Test
    void nestedArrayKeysAreIndependentAtCaptureAndAtWrite() {
        final NestedBinaryKey first = new NestedBinaryKey();
        first.id = new byte[][] { { 1 }, null };
        final NestedBinaryKey second = new NestedBinaryKey();
        final NestedBinaryKey third = new NestedBinaryKey();
        third.version = 3;
        final var snapshot = RollbackActionLog.captureIdValues(List.of(first, second, third), List.of("id", "version"),
                ParserUtil.getBeanInfo(NestedBinaryKey.class));

        first.id[0][0] = 2;
        first.version = 10;
        second.id = new byte[][] { { 3 } };
        second.version = 20;
        third.id = new byte[][] { { 4 } };
        third.version = null;
        snapshot.recordWrittenValues();
        second.id[0][0] = 5; // an application edit after the insert, so preserve both parts of that key
        snapshot.run();

        assertEquals(1, first.id[0][0]);
        assertNull(first.id[1]);
        assertNull(first.version);
        assertEquals(5, second.id[0][0]);
        assertEquals(20, second.version);
        assertNull(third.id);
        assertEquals(3, third.version);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 3 })
    void resizingAnArrayIdAfterTheInsertProtectsTheWholeCompositeKey(final int length) {
        final NestedBinaryKey key = new NestedBinaryKey();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(key), List.of("id", "version"), ParserUtil.getBeanInfo(NestedBinaryKey.class));
        key.id = new byte[][] { { 1 }, null };
        key.version = 10;
        snapshot.recordWrittenValues();

        // The retained elements compare equal. Only the array length distinguishes the application edit.
        final byte[][] edited = key.id = Arrays.copyOf(key.id, length);
        snapshot.run();
        assertSame(edited, key.id);
        assertEquals(10, key.version);
    }

    public static final class MutableKeyParts {
        public Object[] parts;
        public Integer version;
    }

    @Test
    void applicationAtomicSubclassIsDistinctFromCopiedBaseValue() {
        final MutableKeyParts entity = new MutableKeyParts();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("parts"), ParserUtil.getBeanInfo(MutableKeyParts.class));
        entity.parts = new Object[] { new AtomicInteger(1) };
        snapshot.recordWrittenValues();
        final AtomicInteger replacement = new AtomicInteger(1) {
            private static final long serialVersionUID = 1L;
        };
        entity.parts[0] = replacement;
        snapshot.run();
        org.junit.jupiter.api.Assertions.assertSame(replacement, entity.parts[0]);
    }

    @ParameterizedTest
    @MethodSource("replacedIdParts")
    void recordWrittenValues_replacingAnIdPartWithAnotherTypeProtectsTheEntireKey(final Object written, final Object replacement) {
        final MutableKeyParts entity = new MutableKeyParts();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("parts", "version"), ParserUtil.getBeanInfo(MutableKeyParts.class));
        entity.parts = new Object[] { written };
        entity.version = 7;
        snapshot.recordWrittenValues();

        entity.parts[0] = replacement;
        snapshot.run();

        assertSame(replacement, entity.parts[0]);
        assertEquals(7, entity.version);
    }

    private static List<Arguments> replacedIdParts() {
        return List.of(Arguments.of(new Date(1), 1L), Arguments.of(new StringBuilder("key"), new StringBuffer("key")),
                Arguments.of(new StringBuffer("key"), "key"), Arguments.of(new AtomicLong(1), 1L), Arguments.of(new AtomicBoolean(true), true),
                Arguments.of(new Integer[] { 1, 2 }, new int[] { 1, 2 }));
    }

    private static final class ValueAtomicInteger extends AtomicInteger {
        private static final long serialVersionUID = 1L;

        ValueAtomicInteger(final int value) {
            super(value);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof final ValueAtomicInteger value && get() == value.get();
        }

        @Override
        public int hashCode() {
            return Integer.hashCode(get());
        }
    }

    @Test
    void applicationAtomicSubclassUsesItsOwnEqualityOnRollback() {
        final MutableKeyParts equal = new MutableKeyParts();
        final MutableKeyParts edited = new MutableKeyParts();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(equal, edited), List.of("parts"), ParserUtil.getBeanInfo(MutableKeyParts.class));
        equal.parts = new Object[] { new ValueAtomicInteger(1) };
        edited.parts = new Object[] { new ValueAtomicInteger(1) };
        snapshot.recordWrittenValues();

        equal.parts[0] = new ValueAtomicInteger(1);
        final ValueAtomicInteger replacement = new ValueAtomicInteger(2);
        edited.parts[0] = replacement;
        snapshot.run();
        assertNull(equal.parts);
        assertSame(replacement, edited.parts[0]);
    }

    private static Object[] mutableParts() {
        final Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(1);
        return new Object[] { new StringBuilder("a"), new StringBuffer("b"), new AtomicInteger(1), new AtomicLong(2), new AtomicBoolean(), calendar };
    }

    private static void editPart(final Object part) {
        switch (part) {
            case StringBuilder text -> text.append("2");
            case StringBuffer text -> text.append("2");
            case AtomicInteger number -> number.incrementAndGet();
            case AtomicLong number -> number.incrementAndGet();
            case AtomicBoolean flag -> flag.set(true);
            case Calendar calendar -> calendar.setTimeInMillis(2);
            default -> throw new AssertionError(part);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5 })
    void mutableScalarPartsAreComparedByValueAndLaterEditsProtectTheWholeKey(final int index) {
        final MutableKeyParts restored = new MutableKeyParts();
        final MutableKeyParts edited = new MutableKeyParts();
        final MutableKeyParts unchanged = new MutableKeyParts();
        final Object[] original = unchanged.parts = mutableParts();
        restored.parts = mutableParts();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(restored, edited, unchanged), List.of("parts", "version"),
                ParserUtil.getBeanInfo(MutableKeyParts.class));

        editPart(restored.parts[index]); // in-place change made by a setter during the insert
        restored.version = 8;
        final Object[] written = edited.parts = mutableParts();
        edited.version = 9;
        snapshot.recordWrittenValues();
        editPart(written[index]); // in-place edit made by the application after the insert
        snapshot.run();

        assertEquals("a", restored.parts[0].toString());
        assertEquals("b", restored.parts[1].toString());
        assertEquals(1, ((AtomicInteger) restored.parts[2]).get());
        assertEquals(2L, ((AtomicLong) restored.parts[3]).get());
        assertFalse(((AtomicBoolean) restored.parts[4]).get());
        assertEquals(1L, ((Calendar) restored.parts[5]).getTimeInMillis());
        assertNull(restored.version);
        assertSame(written, edited.parts);
        assertEquals(9, edited.version);
        assertSame(original, unchanged.parts);
    }

    @lombok.Data
    public static final class MutableCompositeKey {
        private Timestamp stamp;
        private int[][] parts;
    }

    @Test
    void mutableCompositeIdsRestoreOriginalValuesAndRespectSubsequentEdits() {
        final MutableCompositeKey restored = new MutableCompositeKey();
        restored.stamp = Timestamp.valueOf("2026-01-01 00:00:00.123456789");
        restored.parts = new int[][] { { 1 } };
        final MutableCompositeKey editedTime = new MutableCompositeKey();
        final MutableCompositeKey editedParts = new MutableCompositeKey();
        final var keys = List.of(restored, editedTime, editedParts);
        final var snapshot = RollbackActionLog.captureIdValues(keys, List.of("stamp", "parts"), ParserUtil.getBeanInfo(MutableCompositeKey.class));

        restored.stamp.setNanos(123456788);
        restored.parts[0][0] = 2;
        editedTime.stamp = new Timestamp(0);
        editedParts.parts = new int[][] { { 3 } };
        snapshot.recordWrittenValues();
        editedTime.stamp.setNanos(1);
        editedParts.parts[0][0] = 4;
        snapshot.run();

        assertEquals(Timestamp.valueOf("2026-01-01 00:00:00.123456789"), restored.stamp);
        assertEquals(1, restored.parts[0][0]);
        assertEquals(1, editedTime.stamp.getNanos());
        assertEquals(4, editedParts.parts[0][0]);
    }

    public static final class MutableBinaryKey {
        private byte[] id;

        public byte[] getId() {
            return id;
        }

        public void setId(final byte[] id) {
            this.id = id;
        }
    }

    @Test
    void snapshotsRetainBinaryIdContentsAcrossInPlaceChanges() {
        final BeanInfo info = ParserUtil.getBeanInfo(MutableBinaryKey.class);
        final MutableBinaryKey restored = new MutableBinaryKey();
        restored.id = new byte[] { 1 };
        final MutableBinaryKey edited = new MutableBinaryKey();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(restored, edited), List.of("id"), info);
        restored.id[0] = 2;
        edited.id = new byte[] { 3 };
        snapshot.recordWrittenValues();
        edited.id[0] = 4;

        snapshot.run();

        assertTrue(Arrays.equals(new byte[] { 1 }, restored.id));
        assertTrue(Arrays.equals(new byte[] { 4 }, edited.id));
    }

    /** An entity with a binary ({@code byte[]}) ID whose getter returns a defensive copy, as a value-object style bean does. */
    public static final class BinaryIdEntity {
        // A differently named backing field forces the mapper to use the copying accessors.
        private byte[] storedId;
        int setterCalls;
        int getterCalls;

        public byte[] getId() {
            getterCalls++;
            return storedId == null ? null : storedId.clone();
        }

        public void setId(final byte[] id) {
            setterCalls++;
            storedId = id == null ? null : id.clone();
        }
    }

    // byte[] IDs are compared by content: compared by reference (a getter returning a copy never returns the recorded array),
    // the generated ID written by the insert was taken for an application edit, so the rollback left it on the entity although
    // its row was rolled back.
    @Test
    void idSnapshot_restoresAByteArrayIdComparedByContent() {
        final BeanInfo info = ParserUtil.getBeanInfo(BinaryIdEntity.class);
        final BinaryIdEntity entity = new BinaryIdEntity();

        final RollbackActionLog.IdSnapshot snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), info);
        entity.setId(new byte[] { 1, 2, 3 }); // the ID the insert writes back
        snapshot.recordWrittenValues();

        snapshot.run();

        assertNull(entity.getId(), "the generated byte[] ID must be put back to its value before the insert");
    }

    // An entity whose byte[] ID still equals the captured one by content is not written again.
    @Test
    void idSnapshot_doesNotRewriteAByteArrayIdEqualByContent() {
        final BeanInfo info = ParserUtil.getBeanInfo(BinaryIdEntity.class);
        final BinaryIdEntity entity = new BinaryIdEntity();
        entity.setId(new byte[] { 7, 8 });
        final int callsBefore = entity.setterCalls;

        RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), info).run();

        assertEquals(callsBefore, entity.setterCalls, "no setter call for an unchanged byte[] ID");
        assertTrue(Arrays.equals(new byte[] { 7, 8 }, entity.getId()));
    }

    // A recorded byte[] ID that the application changed afterwards (different content) is left alone by the rollback.
    @Test
    void idSnapshot_leavesAByteArrayIdChangedByTheApplicationAfterTheInsert() {
        final BeanInfo info = ParserUtil.getBeanInfo(BinaryIdEntity.class);
        final BinaryIdEntity entity = new BinaryIdEntity();

        final RollbackActionLog.IdSnapshot snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), info);
        entity.setId(new byte[] { 1, 2, 3 });
        snapshot.recordWrittenValues();
        entity.setId(new byte[] { 4, 5 }); // application edit after the insert

        snapshot.run();

        assertTrue(Arrays.equals(new byte[] { 4, 5 }, entity.getId()));
    }

    public static final class CountingMutableIdEntity {
        // Differently named backing fields force ParserUtil/PropInfo to invoke the getters and setters.
        private byte[] storedBytesId;
        private Date storedDateId;
        private StringBuilder storedTextId;
        int getterCalls;

        public byte[] getBytesId() {
            getterCalls++;
            return storedBytesId;
        }

        public void setBytesId(final byte[] bytesId) {
            storedBytesId = bytesId;
        }

        public Date getDateId() {
            getterCalls++;
            return storedDateId;
        }

        public void setDateId(final Date dateId) {
            storedDateId = dateId;
        }

        public StringBuilder getTextId() {
            getterCalls++;
            return storedTextId;
        }

        public void setTextId(final StringBuilder textId) {
            storedTextId = textId;
        }
    }

    @Test
    void copyInitialValuesDoesNotReinvokeGettersAndIsolatesMutableValuesWrittenValuesAndSlotClearing() throws Exception {
        final BeanInfo info = ParserUtil.getBeanInfo(CountingMutableIdEntity.class);
        final List<String> props = List.of("bytesId", "dateId", "textId");

        final CountingMutableIdEntity e1 = new CountingMutableIdEntity();
        e1.setBytesId(new byte[] { 1, 2, 3 });
        e1.setDateId(new Date(1_700_000_000_000L));
        e1.setTextId(new StringBuilder("init-1"));

        final CountingMutableIdEntity e2 = new CountingMutableIdEntity();
        e2.setBytesId(new byte[] { 4, 5 });
        e2.setDateId(new Date(1_700_000_001_000L));
        e2.setTextId(new StringBuilder("init-2"));

        final RollbackActionLog.IdSnapshot original = RollbackActionLog.captureIdValues(List.of(e1, e2), props, info);
        assertEquals(3, e1.getterCalls);
        assertEquals(3, e2.getterCalls);

        // Reset counters and verify copyInitialValues() does NOT re-invoke getters.
        e1.getterCalls = 0;
        e2.getterCalls = 0;
        final RollbackActionLog.IdSnapshot copy = original.copyInitialValues();
        assertEquals(0, e1.getterCalls, "copyInitialValues() must not re-invoke entity getters");
        assertEquals(0, e2.getterCalls, "copyInitialValues() must not re-invoke entity getters");

        // Verify mutable initial values are deep-copied and isolated between original and copy.
        final var idValuesField = RollbackActionLog.IdSnapshot.class.getDeclaredField("idValues");
        idValuesField.setAccessible(true);
        final Object[] origValues = (Object[]) idValuesField.get(original);
        final Object[] copyValues = (Object[]) idValuesField.get(copy);

        assertNotSame(origValues, copyValues);
        assertNotSame(origValues[0], copyValues[0], "byte[] initial value must be deep-copied");
        assertNotSame(origValues[1], copyValues[1], "Date initial value must be deep-copied");
        assertNotSame(origValues[2], copyValues[2], "StringBuilder initial value must be deep-copied");

        // Mutate original's captured values in place and verify copy still restores pristine initial values.
        ((byte[]) origValues[0])[0] = 99;
        ((Date) origValues[1]).setTime(123L);
        ((StringBuilder) origValues[2]).append("-mutated");

        // Verify writtenValues stay isolated: recording written values on original leaves copy's writtenValues null.
        e1.setBytesId(new byte[] { 10, 20 });
        e1.setDateId(new Date(1_800_000_000_000L));
        e1.setTextId(new StringBuilder("written-1"));
        original.recordWrittenValues();

        final var writtenField = RollbackActionLog.IdSnapshot.class.getDeclaredField("writtenValues");
        writtenField.setAccessible(true);
        assertNotNull(writtenField.get(original));
        assertNull(writtenField.get(copy), "copy must keep writtenValues isolated from original");

        // Application edits e1 after original recorded writtenValues: original leaves e1 alone, copy restores initial values.
        e1.setBytesId(new byte[] { 77, 88 });
        e1.setDateId(new Date(1_900_000_000_000L));
        e1.setTextId(new StringBuilder("app-edit"));
        original.run();
        assertArrayEquals(new byte[] { 77, 88 }, e1.getBytesId());
        assertEquals(1_900_000_000_000L, e1.getDateId().getTime());
        assertEquals("app-edit", e1.getTextId().toString());

        copy.run();
        assertArrayEquals(new byte[] { 1, 2, 3 }, e1.getBytesId());
        assertEquals(1_700_000_000_000L, e1.getDateId().getTime());
        assertEquals("init-1", e1.getTextId().toString());

        // Verify GC slot-clearing stays isolated between original and copy.
        final Key k1 = key(1L, 10);
        final Key k2 = key(2L, 20);
        final RollbackActionLog.IdSnapshot origKeys = RollbackActionLog.captureIdValues(List.of(k1, k2), KEY_ID_PROPS, KEY_INFO);
        final RollbackActionLog.IdSnapshot copyKeys = origKeys.copyInitialValues();

        final var entityRefsField = RollbackActionLog.IdSnapshot.class.getDeclaredField("entityRefs");
        entityRefsField.setAccessible(true);
        final WeakReference<?>[] origRefs = (WeakReference<?>[]) entityRefsField.get(origKeys);
        final WeakReference<?>[] copyRefs = (WeakReference<?>[]) entityRefsField.get(copyKeys);
        assertNotSame(origRefs, copyRefs);

        // Simulate slot 1 collection on origKeys only (distinct cleared ref so copyKeys keeps k2 live).
        origRefs[1] = new WeakReference<>(null);
        final var purgeMethod = RollbackActionLog.IdSnapshot.class.getDeclaredMethod("purgeCollectedEntities");
        purgeMethod.setAccessible(true);
        assertFalse((Boolean) purgeMethod.invoke(origKeys));

        assertNull(origRefs[1], "origKeys slot 1 must be nulled after purge");
        assertNotNull(copyRefs[1], "copyKeys slot 1 must remain intact after origKeys purge");
        assertSame(k2, copyRefs[1].get());

        final Object[] origKeyVals = (Object[]) idValuesField.get(origKeys);
        final Object[] copyKeyVals = (Object[]) idValuesField.get(copyKeys);
        assertNull(origKeyVals[2]);
        assertNull(origKeyVals[3]);
        assertEquals(2L, copyKeyVals[2]);
        assertEquals(20, copyKeyVals[3]);

        k2.setOrderId(999L);
        copyKeys.run();
        assertEquals(2L, k2.getOrderId());
    }

    @Test
    void purgeCollectedEntitiesNullsSlotsSkipsNulledSlotsOnSecondPassAndAllowsRecordWrittenValuesAfterPurge() throws Exception {
        final Key first = key(1L, 10);
        final Key second = key(2L, 20);
        final Key third = key(3L, 30);
        final RollbackActionLog.IdSnapshot snapshot = RollbackActionLog.captureIdValues(List.of(first, second, third), KEY_ID_PROPS, KEY_INFO);

        first.setOrderId(11L);
        second.setOrderId(22L);
        third.setOrderId(33L);
        snapshot.recordWrittenValues();

        final var entityRefsField = RollbackActionLog.IdSnapshot.class.getDeclaredField("entityRefs");
        entityRefsField.setAccessible(true);
        final WeakReference<?>[] refs = (WeakReference<?>[]) entityRefsField.get(snapshot);

        final var idValuesField = RollbackActionLog.IdSnapshot.class.getDeclaredField("idValues");
        idValuesField.setAccessible(true);
        final Object[] idValues = (Object[]) idValuesField.get(snapshot);

        final var writtenField = RollbackActionLog.IdSnapshot.class.getDeclaredField("writtenValues");
        writtenField.setAccessible(true);
        final Object[] writtenValues = (Object[]) writtenField.get(snapshot);

        final var purgeMethod = RollbackActionLog.IdSnapshot.class.getDeclaredMethod("purgeCollectedEntities");
        purgeMethod.setAccessible(true);

        // Pass 1: clear slot 1 and purge -> slot 1 is nulled, idValues & writtenValues cleared, snapshot not empty.
        refs[1].clear();
        assertFalse((Boolean) purgeMethod.invoke(snapshot));
        assertNull(refs[1], "collected entity's WeakReference slot must be nulled");
        assertNotNull(refs[0]);
        assertNotNull(refs[2]);
        assertNull(idValues[2]);
        assertNull(idValues[3]);
        assertNull(writtenValues[2]);
        assertNull(writtenValues[3]);

        // Pass 2: running purge again safely skips already-nulled slot 1 without NPE.
        assertFalse((Boolean) assertDoesNotThrow(() -> purgeMethod.invoke(snapshot)));
        assertNull(refs[1]);
        assertNotNull(refs[0]);
        assertNotNull(refs[2]);

        // recordWrittenValues() works cleanly after slot 1 was purged to null.
        first.setOrderId(100L);
        third.setOrderId(300L);
        assertDoesNotThrow(snapshot::recordWrittenValues);

        // Application edits third after second recordWrittenValues(): first restores, second stays untouched, third preserves edit.
        third.setOrderId(999L);
        snapshot.run();
        assertEquals(1L, first.getOrderId());
        assertEquals(22L, second.getOrderId());
        assertEquals(999L, third.getOrderId());

        // Pass 3: clearing remaining live slots causes purgeCollectedEntities() to return true and null every slot.
        refs[0].clear();
        refs[2].clear();
        assertTrue((Boolean) purgeMethod.invoke(snapshot));
        assertNull(refs[0]);
        assertNull(refs[1]);
        assertNull(refs[2]);
    }

    @Test
    void completeNestedRollbackRemovesCompletedMarkAndInnerMarksImmediately() {
        final RollbackActionLog log = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final Object enclosingScope = new Object();
        final Object nestedScope = new Object();
        final Object innerSavepoint = new Object();

        // Case 1: completed nested mark with actions and inner mark after it; enclosing mark stays intact.
        log.add(() -> ran.add("before-enclosing"));
        log.mark(enclosingScope);
        log.add(() -> ran.add("before-nested"));
        log.mark(nestedScope);
        log.add(() -> ran.add("nested-1"));
        log.mark(innerSavepoint);
        log.add(() -> ran.add("nested-2"));
        assertEquals(3, log.markCount());

        log.completeNestedRollback(nestedScope, e -> fail(e));
        assertEquals(List.of("nested-2", "nested-1"), ran);
        assertEquals(1, log.markCount(), "only enclosing mark should remain");

        // Case 2: completed mark sitting at the tail with no entries after it drops markCount to 0 immediately.
        log.completeNestedRollback(enclosingScope, e -> fail(e));
        assertEquals(List.of("nested-2", "nested-1", "before-nested"), ran);
        assertEquals(0, log.markCount(), "last completed mark must be removed even with no suffix");
        assertEquals(1, log.size(), "pre-savepoint action must be preserved");

        ran.clear();
        log.runNewestFirst(e -> fail(e));
        assertEquals(List.of("before-enclosing"), ran);
    }

    @Test
    void completedNestedSavepointCannotConsumeWorkRegisteredByItsOwnRollbackCallback() {
        final var log = new RollbackActionLog();
        final Object nested = new Object();
        final List<String> calls = new ArrayList<>();
        log.mark(nested);
        log.add(() -> {
            calls.add("nested");
            log.add(() -> calls.add("later"));
            log.completeNestedRollback(nested, failure -> fail(failure));
        });

        log.completeNestedRollback(nested, failure -> fail(failure));
        assertEquals(List.of("nested"), calls);
        log.runNewestFirst(failure -> fail(failure));
        assertEquals(List.of("nested", "later"), calls);
    }

    @Test
    void trackedNestedRollbackCanStillFindItsBoundaryAfterSpringReleasesTheJdbcSavepoint() throws ReflectiveOperationException {
        final var log = new RollbackActionLog();
        final Object nested = new Object();
        final AtomicInteger calls = new AtomicInteger();
        log.add(() -> fail("The enclosing scope is still active"));
        final var mark = log.mark(new Object());
        mark.bindToScope(new WeakReference<>(nested));

        // Spring can release its JDBC object before afterRollback reports the nested status.
        final var field = mark.getClass().getDeclaredField("savepointRef");
        field.setAccessible(true);
        ((WeakReference<?>) field.get(mark)).clear();
        for (int i = 0; i < RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            log.add(calls::incrementAndGet);
        }

        log.completeNestedRollback(nested, failure -> fail(failure));
        assertEquals(RollbackActionLog.MIN_PURGE_THRESHOLD, calls.get());
        assertEquals(1, log.size());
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
        mark.bindToScope(new WeakReference<>(scope));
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

    // ---- IdSnapshot: array component types, restored mutable ID copy isolation, and accessor failure resilience ----

    public static final class CompositeArrayKey {
        public Object[] id;
        public int version;
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void changingTheArrayTypeIsAnApplicationEditEvenWithEqualElements(final boolean nested) {
        final CompositeArrayKey key = new CompositeArrayKey();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(key), List.of("id", "version"), ParserUtil.getBeanInfo(CompositeArrayKey.class));
        key.id = nested ? new Object[] { new String[] { "x" } } : new String[] { "x" };
        key.version = 1;
        snapshot.recordWrittenValues();

        final Object[] edited = nested ? new Object[] { new Object[] { "x" } } : new Object[] { "x" };
        key.id = edited;
        snapshot.run();

        assertSame(edited, key.id);
        assertEquals(1, key.version);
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

    public static final class AtomicIdEntity {
        private AtomicLong id;

        public AtomicLong getId() {
            return id;
        }

        public void setId(final AtomicLong id) {
            this.id = id;
        }
    }

    public static final class DirectBinaryIdEntity {
        private byte[] id;

        public byte[] getId() {
            return id;
        }

        public void setId(final byte[] id) {
            this.id = id;
        }
    }

    @Test
    void inPlaceEditOfRestoredAtomicIdDoesNotChangeCopiedInitialValues() {
        final AtomicIdEntity entity = new AtomicIdEntity();
        entity.id = new AtomicLong(1);
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), ParserUtil.getBeanInfo(AtomicIdEntity.class));

        entity.id = new AtomicLong(5); // the insert writes a generated ID
        snapshot.run(); // a nested rollback puts the captured ID back
        assertEquals(1L, entity.id.get());

        entity.id.set(7); // a generator finishes by assigning the restored ID object in place
        final var copy = snapshot.copyInitialValues();
        copy.run(); // the outer rollback

        assertEquals(1L, entity.id.get());
    }

    @Test
    void inPlaceEditOfRestoredBinaryIdDoesNotChangeCopiedInitialValues() {
        final DirectBinaryIdEntity entity = new DirectBinaryIdEntity();
        entity.id = new byte[] { 1 };
        final var snapshot = RollbackActionLog.captureIdValues(List.of(entity), List.of("id"), ParserUtil.getBeanInfo(DirectBinaryIdEntity.class));

        entity.id = new byte[] { 5 };
        snapshot.run();
        assertArrayEquals(new byte[] { 1 }, entity.id);

        entity.id[0] = 7;
        snapshot.copyInitialValues().run();

        assertArrayEquals(new byte[] { 1 }, entity.id);
    }

    @Test
    void idSnapshotRun_failingSetter_stillRestoresOtherIdPartsAndEntities() {
        final RestoreEntity first = new RestoreEntity();
        final RestoreEntity second = new RestoreEntity();
        final RollbackActionLog.IdSnapshot snapshot = restoreSnapshot(first, second);
        first.storedId = 1L;
        first.storedPart = 2;
        second.storedId = 3L;
        second.storedPart = 4;
        snapshot.recordWrittenValues();
        first.setterFailure = new IllegalStateException("setter failed");

        final RuntimeException failure = assertThrows(RuntimeException.class, snapshot::run);

        assertSame(first.setterFailure, rootCause(failure));
        assertEquals(1L, first.storedId);
        assertEquals(0, first.storedPart);
        assertNull(second.storedId);
        assertEquals(0, second.storedPart);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void idSnapshotRun_restoresAnUnchangedPartResetByAnEarlierSetter(final boolean failAfterReset) {
        final RestoreEntity entity = new RestoreEntity();
        final long originalId = 9_007_199_254_740_993L;
        entity.storedId = originalId;
        entity.storedPart = 42;
        final RollbackActionLog.IdSnapshot snapshot = restoreSnapshot(entity);
        entity.storedId = originalId + 1;
        snapshot.recordWrittenValues();

        // The snapshot restores id before part. Changing the owning ID invalidates the dependent part.
        final IllegalStateException failure = new IllegalStateException("failed after resetting part");
        entity.afterIdAssignment = () -> {
            entity.storedPart = 0;
            if (failAfterReset) {
                throw failure;
            }
        };

        if (failAfterReset) {
            assertSame(failure, rootCause(assertThrows(RuntimeException.class, snapshot::run)));
        } else {
            snapshot.run();
        }

        assertEquals(originalId, entity.storedId);
        assertEquals(42, entity.storedPart);
    }

    @Test
    void idSnapshotRun_failingWrittenValueCheck_stillRestoresLaterEntities() {
        final RestoreEntity first = new RestoreEntity();
        final RestoreEntity second = new RestoreEntity();
        final RollbackActionLog.IdSnapshot snapshot = restoreSnapshot(first, second);
        first.storedId = 1L;
        second.storedId = 2L;
        snapshot.recordWrittenValues();
        first.getterFailure = new IllegalStateException("getter failed");

        final RuntimeException failure = assertThrows(RuntimeException.class, snapshot::run);

        assertSame(first.getterFailure, rootCause(failure));
        assertEquals(1L, first.storedId);
        assertNull(second.storedId);
    }

    @Test
    void idSnapshotRun_multipleFailures_reportsSuppressedFailuresAfterRestoringRemainingEntities() {
        final RestoreEntity first = new RestoreEntity();
        final RestoreEntity second = new RestoreEntity();
        final RestoreEntity third = new RestoreEntity();
        final RollbackActionLog.IdSnapshot snapshot = restoreSnapshot(first, second, third);
        first.storedId = 1L;
        second.storedId = 2L;
        third.storedId = 3L;
        first.setterFailure = new IllegalStateException("first setter failed");
        second.setterFailure = new IllegalStateException("second setter failed");

        final RuntimeException failure = assertThrows(RuntimeException.class, snapshot::run);

        assertSame(first.setterFailure, rootCause(failure));
        assertEquals(1, failure.getSuppressed().length);
        assertSame(second.setterFailure, rootCause(failure.getSuppressed()[0]));
        assertNull(third.storedId);
    }

    // An accessor can pass an undeclared checked exception through unwrapped (e.g. Kotlin or sneaky throw);
    // restoring must continue for the remaining entities and rethrow the failure as is.
    @Test
    void idSnapshotRun_undeclaredCheckedSetterFailure_stillRestoresLaterEntitiesAndIsRethrownAsIs() {
        final RestoreHolder first = new RestoreHolder();
        final RestoreHolder second = new RestoreHolder();
        final RollbackActionLog.IdSnapshot snapshot = passThroughSnapshot(first, second);
        first.id = 1L;
        second.id = 2L;
        snapshot.recordWrittenValues();
        first.setterFailure = new IOException("setter failed");

        assertSame(first.setterFailure, assertThrows(IOException.class, snapshot::run));

        assertEquals(1L, first.id);
        assertNull(second.id);
    }

    // A getter's undeclared checked exception during recordWrittenValues must still record the remaining entities
    // so subsequent application edits are preserved on rollback.
    @Test
    void idSnapshotRecordWrittenValues_undeclaredCheckedGetterFailure_stillRecordsTheOtherEntities() {
        final RestoreHolder first = new RestoreHolder();
        final RestoreHolder second = new RestoreHolder();
        final RollbackActionLog.IdSnapshot snapshot = passThroughSnapshot(first, second);
        first.id = 1L;
        second.id = 2L;
        first.getterFailure = new IOException("getter failed");

        assertSame(first.getterFailure, assertThrows(IOException.class, snapshot::recordWrittenValues));

        first.getterFailure = null;
        second.id = 99L; // set by the application after the insert

        snapshot.run();

        assertEquals(1L, first.id); // its written values are unknown: left alone
        assertEquals(99L, second.id);
    }

    @ParameterizedTest
    @ValueSource(strings = { "record", "check", "restore" })
    void idSnapshot_fatalAccessorFailureIsPreservedAndLaterEntitiesAreStillProcessed(final String phase) {
        final RestoreHolder first = new RestoreHolder();
        final RestoreHolder second = new RestoreHolder();
        final RestoreHolder third = new RestoreHolder();
        final var snapshot = passThroughSnapshot(first, second, third);
        first.id = 1L;
        second.id = 2L;
        third.id = 3L;
        final IllegalStateException ordinary = new IllegalStateException("first accessor");
        final InternalError fatal = new InternalError("second accessor");
        if (!phase.equals("record")) {
            snapshot.recordWrittenValues();
        }
        if (phase.equals("restore")) {
            first.setterFailure = ordinary;
            second.setterFailure = fatal;
        } else {
            first.getterFailure = ordinary;
            second.getterFailure = fatal;
        }

        assertSame(fatal, assertThrows(InternalError.class, phase.equals("record") ? snapshot::recordWrittenValues : snapshot::run));
        assertEquals(List.of(ordinary), List.of(fatal.getSuppressed()));
        if (phase.equals("record")) {
            first.getterFailure = null;
            second.getterFailure = null;
            snapshot.run();
        }
        assertEquals(1L, first.id);
        assertEquals(2L, second.id);
        assertNull(third.id);
    }

    private static RollbackActionLog.IdSnapshot passThroughSnapshot(final RestoreHolder... holders) {
        final PropInfo idInfo = mock(PropInfo.class);
        when(idInfo.getPropValue(any())).thenAnswer(invocation -> {
            final RestoreHolder holder = invocation.getArgument(0);

            if (holder.getterFailure != null) {
                throw holder.getterFailure;
            }

            return holder.id;
        });
        doAnswer(invocation -> {
            final RestoreHolder holder = invocation.getArgument(0);

            if (holder.setterFailure != null) {
                throw holder.setterFailure;
            }

            holder.id = invocation.getArgument(1);
            return null;
        }).when(idInfo).setPropValue(any(), any());

        final BeanInfo beanInfo = mock(BeanInfo.class);
        when(beanInfo.getPropInfo("id")).thenReturn(idInfo);

        return RollbackActionLog.captureIdValues(List.of(holders), List.of("id"), beanInfo);
    }

    @Test
    void savepointReservationAndMark_obsolescenceAndScopeMatchingCoverClearedReferences() throws Exception {
        final Object scopeA = new Object();
        final Object scopeB = new Object();

        // 1. SavepointReservation.isObsolete() when not cancelled but scopeRef is cleared.
        final var reservation = new RollbackActionLog.SavepointReservation(scopeA);
        assertFalse(reservation.isObsolete());
        final var resScopeRef = RollbackActionLog.SavepointReservation.class.getDeclaredField("scopeRef");
        resScopeRef.setAccessible(true);
        ((WeakReference<?>) resScopeRef.get(reservation)).clear();
        assertTrue(reservation.isObsolete());

        // 2. SavepointMark.belongsTo() branches via releaseMark():
        //    discarded mark, unconfirmed reservation (matching vs non-matching), plain mark (no scope vs matching/non-matching).
        final RollbackActionLog log = new RollbackActionLog();
        final var discardedMark = log.mark(new Object(), true);
        discardedMark.discard();

        final var resA = new RollbackActionLog.SavepointReservation(scopeA);
        final var resMark = log.mark(resA); // unconfirmed reservation mark

        final Object plainSp = new Object();
        final var plainNoScope = log.mark(plainSp, true);

        final Object boundSp = new Object();
        final var plainBound = log.mark(boundSp, true);
        plainBound.bindToScope(new WeakReference<>(scopeA));

        // Non-matching release visits discardedMark (!discarded), resMark (reservation.isFor false),
        // plainNoScope (nestedScope == null), and plainBound (nestedScope.refersTo false).
        log.releaseMark(scopeB);
        assertFalse(resMark.isObsolete());
        assertFalse(plainNoScope.isObsolete());
        assertFalse(plainBound.isObsolete());

        // Matching release discards plainBound via nestedScope.refersTo(scopeA), then resMark via reservation.isFor(scopeA).
        log.releaseMark(scopeA);
        assertTrue(plainBound.isObsolete());
        assertFalse(resMark.isObsolete());
        log.releaseMark(scopeA);
        assertTrue(resMark.isObsolete());

        // 3. SavepointMark.isBoundToNestedScope() via runNewestFirstSinceKnownMark():
        //    (a) confirmed reservation mark defers actions, (b) active mark with cleared nestedScope runs actions immediately.
        final RollbackActionLog deferredLog = new RollbackActionLog();
        final List<String> ran = new ArrayList<>();
        final var confirmedRes = new RollbackActionLog.SavepointReservation(scopeA);
        confirmedRes.confirm();
        deferredLog.mark(confirmedRes);
        deferredLog.add(() -> ran.add("after-confirmed-res"));
        assertTrue(deferredLog.runNewestFirstSinceKnownMark(scopeA, e -> fail(e)));
        assertEquals(List.of(), ran, "confirmed reservation mark is bound to a nested scope and defers rollback");

        final RollbackActionLog clearedScopeLog = new RollbackActionLog();
        final Object liveSp = new Object();
        final var clearedScopeMark = clearedScopeLog.mark(liveSp, true);
        final WeakReference<Object> clearedScopeRef = new WeakReference<>(scopeB);
        clearedScopeRef.clear();
        clearedScopeMark.bindToScope(clearedScopeRef);
        clearedScopeLog.add(() -> ran.add("after-cleared-scope"));
        assertTrue(clearedScopeLog.runNewestFirstSinceKnownMark(liveSp, e -> fail(e)));
        assertEquals(List.of("after-cleared-scope"), ran, "active mark with cleared nestedScope runs actions immediately");

        // 4. SavepointMark.isObsolete() for active == true and active == false across savepointRef/nestedScope states.
        final var markSpRef = RollbackActionLog.SavepointMark.class.getDeclaredField("savepointRef");
        markSpRef.setAccessible(true);

        // Active marks: obsolete only when savepointRef is cleared AND (nestedScope == null || nestedScope cleared).
        final var activeNoScope = new RollbackActionLog.SavepointMark(new Object(), true);
        assertFalse(activeNoScope.isObsolete());
        ((WeakReference<?>) markSpRef.get(activeNoScope)).clear();
        assertTrue(activeNoScope.isObsolete());

        final var activeWithScope = new RollbackActionLog.SavepointMark(new Object(), true);
        final WeakReference<Object> activeScopeRef = new WeakReference<>(scopeA);
        activeWithScope.bindToScope(activeScopeRef);
        ((WeakReference<?>) markSpRef.get(activeWithScope)).clear();
        assertFalse(activeWithScope.isObsolete(), "live nestedScope keeps active mark alive after savepoint GC");
        activeScopeRef.clear();
        assertTrue(activeWithScope.isObsolete(), "active mark becomes obsolete once both savepoint and nestedScope are cleared");

        // Inactive (pending) marks: obsolete when savepointRef is cleared OR (nestedScope != null && nestedScope cleared).
        final var inactiveNoScope = new RollbackActionLog.SavepointMark(new Object(), false);
        assertFalse(inactiveNoScope.isObsolete());
        ((WeakReference<?>) markSpRef.get(inactiveNoScope)).clear();
        assertTrue(inactiveNoScope.isObsolete());

        final var inactiveWithScope = new RollbackActionLog.SavepointMark(new Object(), false);
        final WeakReference<Object> inactiveScopeRef = new WeakReference<>(scopeA);
        inactiveWithScope.bindToScope(inactiveScopeRef);
        assertFalse(inactiveWithScope.isObsolete(), "live savepoint and live nestedScope keep pending mark alive");
        inactiveScopeRef.clear();
        assertTrue(inactiveWithScope.isObsolete(), "cleared nestedScope makes pending mark obsolete even with live savepoint");
    }

    private static final class RestoreHolder {
        private Object id;
        private Throwable getterFailure;
        private Throwable setterFailure;
    }

    private static RollbackActionLog.IdSnapshot restoreSnapshot(final RestoreEntity... entities) {
        return RollbackActionLog.captureIdValues(List.of(entities), List.of("id", "part"), ParserUtil.getBeanInfo(RestoreEntity.class));
    }

    private static Throwable rootCause(final Throwable failure) {
        Throwable result = failure;
        while (result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    public static final class RestoreEntity {
        private Long storedId;
        private int storedPart;
        private RuntimeException getterFailure;
        private RuntimeException setterFailure;
        private Runnable afterIdAssignment;

        public Long getId() {
            if (getterFailure != null) {
                throw getterFailure;
            }
            return storedId;
        }

        public void setId(final Long id) {
            if (setterFailure != null) {
                throw setterFailure;
            }
            this.storedId = id;
            if (afterIdAssignment != null) {
                afterIdAssignment.run();
            }
        }

        public int getPart() {
            return storedPart;
        }

        public void setPart(final int part) {
            this.storedPart = part;
        }
    }
}
