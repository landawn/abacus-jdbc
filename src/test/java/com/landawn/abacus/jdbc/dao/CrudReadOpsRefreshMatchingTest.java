package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.query.condition.Condition;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Tag("base-test")
class CrudReadOpsRefreshMatchingTest {
    private final RowDao dao = mock(RowDao.class, CALLS_REAL_METHODS);
    private final List<String> selection = List.of("label");

    @Test
    void batchGetAndCount_rejectNonemptyLookupsWithoutEntityMetadata() throws SQLException {
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of("a", "b"), selection, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.count(List.of("a", "b"), 1));
        verify(dao, never()).list(anyCollection(), any(Condition.class));
        verify(dao, never()).count(any(Condition.class));
    }

    @Test
    void batchGet_emptyMiddleBatchDoesNotResetDuplicateTracking() throws SQLException {
        final Row first = new Row("alpha", "original");
        doReturn(Row.class).when(dao).targetEntityClass();
        doReturn(List.of(first), List.of(), List.of(new Row("alpha", "alias"))).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(List.of(first), dao.batchGet(List.of("alpha", "missing", "ALPHA"), List.of("id", "label"), 1));
        verify(dao, times(3)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_rejectsANullFirstRowBeforeConsultingTheDao() {
        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(Collections.singletonList(null), 1));
        verify(dao, never()).targetEntityClass();
    }

    @Test
    void batchRefresh_groupsRepeatedTargetsInOneTraversal() throws SQLException {
        final Row first = new Row("a", "first");
        final Row second = new Row("b", "second");
        final Row repeated = new Row("a", "repeated");
        final List<Row> rows = List.of(first, second, repeated, new Row(null, "skip"));
        final var input = new AbstractCollection<Row>() {
            int traversals;

            @Override
            public Iterator<Row> iterator() {
                traversals++;
                return rows.iterator();
            }

            @Override
            public int size() {
                return rows.size();
            }
        };
        doReturn(Row.class).when(dao).targetEntityClass();
        doReturn(List.of(new Row("A", "alpha")), List.of(new Row("b", "beta"))).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(3, dao.batchRefresh(input, List.of("id", "label"), 1));
        assertEquals(1, input.traversals);
        assertEquals(List.of(new Row("A", "alpha"), new Row("b", "beta"), new Row("A", "alpha"), new Row(null, "skip")), rows);
        verify(dao, times(2)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_groupsMissesAcrossBatchesAndCopiesOnlyVerifiedAliases() throws SQLException {
        final Row first = new Row("one", "old");
        final Row alias = new Row("uno", "old");
        final Row second = new Row("two", "old");
        final Row missing = new Row("missing", "keep");
        final Row stored = new Row("one", "updated");
        // The first lookup matches both "one" and "uno" to one record. Verify the two unresolved keys together first.
        doReturn(List.of(stored), List.of(new Row("two", "changed")), List.of(stored), List.of(stored), List.of()).when(dao)
                .list(anyCollection(), any(Condition.class));

        assertEquals(3, dao.batchRefresh(List.of(first, alias, second, missing), selection, 2));
        assertEquals(new Row("one", "updated"), first);
        assertEquals(new Row("uno", "updated"), alias);
        assertEquals(new Row("two", "changed"), second);
        assertEquals(new Row("missing", "keep"), missing);
        verify(dao, times(5)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_numericAliasesVerifyScaleWithoutRetryingUnrelatedMisses() throws SQLException {
        final DecimalDao decimals = mock(DecimalDao.class, CALLS_REAL_METHODS);
        final DecimalRow first = new DecimalRow(new BigDecimal("1.00"), "old");
        final DecimalRow missing = new DecimalRow(BigDecimal.TEN, "keep");
        final DecimalRow stored = new DecimalRow(BigDecimal.ONE, "new");
        doReturn(List.of(stored), List.of(stored)).when(decimals).list(anyCollection(), any(Condition.class));

        assertEquals(1, decimals.batchRefresh(List.of(first, missing), selection, 2));
        assertEquals(new DecimalRow(new BigDecimal("1.00"), "new"), first);
        assertEquals(new DecimalRow(BigDecimal.TEN, "keep"), missing);
        verify(decimals, times(2)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_unexpectedDatabaseSpelling_rechecksExactAndMissingIdsBeforeMerging() throws SQLException {
        final Row exact = new Row("x", "old");
        final Row alias = new Row("aa", "old");
        final Row aliasCopy = new Row("aa", "copy");
        final Row anotherCopy = new Row("aa", "another copy");
        final Row missing = new Row("missing", "keep");
        final Row stored = new Row("a.a", "matched");
        final Row updated = new Row("x", "verified");
        // A collation that ignores periods can match outside the built-in text hints.
        doReturn(List.of(stored, new Row("x", "initial")), List.of(updated), List.of(stored), List.of(stored), List.of()).when(dao)
                .list(anyCollection(), any(Condition.class));

        assertEquals(4, dao.batchRefresh(List.of(exact, alias, missing, aliasCopy, anotherCopy), selection, 3));
        assertEquals(new Row("x", "verified"), exact);
        assertEquals(new Row("aa", "matched"), alias);
        assertEquals(alias, aliasCopy);
        assertEquals(alias, anotherCopy);
        assertEquals(new Row("missing", "keep"), missing);
        verify(dao, times(5)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_nordicSpelling_rechecksOnlyTheAliasAndTheUnmatchedId() throws SQLException {
        final Row exact = new Row("x", "old");
        final Row alias = new Row("aa", "old");
        final Row copy = new Row("aa", "copy");
        final Row missing = new Row("missing", "keep");
        final Row stored = new Row("Å", "matched");
        doReturn(List.of(stored, new Row("x", "initial")), List.of(stored), List.of()).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(3, dao.batchRefresh(List.of(exact, alias, missing, copy), selection, 3));
        assertEquals(new Row("x", "initial"), exact);
        assertEquals(new Row("aa", "matched"), alias);
        assertEquals(alias, copy);
        assertEquals(new Row("missing", "keep"), missing);
        verify(dao, times(3)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_allIdsNeedVerification_skipsRepeatingTheWholeBatch() throws SQLException {
        final Row alias = new Row("aa", "old");
        final Row missing = new Row("missing", "keep");
        final Row stored = new Row("a.a", "matched");
        doReturn(List.of(stored), List.of(stored), List.of()).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(alias, missing), selection, 2));
        assertEquals(new Row("aa", "matched"), alias);
        assertEquals(new Row("missing", "keep"), missing);
        verify(dao, times(3)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_similarTextOnCaseSensitiveColumn_doesNotUpdateTheWrongId() throws SQLException {
        final Row lower = new Row("abc", "keep");
        final Row upper = new Row("ABC", "old");
        doReturn(List.of(new Row("ABC", "changed")), List.of()).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(1, dao.batchRefresh(List.of(lower, upper), selection, 2));
        assertEquals(new Row("abc", "keep"), lower);
        assertEquals(new Row("ABC", "changed"), upper);
    }

    @Test
    void batchRefresh_verificationFailureDoesNotPartiallyUpdateTheTargets() throws SQLException {
        final Row first = new Row("a", "old");
        final Row second = new Row("A", "old");
        final SQLException failure = new SQLException("verification failed");
        doReturn(List.of(new Row("a", "changed"))).doThrow(failure).when(dao).list(anyCollection(), any(Condition.class));

        assertSame(failure, assertThrows(SQLException.class, () -> dao.batchRefresh(List.of(first, second), selection, 2)));
        assertEquals("old", first.getLabel());
        assertEquals("old", second.getLabel());
    }

    @Test
    void batchRefresh_duplicateDuringVerificationLeavesAllTargetsUnchanged() throws SQLException {
        final Row exact = new Row("a", "old");
        final Row alias = new Row("A", "keep");
        doReturn(List.of(new Row("a", "changed")), List.of(new Row("A", "one"), new Row("A", "two"))).when(dao).list(anyCollection(), any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(exact, alias), selection, 2));

        assertEquals(new Row("a", "old"), exact);
        assertEquals(new Row("A", "keep"), alias);
        verify(dao, times(2)).list(anyCollection(), any(Condition.class));
    }

    @Test
    void batchRefresh_moreRowsThanDistinctInputIds_rejectsTheWholeResult() throws SQLException {
        final Row target = new Row("k", "old");
        doReturn(List.of(new Row("K", "first"), new Row("k", "second"))).when(dao).list(anyCollection(), any(Condition.class));

        assertThrows(DuplicateResultException.class, () -> dao.batchRefresh(List.of(target, target), selection, 10));
        assertEquals("old", target.getLabel());
    }

    // targetEntityClass() is overridable and runs before the names are read: the names must be copied before it.
    private static <D extends CrudReadOps<Row, String, ?>> D clearingSelectionOnClassLookup(final D dao, final List<String> selection) {
        doAnswer(invocation -> {
            selection.clear();
            return Row.class;
        }).when(dao).targetEntityClass();
        return dao;
    }

    @Test
    void refresh_selectionClearedByTheEntityClassCallback_stillRefreshesTheRequestedProperties() throws SQLException {
        final List<String> live = new ArrayList<>(List.of("label"));
        clearingSelectionOnClassLookup(dao, live);
        doReturn(new Row("a", "new")).when(dao).getOrNull(eq("a"), anyCollection());
        final Row target = new Row("a", "old");

        assertTrue(dao.refresh(target, live));

        assertTrue(live.isEmpty());
        assertEquals("new", target.getLabel());
        verify(dao).getOrNull(eq("a"), eq(new LinkedHashSet<>(List.of("label"))));
    }

    @Test
    void refresh_uncheckedTwin_usesTheSameSnapshot() {
        final UncheckedRowDao unchecked = mock(UncheckedRowDao.class, CALLS_REAL_METHODS);
        final List<String> live = new ArrayList<>(List.of("label"));
        clearingSelectionOnClassLookup(unchecked, live);
        doReturn(new Row("a", "new")).when(unchecked).getOrNull(eq("a"), anyCollection());
        final Row target = new Row("a", "old");

        assertTrue(unchecked.refresh(target, live));
        assertEquals("new", target.getLabel());
    }

    @Test
    void batchRefresh_selectionClearedByTheEntityClassCallback_countsOnlyRealRefreshes() throws SQLException {
        final List<String> live = new ArrayList<>(List.of("label"));
        clearingSelectionOnClassLookup(dao, live);
        doReturn(List.of(new Row("a", "new"))).when(dao).list(anyCollection(), any(Condition.class));
        final Row target = new Row("a", "old");

        assertEquals(1, dao.batchRefresh(List.of(target), live, 10));

        assertTrue(live.isEmpty());
        assertEquals("new", target.getLabel());
    }

    @Test
    void batchRefresh_emptyEntities_validatesTheNamesTheCallbackWouldHaveRemoved() {
        final List<String> live = new ArrayList<>(List.of("noSuchProperty"));
        clearingSelectionOnClassLookup(dao, live);

        assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(List.of(), live, 10));

        final UncheckedRowDao unchecked = mock(UncheckedRowDao.class, CALLS_REAL_METHODS);
        final List<String> uncheckedLive = new ArrayList<>(List.of("noSuchProperty"));
        clearingSelectionOnClassLookup(unchecked, uncheckedLive);

        assertThrows(IllegalArgumentException.class, () -> unchecked.batchRefresh(List.of(), uncheckedLive, 10));
    }

    // The entities are also read after targetEntityClass(): they must be copied before it, null elements included.
    private static <D extends CrudReadOps<Row, String, ?>> D runningOnClassLookup(final D dao, final Runnable callback) {
        doAnswer(invocation -> {
            callback.run();
            return Row.class;
        }).when(dao).targetEntityClass();
        return dao;
    }

    @Test
    void batchRefresh_entitiesClearedByTheEntityClassCallback_stillRefreshesEveryRequestedEntity() throws SQLException {
        final Row first = new Row("a", "old");
        final Row second = new Row("b", "old");
        final List<Row> live = new ArrayList<>(List.of(first, second));
        runningOnClassLookup(dao, live::clear);
        doReturn(List.of(new Row("a", "new a"), new Row("b", "new b"))).when(dao).list(anyCollection(), any(Condition.class));

        assertEquals(2, dao.batchRefresh(live, selection, 10));

        assertTrue(live.isEmpty());
        assertEquals("new a", first.getLabel());
        assertEquals("new b", second.getLabel());
    }

    @Test
    void batchRefresh_entityReplacedByTheEntityClassCallback_refreshesOnlyTheRequestedEntities() {
        final UncheckedRowDao unchecked = mock(UncheckedRowDao.class, CALLS_REAL_METHODS);
        final Row first = new Row("a", "old");
        final Row second = new Row("b", "old");
        final Row substitute = new Row("b", "substitute");
        final List<Row> live = new ArrayList<>(List.of(first, second));
        runningOnClassLookup(unchecked, () -> live.set(1, substitute));
        doReturn(List.of(new Row("a", "new a"), new Row("b", "new b"))).when(unchecked).list(anyCollection(), any(Condition.class));

        assertEquals(2, unchecked.batchRefresh(live, selection, 10));

        assertEquals(List.of(first, substitute), live);
        assertEquals("new a", first.getLabel());
        assertEquals("new b", second.getLabel());
        assertEquals("substitute", substitute.getLabel());
    }

    @Test
    void batchRefresh_snapshotKeepsTheNullElementCheck() throws SQLException {
        final List<Row> withNull = new ArrayList<>(Arrays.asList(new Row("a", "old"), null));
        doReturn(Row.class).when(dao).targetEntityClass();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.batchRefresh(withNull, selection, 10));
        assertEquals("An element of 'entities' cannot be null", failure.getMessage());
        verify(dao, never()).list(anyCollection(), any(Condition.class));
    }

    private interface DecimalDao extends ReadOnlyCrudDao<DecimalRow, BigDecimal, DecimalDao> {
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class DecimalRow {
        @Id
        private BigDecimal id;
        private String label;
    }

    private interface RowDao extends ReadOnlyCrudDao<Row, String, RowDao> {
    }

    private interface UncheckedRowDao extends UncheckedReadOnlyCrudDao<Row, String, UncheckedRowDao> {
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Row {
        @Id
        private String id;
        private String label;
    }
}
