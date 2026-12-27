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

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.N;

/**
 * The rollback actions registered with one transaction: an undo log of in-memory changes tied to the transaction's work,
 * such as the generated IDs that inserts write back onto their entities.
 *
 * <p>The actions run newest first. An action typically restores a snapshot taken just before a change, so when the same
 * object is changed several times within the transaction, undoing the snapshots in reverse leaves the oldest one, the state
 * before the transaction, in place. Not thread-safe: a transaction registers and runs its actions on its own thread.</p>
 *
 * <p>A transaction that rolls back to a savepoint undoes only the work since that savepoint: {@link #mark(Object)} records
 * the savepoint's position in the log; {@link #runNewestFirstSince(Object, Consumer)} runs the actions registered after a
 * manual savepoint, whereas a tracked Spring {@code PROPAGATION_NESTED} savepoint defers running those actions until
 * {@link #completeNestedRollback(Object, Consumer)} is called after the database savepoint rollback succeeds, leaving the
 * earlier actions for the enclosing transaction's outcome. A participating transaction rolled back while such a savepoint is
 * open undoes only the work since the newest open savepoint right away (see
 * {@link #runNewestFirstSinceNewestMark(Object, Consumer)}): the enclosing transaction may still commit its own work.</p>
 */
final class RollbackActionLog {

    /** Initial purge threshold and lower bound when a purge or partial rollback shrinks the log. */
    static final int MIN_PURGE_THRESHOLD = 256;

    private ArrayList<Entry> entries = new ArrayList<>();

    private int purgeThreshold = MIN_PURGE_THRESHOLD;

    /** The number of savepoint marks among {@link #entries}. */
    private int marks;

    /** Creates an empty rollback log with no savepoint marks. */
    RollbackActionLog() {
    }

    /**
     * Appends an action without a tag.
     *
     * @param action the action to run if the transaction rolls back; must not be {@code null}
     * @throws IllegalArgumentException if {@code action} is {@code null}
     */
    void add(final Runnable action) {
        add(null, action);
    }

    /**
     * Appends an action tagged with what it depends on (e.g. the data source of the work it undoes), so that the actions of
     * one tag can be run before the others (see {@link #runNewestFirst(Object, Consumer)}).
     *
     * @param tag the tag, compared by identity; {@code null} for none
     * @param action the action to run if the transaction rolls back; must not be {@code null}
     * @throws IllegalArgumentException if {@code action} is {@code null}
     */
    void add(final Object tag, final Runnable action) {
        N.checkArgNotNull(action, cs.action);
        purgeIfNeeded();

        entries.add(new Entry(tag, action));
    }

    /**
     * Drops the obsolete entries once the log has reached the purge threshold.
     */
    private void purgeIfNeeded() {
        if (entries.size() >= purgeThreshold) {
            // Purge ID payloads for collected entities and marks for released savepoints in the same pass.
            // Manual savepoints have no release callback, but a collected savepoint can no longer be rolled back to.
            entries.removeIf(entry -> {
                if (entry.action() instanceof final SavepointMark mark && mark.isObsolete()) {
                    marks--;
                    return true;
                }
                return entry.action() instanceof final IdSnapshot snapshot && snapshot.purgeCollectedEntities();
            });
            purgeThreshold = Math.clamp(2L * entries.size(), MIN_PURGE_THRESHOLD, Integer.MAX_VALUE);
        }
    }

    private void lowerPurgeThreshold() {
        // A large batch can leave a tiny outer transaction after rollback. Do not wait for
        // the log to regain its old size before dropping subsequent obsolete snapshots.
        if (entries.size() < purgeThreshold / 2) {
            purgeThreshold = Math.max(MIN_PURGE_THRESHOLD, entries.size() * 2);
        }
    }

    /**
     * Records the position of a savepoint created now: {@link #runNewestFirstSince(Object, Consumer)} runs the actions added
     * after this point for a manual savepoint, while a mark bound to a tracked {@code PROPAGATION_NESTED} scope runs its
     * actions in {@link #completeNestedRollback(Object, Consumer)} once the database savepoint rollback succeeds. A mark takes
     * no part in {@link #size()}. A confirmed boundary is held weakly and can be purged after release or when neither
     * the savepoint nor its associated Spring transaction status is reachable. A retained manual savepoint keeps
     * its mark because it has no release callback.
     *
     * @param savepoint the savepoint, compared by identity; must not be {@code null}
     * @return this log's mark, which can be transferred to the actual owner of a nested transaction
     * @throws IllegalArgumentException if {@code savepoint} is {@code null}
     */
    SavepointMark mark(final Object savepoint) {
        return mark(savepoint, true);
    }

    /** An inactive mark reserves the exact boundary until Spring confirms which manager owns it. */
    SavepointMark mark(final Object savepoint, final boolean active) {
        final SavepointMark mark = new SavepointMark(savepoint, active);
        addMark(mark);
        return mark;
    }

