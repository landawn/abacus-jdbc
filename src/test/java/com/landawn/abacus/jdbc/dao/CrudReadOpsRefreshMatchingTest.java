package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.sql.SQLException;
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

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Row {
        @Id
        private String id;
        private String label;
    }
}
