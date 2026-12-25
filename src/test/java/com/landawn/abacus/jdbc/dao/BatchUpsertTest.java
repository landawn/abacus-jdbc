package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.RollbackOnlyException;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.u.Optional;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Tag("base-test")
class BatchUpsertTest {
    private final ItemDao dao = mock(ItemDao.class);
    private final Connection connection = mock(Connection.class);
    private final List<String> match = List.of("code");

    @BeforeEach
    void setUp() throws SQLException {
        final DataSource source = mock(DataSource.class);
        when(dao.dataSource()).thenReturn(source);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
    }

    @Test
    void validatedBatchList_iterationIsReadOnlyUntilAnElementIsRemoved() {
        final var batch = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(1, 2, 3));
        final var iterator = batch.iterator();
        assertEquals(1, iterator.next());
        final List<Integer> remaining = new ArrayList<>();
        iterator.forEachRemaining(remaining::add);
        assertEquals(List.of(2, 3), remaining);
        assertTrue(batch.isUnmodified());
        iterator.remove();
        assertFalse(batch.isUnmodified());
        assertEquals(List.of(1, 2), batch);
    }

    @Test
    void emptyBulkChangesKeepAnExistingIteratorUsable() {
        final var batch = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(1, 2));
        final var iterator = batch.iterator();
        assertEquals(1, iterator.next());
        assertFalse(batch.addAll(1, List.of()));
        assertFalse(batch.removeIf(value -> value < 0));
        batch.subList(1, 1).clear();
        assertEquals(2, iterator.next());
        iterator.remove();
        assertEquals(List.of(1), batch);
    }

    @Test
    void singleUpsert_getterCannotRemoveAnotherMatchColumn() throws SQLException {
        final List<String> names = new ArrayList<>(List.of("matchCode", "label"));
        final ComputedItem input = new ComputedItem();
        input.setMatchCode("blue");
        input.setLabel("new");
        // Removing the last entry from a two-element ArrayList can silently end iteration.
        input.onRead = names::removeLast;
        when(dao.upsert(same(input), anyCollection())).thenCallRealMethod();

        dao.upsert(input, names);

        final ArgumentCaptor<Condition> lookup = ArgumentCaptor.captor();
        verify(dao).upsert(same(input), lookup.capture());
        assertEquals(List.of("matchCode"), names);
        assertEquals(2, lookup.getValue().parameters().size());
    }

    @Test
    void batchUpsert_metadataCallbackCannotRemoveAMatchColumn() throws SQLException {
        final List<String> names = new ArrayList<>(List.of("code", "label"));
        when(dao.targetEntityClass()).thenAnswer(call -> {
            names.removeLast();
            return Item.class;
        });
        when(dao.list(any(Condition.class))).thenReturn(List.of());

        BatchUpsert.execute(dao, List.of(new Item(1L, "blue", "new")), names, 2);

        final ArgumentCaptor<Condition> lookup = ArgumentCaptor.captor();
        verify(dao).list(lookup.capture());
        assertEquals(List.of("code"), names);
        assertEquals(2, lookup.getValue().parameters().size());
    }

    @Test
    void retainedBatchList_reorderingDuringLookupCannotSwapUpdatePayloads() throws SQLException {
        final Item first = new Item(1L, "blue", "first");
        final Item second = new Item(2L, "red", "second");
        final Item blue = new Item(1L, "blue", "old");
        final Item red = new Item(2L, "red", "old");
        final var retained = BatchUpsert.ValidatedBatchList.copyAndValidate(new LinkedHashSet<>(List.of(first, second)));
        when(dao.list(any(Condition.class))).thenAnswer(call -> {
            Collections.swap(retained, 0, 1);
            return List.of(red, blue);
        });

        final List<Item> result = BatchUpsert.execute(dao, retained, List.of("id"), 2);

        assertEquals(List.of(second, first), retained);
        assertSame(blue, result.getFirst());
        assertSame(red, result.getLast());
        assertEquals(List.of(first, second), result);
        verify(dao).batchUpdate(List.of(blue, red), 2);
        verify(connection).commit();
    }

    @Test
    void retainedBatchView_obtainedBeforeTheCallKeepsTheListReusableAndWritesThroughItDetach() throws SQLException {
        final Item first = new Item(1L, "blue", "first");
        final Item second = new Item(2L, "red", "second");
        final Item blue = new Item(1L, "blue", "old");
        final Item red = new Item(2L, "red", "old");
        final var retained = BatchUpsert.ValidatedBatchList.copyAndValidate(new LinkedHashSet<>(List.of(first, second)));
        final List<Item> view = retained.subList(0, 2);
        final var listIterator = retained.listIterator();
        assertEquals(1, retained.indexOf(second));
        // Obtaining a view or iterator, or a read through AbstractList, does not force execute to copy the list again.
        assertTrue(retained.isUnmodified());
        when(dao.list(any(Condition.class))).thenAnswer(call -> {
            view.set(0, second);
            listIterator.next();
            listIterator.next();
            listIterator.set(first);
            return List.of(red, blue);
        });

        final List<Item> result = BatchUpsert.execute(dao, retained, List.of("id"), 2);

        assertEquals(List.of(second, first), retained);
        assertSame(blue, result.getFirst());
        assertSame(red, result.getLast());
        assertEquals(List.of(first, second), result);
        verify(dao).batchUpdate(List.of(blue, red), 2);
        verify(connection).commit();
    }

    @Test
    void retainedBatchIterator_removingDuringLookupCannotDropAnInsert() throws SQLException {
        final Item first = new Item(1L, "blue", "first");
        final Item second = new Item(2L, "red", "second");
        final var retained = BatchUpsert.ValidatedBatchList.copyAndValidate(new LinkedHashSet<>(List.of(first, second)));
        final var iterator = retained.iterator();
        assertSame(first, iterator.next());
        when(dao.list(any(Condition.class))).thenAnswer(call -> {
            iterator.remove();
            return List.of();
        });

        final List<Item> result = BatchUpsert.execute(dao, retained, List.of("id"), 2);

        assertEquals(List.of(second), retained);
        assertEquals(List.of(first, second), result);
        verify(dao).batchInsert(List.of(first, second), 2);
        verify(connection).commit();
    }

    @Test
    void singleRow_lookupFailureMarksTheEnclosingTransactionForRollback() throws SQLException {
        final SQLException failure = new SQLException("lookup failed");
        when(dao.list(any(Condition.class))).thenThrow(failure);
        final List<Item> input = List.of(new Item(null, "blue", "new"));
        final SqlTransaction outer = JdbcUtil.beginTransaction(dao.dataSource());
        try {
            assertSame(failure, assertThrows(SQLException.class, () -> upsert(input, 10)));
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            verify(connection, never()).rollback();
            assertThrows(RollbackOnlyException.class, outer::commit);
            verify(connection).rollback();
            verify(connection, never()).commit();
            verify(dao, never()).batchInsert(anyCollection(), eq(10));
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    @Test
    void singleRow_successLeavesCommitToTheEnclosingTransaction() throws SQLException {
        final Item item = new Item(null, "blue", "new");
        when(dao.list(any(Condition.class))).thenReturn(List.of());
        final SqlTransaction outer = JdbcUtil.beginTransaction(dao.dataSource());
        try {
            assertSame(item, upsert(List.of(item), 10).getFirst());
            verify(dao).batchInsert(List.of(item), 10);
            assertTrue(outer.isActive());
            verify(connection, never()).commit();
            outer.commit();
            verify(connection).commit();
            verify(connection, never()).rollback();
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    @Test
    void oneAlias_reusesTheStoredIdAndSpellingWithoutAnExtraLookup() throws SQLException {
        final Item stored = new Item(8L, "Blue", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));

        final List<Item> result = upsert(List.of(new Item(null, "BLUE", "new")), 10);

        assertSame(stored, result.getFirst());
        assertEquals(new Item(8L, "Blue", "new"), stored);
        verify(dao, never()).findOnlyOne(any(Condition.class));
        verify(dao).batchUpdate(List.of(stored), 10);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void twoCandidates_verifyTheSecondBeforeInferringOrCheckingTheFirst(final boolean sameRow) throws SQLException {
        final Item stored = new Item(3L, "green", "old");
        final Item first = new Item(null, "Green", "first");
        final Item second = new Item(null, "GREEN", "second");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(sameRow ? Optional.of(stored) : Optional.empty());

        final List<Item> result = upsert(List.of(first, second), 2);

        assertSame(stored, result.getFirst());
        assertSame(sameRow ? stored : second, result.getLast());
        assertEquals(sameRow ? "second" : "first", stored.getLabel());
        verify(dao, times(sameRow ? 2 : 1)).findOnlyOne(any(Condition.class));
        verify(dao, times(sameRow ? 0 : 1)).batchInsert(List.of(second), 2);
        verify(dao).batchUpdate(List.of(stored), 2);
        verify(connection).commit();
    }

    @ParameterizedTest
    @ValueSource(strings = { "later", "LATER" })
    void concurrentInsertDuringVerification_keepsTheNewRowAndMergesItsAliasesOnce(final String storedCode) throws SQLException {
        final Item exact = new Item(1L, "known", "old");
        final Item inserted = new Item(2L, storedCode, "concurrent");
        when(dao.list(any(Condition.class))).thenReturn(List.of(exact));
        when(dao.exists(any(Condition.class))).thenReturn(true);
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(inserted));
        final List<Item> input = List.of(new Item(null, "known", "current"), new Item(null, "LATER", "first"), new Item(null, "Later", "last"));

        final List<Item> result = upsert(input, 3);

        assertSame(exact, result.getFirst());
        assertSame(inserted, result.get(1));
        assertSame(inserted, result.getLast());
        assertEquals(new Item(2L, storedCode, "last"), inserted);
        verify(dao, never()).batchInsert(anyCollection(), eq(3));
        verify(dao).batchUpdate(List.of(exact, inserted), 3);
        verify(connection).commit();
    }

    @Test
    void multipleBatches_sameStoredRowReturnedTwiceIsUpdatedOnce() throws SQLException {
        final Item firstRead = new Item(8L, "gold", "old");
        final Item secondRead = new Item(8L, "gold", "old");
        doReturn(List.of(firstRead), List.of(secondRead)).when(dao).list(any(Condition.class));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(secondRead));

        final List<Item> result = upsert(List.of(new Item(null, "gold", "first"), new Item(null, "GOLD", "last")), 1);

        assertSame(firstRead, result.getFirst());
        assertSame(firstRead, result.getLast());
        assertEquals("last", firstRead.getLabel());
        verify(dao).batchUpdate(List.of(firstRead), 1);
        verify(connection).commit();
    }

    @Test
    void resizingTheInsertListCannotMakeAMixedBatchUpdateTheSameRowTwice() throws SQLException {
        final Item stored = new Item(8L, "gold", "old");
        final Item inserted = new Item(null, "blue", "new");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.empty());
        when(dao.batchInsert(anyCollection(), eq(3))).thenAnswer(call -> {
            final List<Item> inserts = call.getArgument(0);
            assertEquals(List.of(inserted), inserts);
            inserts.add(new Item(null, "green", "extra"));
            return List.of(9L, 10L);
        });

        final List<Item> result = upsert(List.of(new Item(null, "gold", "first"), inserted, new Item(null, "gold", "last")), 3);

        assertEquals(List.of(stored, inserted, stored), result);
        assertEquals("last", stored.getLabel());
        verify(dao).batchUpdate(List.of(stored), 3);
        verify(connection).commit();
    }

    @Test
    void resizingTheUpdateListCannotHideANonUniqueStoredId() throws SQLException {
        final Item stored = new Item(8L, "gold", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.batchUpdate(anyCollection(), eq(2))).thenAnswer(call -> {
            final List<Item> updates = call.getArgument(0);
            assertEquals(List.of(stored), updates);
            updates.add(stored);
            return 2;
        });
        final List<Item> input = List.of(new Item(null, "gold", "first"), new Item(null, "gold", "last"));

        assertThrows(DuplicateResultException.class, () -> upsert(input, 2));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void repeatedKeyAmongOtherRowsInBothBatchesIsUpdatedOnlyOnce() throws SQLException {
        final Item gold = new Item(8L, "gold", "old");
        final Item blue = new Item(9L, "blue", "old");
        final Item green = new Item(10L, "green", "old");
        final Item repeated = new Item(8L, "gold", "old");
        doReturn(List.of(gold, blue), List.of(repeated, green)).when(dao).list(any(Condition.class));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(repeated));

        final List<Item> result = upsert(
                List.of(new Item(null, "gold", "first"), new Item(null, "blue", "second"), new Item(null, "GOLD", "third"), new Item(null, "green", "fourth")),
                2);

        assertSame(gold, result.get(0));
        assertSame(gold, result.get(2));
        assertEquals(List.of("third", "second", "third", "fourth"), result.stream().map(Item::getLabel).toList());
        verify(dao).batchUpdate(List.of(gold, blue, green), 2);
        verify(dao, never()).batchInsert(anyCollection(), eq(2));
        verify(connection).commit();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void conflictingStoredIdsForOneKey_failWithinOrAcrossBatches(final boolean split) throws SQLException {
        final Item first = new Item(8L, "gold", "old");
        final Item second = new Item(9L, "gold", "other");
        if (split) {
            doReturn(List.of(first), List.of(second)).when(dao).list(any(Condition.class));
        } else {
            when(dao.list(any(Condition.class))).thenReturn(List.of(first, second));
        }
        final List<Item> input = List.of(new Item(null, "gold", "first"), new Item(null, "GOLD", "last"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> upsert(input, split ? 1 : 2));
        assertTrue(failure.getMessage().contains("Duplicate key"));
        assertEquals("old", first.getLabel());
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void extraStoredRowWithNoUnresolvedInput_rejectsNonUniqueMatch() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(1L, "one", "a"), new Item(2L, "ONE", "b"), new Item(3L, "two", "c")));
        final List<Item> input = List.of(new Item(null, "one", "first"), new Item(null, "two", "second"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> upsert(input, 2));
        assertTrue(failure.getMessage().contains("unique match columns"));
        verify(connection).rollback();
    }

    @Test
    void exactMatchesWithCollidingHints_stillCheckForAnAmbiguousLookup() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(1L, "one", "a"), new Item(2L, "ONE", "b")));
        final DuplicateResultException failure = new DuplicateResultException("multiple matches");
        when(dao.findOnlyOne(any(Condition.class))).thenThrow(failure);
        final List<Item> input = List.of(new Item(null, "one", "first"), new Item(null, "ONE", "second"));

        assertSame(failure, assertThrows(DuplicateResultException.class, () -> upsert(input, 2)));
        verify(connection).rollback();
        verify(dao, never()).batchUpdate(anyCollection(), eq(2));
    }

    @Test
    void compositeMatchWithNullIds_verifiesEachResultButSkipsAnEmptyUpdate() throws SQLException {
        final Item red = new Item(null, "red", "r");
        final Item blue = new Item(null, "blue", "b");
        when(dao.list(any(Condition.class))).thenReturn(List.of(red, blue));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(red), Optional.of(blue));
        final List<Item> input = List.of(new Item(null, "red", "r"), new Item(null, "blue", "b"));

        final List<Item> result = BatchUpsert.execute(dao, input, List.of("code", "label", "code"), 2);

        assertSame(red, result.getFirst());
        assertSame(blue, result.getLast());
        verify(dao, times(2)).findOnlyOne(any(Condition.class));
        verify(dao, never()).update(any(Item.class), anyCollection(), any(Condition.class));
        verify(connection).commit();
    }

    @Test
    void changedLookupResults_neverDiscardAnUnexplainedRow() throws SQLException {
        final Item unexpected = new Item(1L, "α", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(unexpected));
        when(dao.exists(any(Condition.class))).thenReturn(false);
        final List<Item> input = List.of(new Item(null, "x", "first"), new Item(null, "y", "second"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> upsert(input, 2));
        assertTrue(failure.getMessage().contains("additional rows"));
        assertEquals("old", unexpected.getLabel());
        verify(connection).rollback();
    }

    @Test
    void numericKeys_disappearingMatchFailsAfterIndividualVerification() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(3L, "old", "old")));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.empty());
        final List<Item> input = List.of(new Item(1L, "x", "first"), new Item(2L, "y", "second"));

        assertThrows(IllegalStateException.class, () -> BatchUpsert.execute(dao, input, List.of("id"), 2));
        verify(dao, times(2)).findOnlyOne(any(Condition.class));
        verify(connection).rollback();
    }

    @Test
    void nullableIdUpdateUsesTheLookupKeyEvenWhenAnInsertCallbackChangesTheLoadedRow() throws SQLException {
        final Item stored = new Item(null, "red", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.empty());
        when(dao.batchInsert(anyCollection(), eq(2))).thenAnswer(call -> {
            stored.setCode("other");
            return List.of(3L);
        });

        upsert(List.of(new Item(null, "red", "new"), new Item(null, "blue", "insert")), 2);

        final ArgumentCaptor<Condition> predicate = ArgumentCaptor.captor();
        verify(dao).update(same(stored), argThat(names -> names.size() == 1 && names.contains("label")), predicate.capture());
        assertEquals("red", ((DaoUtil.TypedParameter) predicate.getValue().parameters().getFirst()).value());
    }

    @Test
    void nullId_updateByMatchColumnsRejectsMultipleAffectedRowsAndRollsBack() throws SQLException {
        final Item stored = new Item(null, "red", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.update(same(stored), anyCollection(), any(Condition.class))).thenReturn(2);
        final List<Item> input = List.of(new Item(null, "red", "a"), new Item(null, "red", "b"));

        assertThrows(DuplicateResultException.class, () -> upsert(input, 2));
        verify(dao, never()).batchUpdate(anyCollection(), eq(2));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    private List<Item> upsert(final List<Item> input, final int size) throws SQLException {
        return BatchUpsert.execute(dao, input, match, size);
    }

    private interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    public static class ComputedItem extends Item {
        private transient Runnable onRead;

        public String getMatchCode() {
            onRead.run();
            return getCode();
        }

        public void setMatchCode(final String code) {
            setCode(code);
        }
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class Item {
        @Id
        private Long id;
        private String code;
        private String label;
    }
}