    /** Adds a per-log mark backed by a shared cross-manager reservation decision. */
    SavepointMark mark(final SavepointReservation reservation) {
        final SavepointMark mark = new SavepointMark(reservation);
        addMark(mark);
        return mark;
    }

    /** Appends a mark to this log, purging obsolete entries when needed. */
    void addMark(final SavepointMark mark) {
        // Purged here too: a transaction that loops over nested scopes without inserting anything only adds marks, which grew
        // without limit, as the purge ran only when an action was added.
        purgeIfNeeded();

        entries.add(new Entry(null, mark));
        marks++;
    }

    /**
     * Discards the newest mark recorded for {@code scope} (a savepoint, or the nested transaction status it is bound to) once
     * the savepoint has been released: the actions added after it stay, for the enclosing transaction's outcome. The mark is
     * discarded rather than left to the garbage collector, as a completed nested status and its JDBC savepoint may both remain
     * reachable, and neither protects earlier actions any more. A {@code null} or unknown {@code scope} does nothing.
     *
     * @param scope the released savepoint or nested transaction status, compared by identity
     */
    void releaseMark(final Object scope) {
        if (marks == 0 || scope == null) {
            return;
        }

        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).action() instanceof final SavepointMark mark && (mark.isFor(scope) || mark.belongsTo(scope))) {
                mark.discard();
                return;
            }
        }
    }

    /**
     * Returns the number of registered actions (savepoint marks not counted).
     *
     * @return the number of actions that would run
     */
    int size() {
        return entries.size() - marks;
    }

    /**
     * Returns the number of savepoint marks held, including obsolete marks until the next purge.
     * A zero count lets a participating transaction drain the entire log directly.
     *
     * @return the number of marks among the entries
     */
    int markCount() {
        return marks;
    }

    /**
     * Runs the actions newest first and empties the log, so that each action runs at most once. A failing action does not
     * stop the remaining ones: its failure (any {@code Throwable}, also a checked exception thrown without being declared)
     * is passed to {@code failureHandler}, after restoring the thread's interrupt flag for an {@link InterruptedException}.
     * If the handler itself fails, its first failure is rethrown after all actions have been attempted.
     * A {@link VirtualMachineError} from a failed handler or the action it could not report takes precedence.
     *
     * @param failureHandler receives the failure of each action that throws
     */
    void runNewestFirst(final Consumer<? super Throwable> failureHandler) {
        // Detach the log before callbacks can register more actions. This also avoids copying the entire log.
        final ArrayList<Entry> toRun = entries;
        entries = new ArrayList<>();
        purgeThreshold = MIN_PURGE_THRESHOLD;
        marks = 0;

        run(toRun, 0, failureHandler);
    }

    /**
     * Runs the actions added after the mark of a manual {@code savepoint} (see {@link #mark(Object)}) newest first and removes
     * them from the log; the actions added before the mark stay, for the transaction's outcome, and so does the mark: a
     * programmatic savepoint stays usable after a rollback to it, and a later rollback to it must again undo only the work
     * since it (marks of savepoints created after it go with the actions). If the matching mark is bound to a live tracked
     * {@code PROPAGATION_NESTED} scope, the mark and the actions added after it are left intact rather than run immediately so
     * {@link #completeNestedRollback(Object, Consumer)} can run them once the database savepoint rollback succeeds. Without a
     * mark for {@code savepoint}, every action runs: the log was then started after the savepoint was created (a
     * synchronization registered inside the nested transaction), so all of its actions belong to work since the savepoint. A
     * {@code null} savepoint runs nothing and keeps the log as it is. A failing action does not stop the remaining ones: its
     * failure is passed to {@code failureHandler}.
     *
     * @param savepoint the savepoint the transaction rolls back to, compared by identity; {@code null} runs nothing
     * @param failureHandler receives the failure of each action that throws
     */
    void runNewestFirstSince(final Object savepoint, final Consumer<? super Throwable> failureHandler) {
        // WHY: no savepoint identifies the work to undo, and running every action (as for a missing mark) would also put back
        // the IDs of work before the savepoint, whose rows survive. Spring never reports a rollback to a null savepoint.
        if (savepoint != null && !runNewestFirstSinceKnownMark(savepoint, failureHandler)) {
            runNewestFirst(failureHandler);
        }
    }

    /**
     * As {@link #runNewestFirstSince(Object, Consumer)}, but only if this log holds a mark for {@code savepoint}: a tracked
     * owner sees each of its savepoints, so a missing mark can belong to another owner's log, and nothing runs then.
     *
     * @param savepoint the savepoint the transaction rolls back to, compared by identity
     * @param failureHandler receives the failure of each action that throws
     * @return {@code true} if a mark for {@code savepoint} was found, whether its actions ran now or wait for
     *         {@link #completeNestedRollback(Object, Consumer)}; {@code false} if none was, and nothing ran
     */
    boolean runNewestFirstSinceKnownMark(final Object savepoint, final Consumer<? super Throwable> failureHandler) {
        if (marks == 0) {
            return false;
        }

        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).action() instanceof final SavepointMark mark && mark.isFor(savepoint)) {
                // WHY skip detachAndRunAfter when bound to a tracked PROPAGATION_NESTED scope: Spring triggers
                // TransactionSynchronization.savepointRollback() BEFORE Connection.rollback(savepoint). Running
                // rollback actions here would erase IDs of rows that survive if the JDBC rollback fails, and
                // would miss rows inserted by lower-precedence savepointRollback callbacks that the JDBC rollback
                // then discards. SpringTransactionTracker.afterRollback() calls completeNestedRollback() once the
                // database savepoint rollback has actually succeeded. Manual (unscoped) savepoints have no
                // afterRollback callback and still run here (retaining the mark for repeated rollbacks).
                if (!mark.isBoundToNestedScope()) {
                    detachAndRunAfter(i, false, failureHandler);
                }

                return true;
            }
        }

        return false;
    }

    /**
     * Completes a {@code PROPAGATION_NESTED} savepoint rollback after Spring confirms the database savepoint rollback
     * succeeded, detaching and running all actions registered after the savepoint mark (including any registered by
     * lower-precedence {@code savepointRollback} synchronizations before JDBC rolled back the savepoint) and removing
     * the mark. Without a mark for {@code scope} (or with a {@code null} one), nothing runs.
     *
     * @param scope the nested transaction execution status whose savepoint rolled back
     * @param failureHandler receives the failure of each action that throws
     */
    void completeNestedRollback(final Object scope, final Consumer<? super Throwable> failureHandler) {
        if (marks == 0 || scope == null) {
            return;
        }

        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).action() instanceof final SavepointMark mark && (mark.isFor(scope) || (mark.isActive() && mark.belongsTo(scope)))) {
                // Spring has already released this savepoint. A setter can re-enter the log, so it
                // must see the enclosing boundary even while the rolled-back IDs are being restored.
                mark.discard();
                detachAndRunAfter(i, true, failureHandler);

                return;
            }
        }
    }

    private void detachAndRunAfter(final int markIndex, final boolean removeMark, final Consumer<? super Throwable> failureHandler) {
        final int size = entries.size();
        final int firstAction = markIndex + 1;
        if (firstAction == size) {
            if (removeMark) {
                entries.remove(markIndex);
                marks--;
            }
            return;
        }

        // Detach the suffix before callbacks can reenter the log. Copy only the smaller side
        // so rolling back a large batch also releases the oversized list from the live log.
        final int retained = removeMark ? markIndex : firstAction;
        final boolean copyPrefix = retained < size - firstAction;
        final int from = copyPrefix ? 0 : firstAction;
        final int to = copyPrefix ? retained : size;
        final ArrayList<Entry> copy = new ArrayList<>(to - from);
        int copiedMarks = 0;
        for (int i = from; i < to; i++) {
            final Entry entry = entries.get(i);
            copy.add(entry);
            if (entry.action() instanceof SavepointMark) {
                copiedMarks++;
            }
        }

        final ArrayList<Entry> toRun;
        if (copyPrefix) {
            toRun = entries;
            entries = copy;
            marks = copiedMarks;
        } else {
            toRun = copy;
            entries.subList(retained, size).clear();
            marks -= copiedMarks + (removeMark ? 1 : 0);
        }
        lowerPurgeThreshold();
        run(toRun, copyPrefix ? firstAction : 0, failureHandler);
    }

    /**
     * Runs the actions with {@code tag} (compared by identity) that were added after the newest savepoint mark (see
     * {@link #mark(Object)}) newest first and removes them from the log; the other actions stay, those with {@code tag} added
     * before the mark included, for the transaction's outcome or a later rollback to a savepoint, and so does every mark.
     * Without a live mark, every action with {@code tag} runs, as with {@link #runNewestFirst(Object, Consumer)}.
     * A nested status can still identify a confirmed mark after its JDBC savepoint has been collected.
     * A failing action passes its failure to {@code failureHandler} and the remaining actions continue.
     *
     * <p>For a participating transaction rolled back inside an open savepoint scope: the savepoint scope is doomed, so the
     * work since the savepoint is undone right away, while the enclosing transaction may still commit the work before the
     * savepoint (a rollback to the savepoint clears the rollback-only mark it set, except on a JPA transaction), whose actions
     * therefore wait. An untagged local log has no owner synchronization to complete it. If a savepoint
     * turns out to belong to a different transaction, cancelling its reservation resumes the local rollback.</p>
     *
     * @param tag the tag of the actions to run
     * @param failureHandler receives the failure of each action that throws
     */
    void runNewestFirstSinceNewestMark(final Object tag, final Consumer<? super Throwable> failureHandler) {
        runNewestFirstSinceNewestMark(tag, failureHandler, failureHandler);
    }

    /**
     * As {@link #runNewestFirstSinceNewestMark(Object, Consumer)}. For an untagged log whose newest live mark is still
     * unconfirmed, the rest of the rollback is deferred until that mark's reservation is cancelled, and its failures go to
     * {@code deferredFailureHandler}: a pending savepoint can outlive the participant whose rollback initiated these actions.
     *
     * @param tag the tag of the actions to run
     * @param failureHandler receives the failure of each action that runs now
     * @param deferredFailureHandler receives the failure of each action that runs once the reservation is cancelled
     */
    void runNewestFirstSinceNewestMark(final Object tag, final Consumer<? super Throwable> failureHandler,
            final Consumer<? super Throwable> deferredFailureHandler) {
        if (marks == 0) {
            runNewestFirst(tag, failureHandler);
            return;
        }

        for (int i = entries.size() - 1; i >= 0; i--) {
            // A savepoint callback can mark its owner rollback-only before the nested begin has
            // returned. Even an unconfirmed mark must protect earlier rows that may still commit.
            if (entries.get(i).action() instanceof final SavepointMark mark && !mark.isObsolete()) {
                if (!mark.isActive() && tag == null) {
                    // A participant with local actions detaches this log permanently on rollback. If a
                    // listener aborted begin and this was another manager's savepoint, finish the rollback
                    // when that reservation is cancelled. Synchronized logs still follow the owner's outcome.
                    mark.onCancellation(() -> runNewestFirstSinceNewestMark(null, deferredFailureHandler));
                }
                runMatching(entries.subList(i + 1, entries.size()), it -> it == tag, failureHandler);
                return;
            }
        }

        runNewestFirst(tag, failureHandler);
    }

    /**
     * Runs the actions with {@code tag} (compared by identity) newest first and removes them from the log; the other actions
     * stay. A failing action does not stop the remaining ones: its failure is passed to {@code failureHandler}.
     *
     * @param tag the tag of the actions to run
     * @param failureHandler receives the failure of each action that throws
     */
    void runNewestFirst(final Object tag, final Consumer<? super Throwable> failureHandler) {
        runNewestFirstWhere(it -> it == tag, failureHandler);
    }

    /**
     * Runs the actions whose tag matches {@code tagFilter} newest first and removes them from the log; the other actions stay.
     * {@code tagFilter} is tested once per action, so exactly the actions that run are removed. A failing action does not stop
     * the remaining ones: its failure is passed to {@code failureHandler}.
     *
     * @param tagFilter tests the tag ({@code null} for an action without one) of each action
     * @param failureHandler receives the failure of each action that throws
     */
    void runNewestFirstWhere(final Predicate<Object> tagFilter, final Consumer<? super Throwable> failureHandler) {
        runMatching(entries, tagFilter, failureHandler);
    }

    private void runMatching(final List<Entry> candidates, final Predicate<Object> tagFilter, final Consumer<? super Throwable> failureHandler) {
        final ArrayList<Entry> toRun = new ArrayList<>();

        // Compact the ArrayList in place. Keep marks and unmatched entries in order, and detach every
        // match before invoking callbacks so a reentrant rollback cannot run the same action twice.
        candidates.removeIf(entry -> {
            if (entry.action() instanceof SavepointMark || !tagFilter.test(entry.tag())) {
                return false;
            }

            toRun.add(entry);
            return true;
        });

        lowerPurgeThreshold();
        run(toRun, 0, failureHandler);
    }

    private static void run(final ArrayList<Entry> toRun, final int firstAction, final Consumer<? super Throwable> failureHandler) {
        Throwable reportingFailure = null;
        while (toRun.size() > firstAction) {
            try {
                toRun.removeLast().action().run();
            } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception from an ID accessor
                JdbcFailures.restoreInterruptIfInterrupted(e);
                try {
                    failureHandler.accept(e);
                } catch (final Throwable failure) { // NOSONAR
                    // The actions are already detached. If a diagnostic callback aborts this loop, the
                    // remaining entities would keep generated IDs for rows that were just rolled back.
                    final Throwable unreported = JdbcFailures.mergePreservingVmError(failure, e);
                    reportingFailure = JdbcFailures.mergePreservingVmError(reportingFailure, unreported);
                }
            }
        }
        if (reportingFailure != null) {
            throw JdbcFailures.rethrow(reportingFailure);
        }
    }

    /** A registered action and its tag. */
    private record Entry(Object tag, Runnable action) {
    }

    private static void runCancellations(final List<Runnable> pending) {
        Throwable failure = null;
        for (final Runnable cancellation : pending) {
            try {
                cancellation.run();
            } catch (final Throwable e) { //NOSONAR - finish every participant's deferred rollback
                failure = JdbcFailures.mergePreservingVmError(failure, e);
            }
        }
        if (failure != null) {
            throw JdbcFailures.rethrow(failure);
        }
    }

    /**
     * Shared pending-to-confirmed/cancelled decision for a provisional cross-manager savepoint boundary on an
     * unsynchronized owner. Each participant log creates its own {@link SavepointMark} referencing this decision
     * so completing or releasing one participant's mark never invalidates sibling participants' marks.
     *
     * <p>The nested scope is held weakly, and any deferred cancellation callbacks are cleared on confirmation or
     * cancellation so a resolved reservation retains no application objects.</p>
     */
    static final class SavepointReservation {
        private final WeakReference<Object> scopeRef;
        private boolean confirmed;
        private boolean cancelled;
        private List<Runnable> cancellations;

        SavepointReservation(final Object scope) {
            scopeRef = new WeakReference<>(N.checkArgNotNull(scope, cs.savepoint));
        }

        /** Confirms the boundary unless it was cancelled already; the deferred cancellation callbacks are dropped. */
        void confirm() {
            if (!cancelled) {
                confirmed = true;
                cancellations = null;
            }
        }

        /**
         * Cancels the boundary, also a confirmed one, and runs the deferred cancellation callbacks once. Every callback runs;
         * the first failure is then rethrown with the later ones suppressed (a {@link VirtualMachineError} takes precedence).
         */
        void cancel() {
            cancelled = true;
            scopeRef.clear();
            if (cancellations != null) {
                final List<Runnable> pending = cancellations;
                cancellations = null;
                runCancellations(pending);
            }
        }

        void onCancellation(final Runnable action) {
            if (cancellations == null) {
                cancellations = new ArrayList<>(1);
            }
            cancellations.add(action);
        }

        boolean isConfirmed() {
            return confirmed && !cancelled;
        }

        boolean isObsolete() {
            return cancelled || scopeRef.refersTo(null);
        }

        boolean isFor(final Object scope) {
            return !cancelled && scope != null && scopeRef.refersTo(scope);
        }
    }

    /**
     * Records a savepoint's position in the log. A JDBC rollback identifies it by the savepoint,
     * while Spring can report completion by the nested transaction status alone.
     */
    static final class SavepointMark implements Runnable {
        private final WeakReference<Object> savepointRef;
        private final SavepointReservation reservation;
        private WeakReference<Object> nestedScope;
        private boolean active;
        private boolean discarded;
        private List<Runnable> cancellations;

        SavepointMark(final Object savepoint, final boolean active) {
            savepointRef = new WeakReference<>(N.checkArgNotNull(savepoint, cs.savepoint));
            reservation = null;
            this.active = active;
        }

        /** Creates a per-log mark following a shared cross-manager {@link SavepointReservation}. */
        SavepointMark(final SavepointReservation reservation) {
            this.reservation = N.checkArgNotNull(reservation, cs.reservation);
            savepointRef = null;
            active = false;
        }

        private void onCancellation(final Runnable action) {
            if (reservation != null) {
                reservation.onCancellation(action);
                return;
            }
            if (cancellations == null) {
                cancellations = new ArrayList<>(1);
            }
            cancellations.add(action);
        }

        /** Removes this mark without changing any later positions in the log or invalidating sibling logs' marks. */
        void discard() {
            discarded = true;
            if (savepointRef != null) {
                savepointRef.clear();
            }
            nestedScope = null;
            if (cancellations != null) {
                final List<Runnable> pending = cancellations;
                cancellations = null;
                runCancellations(pending);
            }
        }

        // A savepoint rollback names the JDBC object, whereas Spring reports nested completion
        // with its transaction status. Keep both identities weak until either event arrives.
        void bindToScope(final WeakReference<Object> scope) {
            nestedScope = scope;
        }

        private boolean isActive() {
            return !discarded && (reservation != null ? reservation.isConfirmed() : active);
        }

        private boolean belongsTo(final Object scope) {
            return !discarded && scope != null && ((reservation != null && reservation.isFor(scope)) || (nestedScope != null && nestedScope.refersTo(scope)));
        }

        /** Whether this mark belongs to a live tracked {@code PROPAGATION_NESTED} scope whose rollback completes in {@code afterRollback}. */
        private boolean isBoundToNestedScope() {
            return !discarded && ((reservation != null && !reservation.isObsolete()) || (nestedScope != null && !nestedScope.refersTo(null)));
        }

        // A null target means no other log needs this boundary.
        void transferTo(final SavepointMark target) {
            discard();
            if (target != null) {
                target.active = true;
                target.cancellations = null;
            }
        }

        @Override
        public void run() {
            // A position, not an action.
        }

        /**
         * Returns whether this is the mark of {@code savepoint}. A collected savepoint matches nothing, not even {@code null}.
         *
         * @param savepoint the savepoint, compared by identity
         * @return {@code true} if this mark was recorded for it
         */
        boolean isFor(final Object savepoint) {
            if (discarded || savepoint == null) {
                return false;
            }
            if (reservation != null) {
                return reservation.isConfirmed() && reservation.isFor(savepoint);
            }
            return active && savepointRef.refersTo(savepoint);
        }

        /**
         * Checks whether the mark was discarded or can no longer be identified or confirmed.
         *
         * @return {@code true} if this mark can be dropped
         */
        boolean isObsolete() {
            if (discarded) {
                return true;
            }
            if (reservation != null) {
                return reservation.isObsolete();
            }
            // Spring can drop its JDBC savepoint before afterRollback identifies the nested status.
            // A confirmed boundary remains usable through either identity. A pending reservation
            // still needs both the savepoint and the status to be confirmed.
            if (active) {
                return savepointRef.refersTo(null) && (nestedScope == null || nestedScope.refersTo(null));
            }
            return savepointRef.refersTo(null) || (nestedScope != null && nestedScope.refersTo(null));
        }
    }

    /**
     * Captures IDs before an insert. Register this action before generating or assigning an ID,
     * then call {@link IdSnapshot#recordWrittenValues()} after each write. A rollback restores the
     * original ID only while the entity still holds all recorded values. A later application edit
     * to any component preserves the entire key, including a change to an array's component type.
     * Entities are referenced weakly so a transaction can release otherwise unreachable rows.
     *
     * <p>Both the captured and the recorded written values copy acyclic arrays recursively and copy {@link java.util.Date} (including
     * JDBC dates, times and timestamps), {@link Calendar}, {@link StringBuilder}, {@link StringBuffer}
     * and exact instances of {@link AtomicInteger}, {@link AtomicLong} and {@link AtomicBoolean}.
     * Other ID values, including array elements, must be immutable.</p>
     *
     * @param entities the entities whose ID values are captured
     * @param idPropNameList the ID property names of the entity class
     * @param entityInfo the bean information for the entity class
     * @return the action that restores the captured ID values
     * @throws IllegalArgumentException if an element of {@code entities} is {@code null}; a failing ID getter's exception
     *         propagates as it is
     */
    static IdSnapshot captureIdValues(final Collection<?> entities, final List<String> idPropNameList, final BeanInfo entityInfo) {
        return new IdSnapshot(entities, idPropNameList, entityInfo);
    }

    /**
     * The ID property values of some entities before an insert; see {@link #captureIdValues(Collection, List, BeanInfo)}.
     */
    static final class IdSnapshot implements Runnable {
        private final PropInfo[] idPropInfos;
        private final WeakReference<?>[] entityRefs;
        // Store ID parts consecutively. Large batches previously needed a separate array per entity
        // for both the original and the written values, even for a single-column key.
        private final Object[] idValues;

        /**
         * The ID values the insert wrote, per entity, once recorded (see {@link #recordWrittenValues()}); {@code null} before.
         */
        private Object[] writtenValues;
        private boolean consumed;

        /**
         * Marks, in {@link #writtenValues}, an entity whose ID values could not be read when they were recorded: {@link #run()}
         * leaves it alone, as it can't tell whether the application has set another ID since.
         */
        private static final Object UNKNOWN = new Object();

        /**
         * Captures the current ID values while retaining only weak references to their entities.
         *
         * @param entities the entities whose IDs are captured
         * @param idPropNameList the ID properties to capture, in restoration order
         * @param entityInfo the bean metadata used to read and restore those properties
         * @throws IllegalArgumentException if an entity is {@code null}
         */
        IdSnapshot(final Collection<?> entities, final List<String> idPropNameList, final BeanInfo entityInfo) {
            idPropInfos = new PropInfo[idPropNameList.size()];

            for (int j = 0; j < idPropInfos.length; j++) {
                idPropInfos[j] = entityInfo.getPropInfo(idPropNameList.get(j));
            }

            entityRefs = new WeakReference<?>[entities.size()];
            idValues = new Object[Math.multiplyExact(entityRefs.length, idPropInfos.length)];
            int i = 0;

            for (final Object entity : entities) {
                // Rejected as an invalid argument, as the ID getters of the inserts do: reading a null element's ID values
                // failed with a NullPointerException.
                N.checkArgNotNull(entity, cs.entity);

                entityRefs[i] = new WeakReference<>(entity);
                readIdValues(entity, idValues, i++ * idPropInfos.length);
            }
        }

        private IdSnapshot(final PropInfo[] idPropInfos, final WeakReference<?>[] entityRefs, final Object[] idValues) {
            this.idPropInfos = idPropInfos;
            this.entityRefs = entityRefs;
            this.idValues = idValues;
        }

        /**
         * Returns an independent snapshot holding the same captured initial ID values without re-invoking entity getters.
         * Mutable {@link #writtenValues} tracking and GC slot-clearing stay isolated between the two snapshots.
         *
         * @return a fresh snapshot sharing the captured initial ID values
         */
        IdSnapshot copyInitialValues() {
            final Object[] copiedValues = new Object[idValues.length];
            for (int i = 0; i < idValues.length; i++) {
                copiedValues[i] = copyIdValue(idValues[i]);
            }
            return new IdSnapshot(idPropInfos, entityRefs.clone(), copiedValues);
        }

        /**
         * Returns whether {@link #run()} has been called: the snapshot has then left its log, so a write after that needs a
         * fresh snapshot (see {@link #copyInitialValues()}) registered to be undone.
         *
         * @return {@code true} once {@link #run()} has been called
         */
        boolean wasConsumed() {
            return consumed;
        }

        private void readIdValues(final Object entity, final Object[] target, final int offset) {
            for (int j = 0; j < idPropInfos.length; j++) {
                target[offset + j] = copyIdValue(idPropInfos[j].getPropValue(entity));
            }
        }

        // Batch reads also need a stable ID if an override edits a mutable key in place.
        static Object copyIdValue(final Object value) {
            if (value == null) {
                return null;
            } else if (value instanceof final byte[] bytes) {
                return bytes.clone();
            } else if (value instanceof final java.util.Date date) {
                // Date.clone preserves JDBC subtypes and Timestamp's sub-millisecond precision.
                return date.clone();
            } else if (value instanceof final Calendar calendar) {
                return calendar.clone();
            } else if (value instanceof final StringBuilder text) {
                return new StringBuilder(text);
            } else if (value instanceof final StringBuffer text) {
                return new StringBuffer(text);
            } else if (value.getClass() == AtomicInteger.class) {
                return new AtomicInteger(((AtomicInteger) value).get());
            } else if (value.getClass() == AtomicLong.class) {
                return new AtomicLong(((AtomicLong) value).get());
            } else if (value.getClass() == AtomicBoolean.class) {
                return new AtomicBoolean(((AtomicBoolean) value).get());
            } else if (value instanceof final Object[] parts) {
                // A shallow clone of e.g. byte[][] would still track in-place edits to its inner arrays.
                final Object[] copy = parts.clone();
                for (int i = 0; i < copy.length; i++) {
                    copy[i] = copyIdValue(copy[i]);
                }
                return copy;
            } else if (value.getClass().isArray()) {
                final int length = Array.getLength(value);
                final Object copy = Array.newInstance(value.getClass().getComponentType(), length);
                System.arraycopy(value, 0, copy, 0, length);
                return copy;
            }

            return value;
        }

        // Builders and atomic scalars use identity equality. Keeping the original reference loses
        // in-place edits, but comparing a copy by identity would skip every legitimate rollback.
        private static boolean sameIdValue(final Object current, final Object saved) {
            if (current == saved) {
                return true;
            } else if (current == null || saved == null) {
                return false;
            } else if (saved instanceof java.util.Date && current instanceof java.util.Date) {
                // WHY exact class check: java.sql.Timestamp.equals(java.util.Date) is asymmetric
                // (Date.equals(Timestamp) returns true for equal millis while Timestamp.equals(Date) returns false),
                // and a subtype change is a distinct ID value.
                return saved.getClass() == current.getClass() && saved.equals(current);
            } else if (saved instanceof final StringBuilder text && current instanceof final StringBuilder other) {
                return text.compareTo(other) == 0;
            } else if (saved instanceof final StringBuffer text && current instanceof final StringBuffer other) {
                return text.compareTo(other) == 0;
            } else if (saved.getClass() == AtomicInteger.class && current.getClass() == AtomicInteger.class) {
                return ((AtomicInteger) saved).get() == ((AtomicInteger) current).get();
            } else if (saved.getClass() == AtomicLong.class && current.getClass() == AtomicLong.class) {
                return ((AtomicLong) saved).get() == ((AtomicLong) current).get();
            } else if (saved.getClass() == AtomicBoolean.class && current.getClass() == AtomicBoolean.class) {
                return ((AtomicBoolean) saved).get() == ((AtomicBoolean) current).get();
            } else if (saved instanceof final Object[] parts && current instanceof final Object[] other) {
                // A replacement String[] and Object[] can have identical contents but expose
                // different ID types. Preserve such application edits, including nested arrays.
                if (parts.getClass() != other.getClass() || parts.length != other.length) {
                    return false;
                }
                for (int i = 0; i < parts.length; i++) {
                    if (!sameIdValue(other[i], parts[i])) {
                        return false;
                    }
                }
                return true;
            }
            return Objects.deepEquals(current, saved);
        }

        /**
         * Drops ID values belonging to collected entities, including those in a partially live batch.
         *
         * @return {@code true} if the entire snapshot can be dropped
         */
        private boolean purgeCollectedEntities() {
            boolean empty = true;
            for (int i = 0; i < entityRefs.length; i++) {
                final WeakReference<?> ref = entityRefs[i];
                if (ref == null) {
                    continue;
                }
                if (ref.refersTo(null)) {
                    // Drop the cleared WeakReference slot as well as both ID value copies for collected entities.
                    entityRefs[i] = null;
                    // One live entity used to retain both copies of every other key, including large binary IDs.
                    final int offset = i * idPropInfos.length;
                    Arrays.fill(idValues, offset, offset + idPropInfos.length, null);
                    if (writtenValues != null) {
                        Arrays.fill(writtenValues, offset, offset + idPropInfos.length, null);
                    }
                } else {
                    empty = false;
                }
            }
            return empty;
        }

        /**
         * Records the current ID values of the entities as those the insert wrote: {@link #run()} then leaves an entity alone
         * whose ID values have changed since (the application set another ID after the insert). Each entity is recorded on its
         * own: one whose ID values can't be read is recorded as unknown, and left alone by {@link #run()} as well. WHY: the
         * first getter that failed left nothing recorded, so a rollback put back the captured IDs of every entity, overwriting
         * those the application had set since.
         *
         * <p>After visiting all entities, the first failure is rethrown with later failures suppressed.
         * A {@link VirtualMachineError} takes precedence over ordinary failures.</p>
         *
         * @throws RuntimeException if the primary failure is a runtime exception. An undeclared checked exception
         *         also propagates unchanged
         * @throws Error if the primary failure is an error
         */
        void recordWrittenValues() {
            final Object[] written = new Object[idValues.length];
            Throwable firstFailure = null;

            for (int i = 0; i < entityRefs.length; i++) {
                final WeakReference<?> ref = entityRefs[i];
                final Object entity = ref == null ? null : ref.get();

                if (entity != null) {
                    try {
                        readIdValues(entity, written, i * idPropInfos.length);
                    } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                        // WHY Throwable: an undeclared checked exception of a getter escaped at once, leaving nothing recorded,
                        // so a rollback put back the captured IDs of every entity, also those the application had set since.
                        // A getter failure implies at least one ID part. Mark the entire entity in its first slot.
                        written[i * idPropInfos.length] = UNKNOWN;
                        firstFailure = JdbcFailures.mergePreservingVmError(firstFailure, e);
                    }
                }
            }

            writtenValues = written;

            if (firstFailure != null) {
                throw JdbcFailures.rethrow(firstFailure);
            }
        }

        /**
         * Puts back every captured ID value that has changed since the capture. An unchanged value is not written, so an
         * immutable entity whose ID was not changed does not fail. Once the written values are recorded, an entity whose ID
         * values no longer equal them is left alone, so restoring the captured ID does not overwrite a later application edit.
         * An entity whose written values could not be read is also left alone (see {@link #recordWrittenValues()}).
         * A failing accessor does not prevent restoring other eligible properties or entities, also one throwing a checked
         * exception it does not declare (Kotlin, a sneaky throw). The first failure is rethrown as it is after the remaining
         * restorations have been attempted, with later failures suppressed. A {@link VirtualMachineError}
         * takes precedence over ordinary failures.
         */
        @Override
        public void run() {
            // The action has already been removed from the log, even if an accessor fails below.
            consumed = true;
            Throwable firstFailure = null;

            for (int i = 0; i < entityRefs.length; i++) {
                final WeakReference<?> ref = entityRefs[i];
                final Object entity = ref == null ? null : ref.get();

                if (entity == null) {
                    continue;
                }

                final int offset = i * idPropInfos.length;
                try {
                    if (writtenValues != null && !holdsWrittenValues(entity, offset)) {
                        continue;
                    }
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    // Without a readable current ID, this entity cannot safely be distinguished from an application edit.
                    firstFailure = JdbcFailures.mergePreservingVmError(firstFailure, e);
                    continue;
                }

                // Reuse the verified values until a setter runs. A composite-ID setter can reset
                // another part even if it throws, so read the remaining parts from the entity then.
                boolean verified = writtenValues != null;
                for (int j = 0; j < idPropInfos.length; j++) {
                    try {
                        final Object current = verified ? writtenValues[offset + j] : idPropInfos[j].getPropValue(entity);
                        final Object original = idValues[offset + j];
                        if (!sameIdValue(current, original)) {
                            verified = false;
                            // A copy, not the snapshot's own value: an in-place edit of the restored mutable ID (an
                            // AtomicLong, an array) must not change the values copyInitialValues() hands out later.
                            idPropInfos[j].setPropValue(entity, copyIdValue(original));
                        }
                    } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                        // One batch snapshot covers many IDs; a broken accessor must not leave all later IDs assigned. WHY
                        // Throwable: an undeclared checked exception of an accessor skipped the remaining IDs and entities.
                        firstFailure = JdbcFailures.mergePreservingVmError(firstFailure, e);
                    }
                }
            }

            if (firstFailure != null) {
                throw JdbcFailures.rethrow(firstFailure);
            }
        }

        private boolean holdsWrittenValues(final Object entity, final int offset) {
            for (int j = 0; j < idPropInfos.length; j++) {
                final Object written = writtenValues[offset + j];
                if (written == UNKNOWN || !sameIdValue(idPropInfos[j].getPropValue(entity), written)) {
                    return false;
                }
            }

            return true;
        }
    }
}
