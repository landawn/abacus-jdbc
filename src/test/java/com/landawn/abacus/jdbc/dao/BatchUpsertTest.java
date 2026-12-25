package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.h2.api.Trigger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.RollbackOnlyException;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.u.Optional;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

public class BatchUpsertTest extends TestBase {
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

    // ==================== ValidatedBatchList ====================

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
    void validatedBatchList_emptyBulkChangesKeepAnExistingIteratorUsable() {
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
    void validatedBatchList_reorderingDuringLookupCannotSwapUpdatePayloads() throws SQLException {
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
    void validatedBatchList_retainedViewObtainedBeforeCallKeepsListReusableAndWritesDetach() throws SQLException {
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
    void validatedBatchList_removingThroughIteratorDuringLookupCannotDropAnInsert() throws SQLException {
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
    public void validatedBatchList_noOpsAndFailedChecksKeepUnmodified() {
        final BatchUpsert.ValidatedBatchList<Integer> list = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(1, 2, 3));
        assertTrue(list.isUnmodified());
        assertFalse(list.addAll(1, List.of()));
        assertFalse(list.removeAll(List.of()));
        list.subList(1, 1).clear();
        assertThrows(IndexOutOfBoundsException.class, () -> list.set(99, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> list.add(99, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> list.remove(99));
        assertThrows(IndexOutOfBoundsException.class, () -> list.removeRange(2, 1));
        assertThrows(NullPointerException.class, () -> list.addAll(0, null));
        assertThrows(NullPointerException.class, () -> list.removeAll(null));
        assertThrows(NullPointerException.class, () -> list.retainAll(null));
        assertThrows(NullPointerException.class, () -> list.removeIf(null));
        assertTrue(list.isUnmodified());

        final BatchUpsert.ValidatedBatchList<Integer> empty = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of());
        assertFalse(empty.removeAll(List.of(1)));
        assertFalse(empty.retainAll(List.of(1)));
        assertFalse(empty.removeIf(x -> true));
        assertTrue(empty.isUnmodified());

        final Collection<Integer> concurrentlyEmptied = new AbstractCollection<>() {
            @Override
            public Iterator<Integer> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };
        final Iterator<Integer> iterator = list.iterator();
        assertFalse(list.addAll(1, concurrentlyEmptied));
        assertFalse(list.isUnmodified());
        assertEquals(1, iterator.next());
        assertEquals(List.of(1, 2, 3), list);
    }

    @Test
    public void validatedBatchList_copyValidationMutatorsAndDuplicateResultDeclarations() {
        final BatchSimpleEntity e1 = new BatchSimpleEntity(1L, "one");
        final BatchSimpleEntity e2 = new BatchSimpleEntity(2L, "two");
        final Set<BatchSimpleEntity> set = new LinkedHashSet<>(List.of(e1, e2));

        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> snapshot = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        assertEquals(List.of(e1, e2), snapshot);
        assertTrue(snapshot.isUnmodified());

        // Exact null-element error messages
        final IllegalArgumentException firstNull = assertThrows(IllegalArgumentException.class,
                () -> BatchUpsert.ValidatedBatchList.copyAndValidate(Arrays.asList(null, e1)));
        assertEquals("The first element in the specified collection 'entities' cannot be null", firstNull.getMessage());

        final IllegalArgumentException laterNull = assertThrows(IllegalArgumentException.class,
                () -> BatchUpsert.ValidatedBatchList.copyAndValidate(Arrays.asList(e1, null)));
        assertEquals("An element of 'entities' cannot be null", laterNull.getMessage());

        // Every mutating operation marks the list as modified so BatchUpsert.execute will re-validate it.
        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> m1 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m1.set(0, e2);
        assertFalse(m1.isUnmodified());

        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> m2 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m2.add(e1);
        assertFalse(m2.isUnmodified());

        // Obtaining an iterator or a view is not a change; writing through it is.
        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> m3 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        final ListIterator<BatchSimpleEntity> m3It = m3.listIterator();
        assertTrue(m3.isUnmodified());
        m3It.next();
        m3It.set(e2);
        assertFalse(m3.isUnmodified());

        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> m4 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        final List<BatchSimpleEntity> m4View = m4.subList(0, 1);
        assertTrue(m4.isUnmodified());
        m4View.set(0, e2);
        assertFalse(m4.isUnmodified());

        // All 4 batchUpsert methods on CrudDao & UncheckedCrudDao declare DuplicateResultException.
        for (final Class<?> daoType : List.of(CrudDao.class, UncheckedCrudDao.class)) {
            int batchUpsertCount = 0;
            for (final Method method : daoType.getDeclaredMethods()) {
                if ("batchUpsert".equals(method.getName())) {
                    batchUpsertCount++;
                    assertTrue(Arrays.asList(method.getExceptionTypes()).contains(DuplicateResultException.class),
                            () -> daoType.getSimpleName() + "." + method.getName() + " must declare DuplicateResultException");
                }
            }
            assertEquals(4, batchUpsertCount, daoType.getSimpleName());
        }
    }

    // ==================== execute: Snapshotting & Transaction Scope ====================

    @Test
    @SuppressWarnings("deprecation")
    public void execute_validatesBeforeIteratingEntities() {
        final ItemDao localDao = mock(ItemDao.class, CALLS_REAL_METHODS);
        doReturn(Item.class).when(localDao).targetEntityClass();

        final BatchUpsert.ValidatedBatchList<Item> validated = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(new Item(1L, "a", "x")));
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(localDao, validated, List.of("code"), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(localDao, validated, List.of(), 10));
        assertTrue(validated.isUnmodified());

        final Collection<Item> failOnIterate = new AbstractCollection<>() {
            @Override
            public Iterator<Item> iterator() {
                throw new AssertionError("iterator() must not be called");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(localDao, failOnIterate, List.of("code"), 0));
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
    void execute_singleRowLookupFailureMarksEnclosingTransactionForRollback() throws SQLException {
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
    void execute_singleRowSuccessLeavesCommitToEnclosingTransaction() throws SQLException {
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

    // ==================== match / loadRows / verifyMatches ====================

    @Test
    void match_oneAliasReusesStoredIdAndSpellingWithoutExtraLookup() throws SQLException {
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
    void verifyMatches_twoCandidatesVerifySecondBeforeInferringOrCheckingFirst(final boolean sameRow) throws SQLException {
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
    void verifyMatches_concurrentInsertDuringVerificationKeepsNewRowAndMergesAliasesOnce(final String storedCode) throws SQLException {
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
    void loadRows_multipleBatchesSameStoredRowReturnedTwiceIsUpdatedOnce() throws SQLException {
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
    void loadRows_repeatedKeyAmongOtherRowsInBothBatchesIsUpdatedOnlyOnce() throws SQLException {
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
    void loadRows_conflictingStoredIdsForOneKeyFailWithinOrAcrossBatches(final boolean split) throws SQLException {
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
    void verifyMatches_extraStoredRowWithNoUnresolvedInputRejectsNonUniqueMatch() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(1L, "one", "a"), new Item(2L, "ONE", "b"), new Item(3L, "two", "c")));
        final List<Item> input = List.of(new Item(null, "one", "first"), new Item(null, "two", "second"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> upsert(input, 2));
        assertTrue(failure.getMessage().contains("unique match columns"));
        verify(connection).rollback();
    }

    @Test
    void verifyMatches_exactMatchesWithCollidingHintsStillCheckForAmbiguousLookup() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(1L, "one", "a"), new Item(2L, "ONE", "b")));
        final DuplicateResultException failure = new DuplicateResultException("multiple matches");
        when(dao.findOnlyOne(any(Condition.class))).thenThrow(failure);
        final List<Item> input = List.of(new Item(null, "one", "first"), new Item(null, "ONE", "second"));

        assertSame(failure, assertThrows(DuplicateResultException.class, () -> upsert(input, 2)));
        verify(connection).rollback();
        verify(dao, never()).batchUpdate(anyCollection(), eq(2));
    }

    @Test
    void verifyMatches_compositeMatchWithNullIdsVerifiesEachResultButSkipsEmptyUpdate() throws SQLException {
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
    void verifyMatches_changedLookupResultsNeverDiscardUnexplainedRow() throws SQLException {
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
    void verifyMatches_numericKeysDisappearingMatchFailsAfterIndividualVerification() throws SQLException {
        when(dao.list(any(Condition.class))).thenReturn(List.of(new Item(3L, "old", "old")));
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.empty());
        final List<Item> input = List.of(new Item(1L, "x", "first"), new Item(2L, "y", "second"));

        assertThrows(IllegalStateException.class, () -> BatchUpsert.execute(dao, input, List.of("id"), 2));
        verify(dao, times(2)).findOnlyOne(any(Condition.class));
        verify(connection).rollback();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void verifyMatches_oversizedBatchRejectsAmbiguousMatch() throws SQLException {
        final ItemDao localDao = mock(ItemDao.class, CALLS_REAL_METHODS);
        doReturn(Item.class).when(localDao).targetEntityClass();
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_ambiguous_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        doReturn(ds).when(localDao).dataSource();

        final Item r1 = new Item(1L, "alpha", "old1");
        final Item r2 = new Item(2L, "beta", "old2");
        doReturn(List.of(r1, r2)).when(localDao).list(any(Condition.class));
        doAnswer(inv -> {
            throw new DuplicateResultException("Ambiguous match");
        }).when(localDao).findOnlyOne(any(Condition.class));

        final Item i1 = new Item(null, "alpha", "new1");
        final Item i2 = new Item(null, "beta", "new2");

        assertThrows(DuplicateResultException.class, () -> BatchUpsert.execute(localDao, List.of(i1, i2), List.of("code"), 1));
        verify(localDao, never()).batchUpdate(anyCollection(), anyInt());
        verify(localDao, never()).batchInsert(anyCollection(), anyInt());
    }

    // ==================== write ====================

    @Test
    void write_resizingInsertListCannotMakeMixedBatchUpdateSameRowTwice() throws SQLException {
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
    void write_resizingUpdateListCannotHideNonUniqueStoredId() throws SQLException {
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
    void write_nullableIdUpdateUsesLookupKeyEvenWhenInsertCallbackChangesLoadedRow() throws SQLException {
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
    void write_nullIdUpdateByMatchColumnsRejectsMultipleAffectedRowsAndRollsBack() throws SQLException {
        final Item stored = new Item(null, "red", "old");
        when(dao.list(any(Condition.class))).thenReturn(List.of(stored));
        when(dao.update(same(stored), anyCollection(), any(Condition.class))).thenReturn(2);
        final List<Item> input = List.of(new Item(null, "red", "a"), new Item(null, "red", "b"));

        assertThrows(DuplicateResultException.class, () -> upsert(input, 2));
        verify(dao, never()).batchUpdate(anyCollection(), eq(2));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void write_mergeErrorFailsBeforeBatchInsert() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_merge_err_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final ItemDao localDao = mock(ItemDao.class, CALLS_REAL_METHODS);
        doReturn(Item.class).when(localDao).targetEntityClass();
        doReturn(ds).when(localDao).dataSource();

        doReturn(List.of(new Item(1L, "existing", "old"))).when(localDao).list(any(Condition.class));
        doReturn(false).when(localDao).exists(any(Condition.class));
        doReturn(Optional.empty()).when(localDao).findOnlyOne(any(Condition.class));

        final Item newItem = new Item(null, "new", "fresh");
        final SubItem badUpdate = new SubItem(null, "existing", "updated", "extraVal");

        assertThrows(IllegalArgumentException.class, () -> BatchUpsert.execute(localDao, List.of(newItem, badUpdate), List.of("code"), 10));
        verify(localDao, never()).batchInsert(anyCollection(), anyInt());
        verify(localDao, never()).batchUpdate(anyCollection(), anyInt());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void write_polymorphicRowsWithReadOnlyGetterMergeCleanly() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_poly_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final ItemDao localDao = mock(ItemDao.class, CALLS_REAL_METHODS);
        doReturn(Item.class).when(localDao).targetEntityClass();
        doReturn(ds).when(localDao).dataSource();

        final Item existing1 = new Item(1L, "a", "old1");
        final ReadOnlySubItem existing2 = new ReadOnlySubItem(2L, "b", "old2");
        doReturn(List.of(existing1, existing2)).when(localDao).list(any(Condition.class));
        doReturn(2).when(localDao).batchUpdate(anyCollection(), anyInt());

        final List<Item> result = BatchUpsert.execute(localDao, List.of(new Item(null, "a", "new1"), new ReadOnlySubItem(null, "b", "new2")), List.of("code"),
                10);

        assertEquals(2, result.size());
        assertEquals("new1", existing1.getLabel());
        assertEquals("new2", existing2.getLabel());
    }

    private List<Item> upsert(final List<Item> input, final int size) throws SQLException {
        return BatchUpsert.execute(dao, input, match, size);
    }

    // ==================== Match Property Spelling (H2) ====================

    /**
     * {@code batchUpsert} with a match property named by a non-canonical spelling (such as the column name in upper case) behaves as
     * with the property name: existing rows are updated, new ones inserted, and the match property is excluded from the merge.
     */
    @Nested
    class MatchPropertySpellingTests {
        private JdbcDataSource ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:batch_upsert_spelling_" + UUID.randomUUID());
            keeper = ds.getConnection();
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private void execute(final String sql) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(sql);
            }
        }

        private CrudDao<SpellingUser, Long, ?> spellingDao(final boolean unchecked) {
            return unchecked ? JdbcUtil.createDao(UncheckedSpellingUserDao.class, ds) : JdbcUtil.createDao(SpellingUserDao.class, ds);
        }

        private SpellingUser user(final Long id, final String email, final String name) {
            final SpellingUser user = new SpellingUser();
            user.setId(id);
            user.setEmail(email);
            user.setName(name);
            return user;
        }

        private List<String> rows(final List<? extends SpellingUser> users) {
            return users.stream().map(it -> it.getId() + "/" + it.getEmail() + "/" + it.getName()).toList();
        }

        // Both spellings, a single entity (no transaction of its own) and several (in a transaction), checked and unchecked.
        @ParameterizedTest
        @CsvSource({ "email,false,false", "EMAIL,false,false", "Email,true,false", "email,false,true", "EMAIL,false,true", "EMAIL,true,true" })
        void batchUpsertKeepsTheLoadedValueOfAMatchPropertyNamedByAnySpelling(final String matchPropName, final boolean unchecked, final boolean several)
                throws SQLException {
            execute("CREATE TABLE spelling_user(id BIGINT PRIMARY KEY, email VARCHAR UNIQUE, name VARCHAR)");
            execute("INSERT INTO spelling_user VALUES(1,'a@x.com','old-a'),(2,'b@x.com','old-b')");
            final CrudDao<SpellingUser, Long, ?> dao = spellingDao(unchecked);

            final List<SpellingUser> entities = several ? List.of(user(null, "a@x.com", "new-a"), user(3L, "c@x.com", "new-c"))
                    : List.of(user(null, "a@x.com", "new-a"));

            final List<SpellingUser> result = dao.batchUpsert(entities, List.of(matchPropName), 1);

            // The returned element of the updated entity is the loaded row.
            assertEquals(1L, result.get(0).getId());
            assertEquals("new-a", result.get(0).getName());
            assertEquals(several ? List.of("1/a@x.com/new-a", "3/c@x.com/new-c", "2/b@x.com/old-b") : List.of("1/a@x.com/new-a", "2/b@x.com/old-b"),
                    rows(dao.list(Filters.expr("1 = 1 ORDER BY name"))));
        }

        // Beans.mergeInto resolves the ignored names leniently, and batchUpsert passes the resolved ones: either spelling excludes
        // the match property from the merge, while a property that is not excluded is copied.
        @Test
        void mergeExclusionAcceptsEitherSpelling() {
            for (final String spelling : List.of("EMAIL", "email", "Email")) {
                final SpellingUser loaded = user(1L, "a@x.com", "old");

                Beans.mergeInto(user(null, "z@x.com", "new"), loaded, false,
                        DaoUtil.mergeIgnoredPropNames(SpellingUser.class, List.of("id"), List.of(spelling)));
                assertEquals("a@x.com", loaded.getEmail(), spelling);
                assertEquals("new", loaded.getName());
                assertEquals(1L, loaded.getId());
            }

            final SpellingUser loaded = user(1L, "a@x.com", "old");
            Beans.mergeInto(user(null, "z@x.com", "new"), loaded, false, DaoUtil.mergeIgnoredPropNames(SpellingUser.class, List.of("id"), null));
            assertEquals("z@x.com", loaded.getEmail());
        }

        // A row with a NULL id is updated by its match properties, which keep the loaded value and address only that row.
        @ParameterizedTest
        @CsvSource({ "email", "EMAIL" })
        void batchUpsertOfANullIdRowKeepsTheLoadedMatchValue(final String matchPropName) throws SQLException {
            execute("CREATE TABLE nullable_spelling_user(id BIGINT, email VARCHAR UNIQUE, name VARCHAR)");
            execute("INSERT INTO nullable_spelling_user VALUES(NULL,'a@x.com','old-a'),(NULL,'b@x.com','old-b')");
            final NullableIdUserDao dao = JdbcUtil.createDao(NullableIdUserDao.class, ds);
            final NullableIdUser entity = new NullableIdUser();
            entity.setEmail("a@x.com");
            entity.setName("new-a");

            final List<NullableIdUser> result = dao.batchUpsert(List.of(entity), List.of(matchPropName));

            assertEquals("new-a", result.get(0).getName());
            assertEquals(List.of("null/a@x.com/new-a", "null/b@x.com/old-b"), rows(dao.list(Filters.expr("1 = 1 ORDER BY name"))));
        }
    }

    // ==================== Database-Equal Key Integration (H2) ====================

    /**
     * Checks that each input keeps its position and that SQL-equivalent spellings share
     * one stored row across batches. Query counts distinguish targeted lookups from
     * repeated queries for each new entity.
     */
    @Nested
    @Tag("integration")
    class DatabaseEqualKeyIntegrationTests {
        private JdbcDataSource h2;
        private Connection keeper;
        private final AtomicInteger selectCount = new AtomicInteger();
        private Runnable onFirstSelect;
        private DataSource ds;

        @BeforeEach
        void openDatabase() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:batch_upsert_db_equal_" + UUID.randomUUID());
            keeper = h2.getConnection();
            ds = countingSelects(h2, selectCount);

            execute("CREATE TABLE deq_item(id BIGINT GENERATED BY DEFAULT AS IDENTITY(START WITH 100) PRIMARY KEY, code VARCHAR_IGNORECASE(50), "
                    + "tag CHAR(5), amount NUMERIC(10,2), name VARCHAR(50))");
            execute("INSERT INTO deq_item(id, code, tag, amount, name) VALUES(1, 'abc', 't1', 1.50, 'old-1'), (2, 'def', 't2', 2.00, 'old-2')");
            // A nullable id: a row paired with an entity is updated by its match key.
            execute("CREATE TABLE deq_nid(id BIGINT, code VARCHAR_IGNORECASE(50) UNIQUE, name VARCHAR(50))");
            execute("INSERT INTO deq_nid(id, code, name) VALUES(NULL, 'abc', 'old')");
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }

        private void execute(final String sql) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(sql);
            }
        }

        // Counts the SELECT statements prepared through the data source: the lookups of batchUpsert.
        private DataSource countingSelects(final DataSource target, final AtomicInteger counter) {
            final InvocationHandler dsHandler = (proxy, method, args) -> {
                final Object result = invoke(target, method, args);

                if ("getConnection".equals(method.getName())) {
                    final Connection conn = (Connection) result;

                    return Proxy.newProxyInstance(BatchUpsertTest.class.getClassLoader(), new Class<?>[] { Connection.class },
                            (connProxy, connMethod, connArgs) -> {
                                if ("prepareStatement".equals(connMethod.getName()) && connArgs != null && connArgs[0] instanceof String sql
                                        && sql.trim().toUpperCase(Locale.ROOT).startsWith("SELECT")) {
                                    if (counter.incrementAndGet() == 1 && onFirstSelect != null) {
                                        onFirstSelect.run();
                                    }
                                }

                                return invoke(conn, connMethod, connArgs);
                            });
                }

                return result;
            };

            return (DataSource) Proxy.newProxyInstance(BatchUpsertTest.class.getClassLoader(), new Class<?>[] { DataSource.class }, dsHandler);
        }

        private Object invoke(final Object target, final Method method, final Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private CrudDao<DeqItem, Long, ?> deqDao(final boolean unchecked) {
            return unchecked ? JdbcUtil.createDao(UncheckedDeqItemDao.class, ds) : JdbcUtil.createDao(DeqItemDao.class, ds);
        }

        private DeqItem item(final String code, final String tag, final String amount, final String name) {
            final DeqItem item = new DeqItem();
            item.setCode(code);
            item.setTag(tag);
            item.setAmount(amount == null ? null : new BigDecimal(amount));
            item.setName(name);
            return item;
        }

        private List<String> rows(final CrudDao<DeqItem, Long, ?> dao) throws SQLException {
            return dao.list(Filters.expr("1 = 1 ORDER BY id")).stream().map(it -> it.getId() + "/" + it.getName()).toList();
        }

        private void recordUpdates(final String table) throws SQLException {
            execute("CREATE TABLE update_audit (hits INT)");
            execute("CREATE TRIGGER count_updates AFTER UPDATE ON " + table + " FOR EACH ROW CALL \"" + CountUpdate.class.getName() + "\"");
        }

        private int updates() throws SQLException {
            try (Statement stmt = keeper.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM update_audit")) {
                rs.next();
                return rs.getInt(1);
            }
        }

        private List<String> query(final String sql) throws SQLException {
            final List<String> result = new ArrayList<>();

            try (Statement stmt = keeper.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    result.add(rs.getObject(1) + "/" + rs.getString(2) + "/" + rs.getString(3));
                }
            }

            return result;
        }

        @Test
        void aliasesShareRowCommittedDuringVerification() throws SQLException {
            execute("CREATE UNIQUE INDEX deq_unique ON deq_item(code)");
            final DeqItemDao real = JdbcUtil.createDao(DeqItemDao.class, ds);
            final AtomicInteger reads = new AtomicInteger();
            final DeqItemDao racing = (DeqItemDao) Proxy.newProxyInstance(DeqItemDao.class.getClassLoader(), new Class<?>[] { DeqItemDao.class },
                    (proxy, method, args) -> {
                        final Object result = method.invoke(real, args);
                        if (method.getName().equals("list") && reads.incrementAndGet() == 1) {
                            execute("INSERT INTO deq_item(id, code, name, amount) VALUES(3, 'ALIAS', 'old', 1.00)");
                        }
                        return result;
                    });
            final List<DeqItem> saved = BatchUpsert.execute(racing,
                    List.of(item("abc", null, null, "changed"), item("alias", null, null, "one"), item("Alias", null, "2.50", null)),
                    List.of("code", "code", "CODE"), 100);
            assertSame(saved.get(1), saved.get(2));
            final DeqItem row = real.get(3L).get();
            assertEquals("one", row.getName());
            assertEquals(new BigDecimal("2.50"), row.getAmount());
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void defaultMatchPropertiesSnapshotNonListOnce(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            for (final boolean explicitSize : new boolean[] { false, true }) {
                final DeqItem first = item("abc", null, null, "a");
                first.setId(1L);
                final DeqItem second = item("def", null, null, "b");
                second.setId(2L);
                final var input = new AbstractCollection<DeqItem>() {
                    int passes;

                    @Override
                    public int size() {
                        return 2;
                    }

                    @Override
                    public Iterator<DeqItem> iterator() {
                        assertEquals(1, ++passes);
                        return List.of(first, second).iterator();
                    }
                };
                assertEquals(2, (explicitSize ? dao.batchUpsert(input, 2) : dao.batchUpsert(input)).size());
            }
        }

        @Test
        void singleNordicAliasNeedsOnlyOneGroupedMissProbe() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:swedish_single_" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE deq_item(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, code VARCHAR(50) UNIQUE, "
                        + "tag CHAR(5), amount NUMERIC(10,2), name VARCHAR(50))");
                stmt.execute("INSERT INTO deq_item(code, name) VALUES('Y', 'old')");
                final DeqItemDao dao = JdbcUtil.createDao(DeqItemDao.class, countingSelects(source, selectCount));
                selectCount.set(0);
                final List<DeqItem> saved = dao.batchUpsert(
                        List.of(item("new", null, null, "inserted"), item("\u00dc", null, null, "updated"), item("other", null, null, "inserted")),
                        List.of("code"), 10);
                assertEquals(1L, saved.get(1).getId());
                assertEquals(2, selectCount.get());
            }
        }

        // A database-equality fallback must bind the values used in the batch lookup. Reading the key again
        // can select a different row, for example when an application callback updates the source.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void fallbackUsesTheOriginalMatchValues(final boolean composite) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(false);
            final DeqItem changing = item("ABC", null, "1.50", "first");
            onFirstSelect = () -> changing.setCode("def");
            if (composite) {
                execute("UPDATE deq_item SET amount = 1.50 WHERE id = 2");
            }

            final List<DeqItem> result = dao.batchUpsert(List.of(changing), composite ? List.of("code", "amount") : List.of("code"));

            assertEquals(1L, result.getFirst().getId());
            assertEquals(List.of("1/first", "2/old-2"), rows(dao));
        }

        // Collection promises no common order for distinct iterators. The key, payload and returned
        // position must always refer to the same entity.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void matchAndMergeUseOneInputOrder(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            final List<DeqItem> input = List.of(item("abc", null, null, "first"), item("def", null, null, "second"));
            final AbstractCollection<DeqItem> alternating = new AbstractCollection<>() {
                private boolean reversed;

                @Override
                public Iterator<DeqItem> iterator() {
                    reversed = !reversed;
                    return (reversed ? input : input.reversed()).iterator();
                }

                @Override
                public int size() {
                    return input.size();
                }
            };

            final List<DeqItem> saved = dao.batchUpsert(alternating, List.of("code"), 1);
            assertEquals(List.of("1/first", "2/second"), rows(dao));
            assertEquals(List.of(1L, 2L), saved.stream().map(DeqItem::getId).toList());
        }

        // Each kind of database-equal key, for one entity (no transaction of its own) and with a new entity next to it.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anEntityWhoseKeyTheDatabaseConsidersEqualUpdatesItsRow(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            // A BigDecimal of another scale (the row holds 1.50).
            List<DeqItem> result = dao.batchUpsert(List.of(item(null, null, "1.5", "by-amount")), List.of("amount"));
            assertEquals(1L, result.get(0).getId());
            assertEquals(List.of("1/by-amount", "2/old-2"), rows(dao));

            // A CHAR(5) value the database pads (the row holds 't2   ').
            result = dao.batchUpsert(List.of(item(null, "t2", null, "by-tag"), item("new", "t9", "9.00", "new-by-tag")), List.of("tag"));
            assertEquals(2L, result.get(0).getId());
            assertEquals(100L, result.get(1).getId());
            assertEquals(List.of("1/by-amount", "2/by-tag", "100/new-by-tag"), rows(dao));

            // A case-insensitive collation (the row holds 'abc').
            result = dao.batchUpsert(List.of(item("ABC", null, null, "by-code"), item("ghi", null, null, "new-by-code")), List.of("code"));
            assertEquals(1L, result.get(0).getId());
            assertEquals(101L, result.get(1).getId());
            assertEquals(List.of("1/by-code", "2/by-tag", "100/new-by-tag", "101/new-by-code"), rows(dao));

            // The same entities through upsert, for comparison: no row is added.
            dao.upsert(item(null, null, "1.500", "single"), List.of("amount"));
            assertEquals(List.of("1/single", "2/by-tag", "100/new-by-tag", "101/new-by-code"), rows(dao));
        }

        // A composite key matches as a whole; afterwards the key still identifies one row (a duplicate made the next upsert fail).
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aCompositeKeyTheDatabaseConsidersEqualUpdatesItsRow(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            final List<DeqItem> result = dao.batchUpsert(List.of(item("DEF", null, "2.0", "composite"), item("abc", null, "9", "new")),
                    List.of("code", "amount"), 1);

            assertEquals(2L, result.get(0).getId());
            assertEquals(100L, result.get(1).getId());
            assertEquals(List.of("1/old-1", "2/composite", "100/new"), rows(dao));

            dao.upsert(item("def", null, "2", "again"), List.of("code", "amount"));
            assertEquals(List.of("1/old-1", "2/again", "100/new"), rows(dao));
        }

        // The returned list keeps the order of the entities, holding the loaded row of each updated entity.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void entitiesPairedEitherWayKeepTheirOrderInTheResult(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            final DeqItem fresh = item("zzz", null, "7.00", "new");

            final List<DeqItem> result = dao.batchUpsert(List.of(fresh, item(null, null, "2.00", "java-equal"), item(null, null, "1.5", "db-equal")),
                    List.of("amount"));

            assertSame(fresh, result.get(0));
            assertEquals(100L, fresh.getId());
            assertEquals(2L, result.get(1).getId());
            assertEquals("java-equal", result.get(1).getName());
            assertEquals(1L, result.get(2).getId());
            assertEquals("db-equal", result.get(2).getName());
            assertEquals(List.of("1/db-equal", "2/java-equal", "100/new"), rows(dao));
        }

        // When every loaded row is paired by Java equality, nothing more is looked up. Otherwise the entity whose key differs from a
        // loaded row's only in scale (or case, or trailing spaces) is looked up first, wherever it stands: its lookup pairs the only
        // unpaired row, so no new entity is looked up.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void entitiesAreLookedUpOneByOneOnlyWhileALoadedRowIsUnpaired(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            selectCount.set(0);
            dao.batchUpsert(List.of(item(null, null, "1.50", "a"), item(null, null, "3.00", "b"), item(null, null, "4.00", "c")), List.of("amount"));
            assertEquals(1, selectCount.get(), "only the batch lookup");

            selectCount.set(0);
            dao.batchUpsert(List.of(item(null, null, "1.5", "d"), item(null, null, "5.00", "e"), item(null, null, "6.00", "f")), List.of("amount"));
            assertEquals(2, selectCount.get(), "the batch lookup and one lookup by entity");

            // Even when the database-equal entity is last, new entities before it are not queried individually.
            selectCount.set(0);
            dao.batchUpsert(List.of(item(null, null, "7.00", "g"), item(null, null, "8.00", "h"), item(null, null, "1.5", "i")), List.of("amount"));
            assertEquals(2, selectCount.get(), "the batch lookup and one lookup by entity");

            assertEquals(List.of("1/i", "2/old-2", "100/b", "101/c", "102/e", "103/f", "104/g", "105/h"), rows(dao));

            // Many new entities with the database-equal one last.
            final List<DeqItem> many = new ArrayList<>();

            for (int i = 0; i < 50; i++) {
                many.add(item(null, null, (200 + i) + ".00", "n" + i));
            }

            many.add(item(null, null, "2.0", "j"));
            selectCount.set(0);
            dao.batchUpsert(many, List.of("amount"));
            assertEquals(2, selectCount.get(), "the batch lookup and one lookup by entity");
            assertEquals("2/j", rows(dao).get(1));
        }

        // An entity whose single key is null is not looked up one by one (IS NULL finds nothing the batch lookup missed).
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void entitiesWithANullKeyAreNotLookedUpOneByOne(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            selectCount.set(0);
            final List<DeqItem> result = dao.batchUpsert(
                    List.of(item("n1", null, null, "n1"), item(null, null, "7.00", "g"), item("n2", null, null, "n2"), item(null, null, "1.5", "i")),
                    List.of("amount"));

            assertEquals(2, selectCount.get(), "the batch lookup and one lookup by entity");
            assertEquals(1L, result.get(3).getId());
            assertEquals(List.of("1/i", "2/old-2", "100/n1", "101/g", "102/n2"), rows(dao));
        }

        // A key is looked up once and every entity with that key reuses the result and merges into the one loaded row.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void entitiesSharingADatabaseEqualKeyUpdateItsRow(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            selectCount.set(0);
            List<DeqItem> result = dao.batchUpsert(List.of(item("ABC", null, null, "x"), item("ABC", null, null, "y")), List.of("code"));

            assertEquals(1, selectCount.get(), "the single unmatched key pairs directly with the sole stored row");
            assertEquals(1L, result.get(0).getId());
            assertSame(result.get(0), result.get(1));
            assertEquals(List.of("1/y", "2/old-2"), rows(dao));

            // A new entity before them.
            selectCount.set(0);
            result = dao.batchUpsert(List.of(item("GHI", null, null, "new"), item("ABC", null, null, "a"), item("ABC", null, null, "b")), List.of("code"));

            assertEquals(2, selectCount.get(), "the batch lookup and one lookup for the key");
            assertEquals(100L, result.get(0).getId());
            assertEquals(1L, result.get(1).getId());
            assertSame(result.get(1), result.get(2));
            assertEquals(List.of("1/b", "2/old-2", "100/new"), rows(dao));

            // Two keys equal only in the database, the stored spelling first: the second one matches the row the first one paired
            // with by Java equality, and updates it instead of being inserted next to it.
            result = dao.batchUpsert(List.of(item("DEF", null, null, "d"), item("abc", null, null, "c"), item("Abc", null, null, "C")), List.of("code"));

            assertEquals(2L, result.get(0).getId());
            assertEquals(1L, result.get(1).getId());
            assertSame(result.get(1), result.get(2));
            assertEquals(List.of("1/C", "2/d", "100/new"), rows(dao));
        }

        // The same row (same id) loaded by multiple lookup batches is kept once.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void theSameRowLoadedByTwoLookupBatchesIsKeptOnce(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            final List<DeqItem> result = dao.batchUpsert(List.of(item("ABC", null, null, "x"), item("Abc", null, null, "y")), List.of("code"), 1);

            assertEquals(1L, result.get(0).getId());
            assertSame(result.get(0), result.get(1));
            assertEquals(List.of("1/y", "2/old-2"), rows(dao));

            // A composite key, as well.
            final List<DeqItem> composite = dao.batchUpsert(List.of(item("DEF", null, "2.0", "z"), item("Def", null, "2.00", "w")), List.of("code", "amount"),
                    1);

            assertEquals(2L, composite.get(0).getId());
            assertSame(composite.get(0), composite.get(1));
            assertEquals(List.of("1/y", "2/w"), rows(dao));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void repeatedKeysMergeInOrderAndUpdateEachExistingRowOnce(final boolean unchecked) throws SQLException {
            recordUpdates("deq_item");
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            final List<DeqItem> result = dao.batchUpsert(List.of(item("abc", null, "3.00", "first"), item("def", null, null, "unchanged"),
                    item("new", null, null, "inserted"), item("ABC", null, null, "second"), item("abc", null, null, "last")), List.of("code"), 1);
            assertSame(result.get(0), result.get(3));
            assertSame(result.get(0), result.get(4));
            assertEquals("last", result.get(0).getName());
            assertEquals(new BigDecimal("3.00"), result.get(0).getAmount());
            assertEquals(List.of("1/last", "2/unchanged", "100/inserted"), rows(dao));
            assertEquals(2, updates());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nullableIdUpdatesByMatchKeyAreAlsoWrittenOnlyOnce(final boolean unchecked) throws SQLException {
            recordUpdates("deq_nid");
            final CrudDao<DeqNid, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeqNidDao.class, ds) : JdbcUtil.createDao(DeqNidDao.class, ds);
            final DeqNid first = new DeqNid();
            first.setCode("ABC");
            first.setName("first");
            final DeqNid second = new DeqNid();
            second.setCode("Abc");
            second.setName("last");
            final List<DeqNid> result = dao.batchUpsert(List.of(first, second), List.of("code"), 1);
            assertSame(result.getFirst(), result.getLast());
            assertEquals(List.of("null/abc/last"), query("SELECT id, code, name FROM deq_nid"));
            assertEquals(1, updates());
        }

        // A later lookup can return the same row as an earlier lookup. A second occurrence in
        // that later result, or a different ID for the same key, still makes the match ambiguous.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void laterLookupCannotHideDuplicateRows(final boolean conflictingId) throws SQLException {
            final DeqItemDao delegate = JdbcUtil.createDao(DeqItemDao.class, ds);
            final AtomicInteger lookups = new AtomicInteger();
            final DeqItemDao duplicate = (DeqItemDao) Proxy.newProxyInstance(DeqItemDao.class.getClassLoader(), new Class<?>[] { DeqItemDao.class },
                    (proxy, method, args) -> {
                        final Object result = invoke(delegate, method, args);
                        if ("list".equals(method.getName()) && lookups.incrementAndGet() == 2) {
                            final DeqItem row = (DeqItem) ((List<?>) result).getFirst();
                            if (conflictingId) {
                                row.setId(3L);
                            } else {
                                return List.of(row, row);
                            }
                        }
                        return result;
                    });

            final List<DeqItem> input = List.of(item("abc", null, null, "first"), item("ABC", null, null, "last"));
            assertThrows(IllegalStateException.class, () -> BatchUpsert.execute(duplicate, input, List.of("code"), 1));
            assertEquals(2, lookups.get());
            assertEquals(List.of("1/old-1", "2/old-2"), rows(delegate));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void exactMatchCannotHideAnAdditionalDatabaseMatch(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            execute("INSERT INTO deq_item(id, code, name) VALUES(3, 'Abc', 'old-3')");

            assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(item("abc", null, null, "new")), List.of("code")));
            // An unrelated missing key can make the result count equal the number of distinct inputs.
            final DeqItem missing = item("other", null, null, "other");
            assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(item("abc", null, null, "new"), missing), List.of("code")));
            assertNull(missing.getId());
            assertEquals(List.of("1/old-1", "2/old-2", "3/old-3"), rows(dao));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void nonUniqueStoredIdCannotOverwriteAnotherRowAfterMatchingByCode(final boolean unchecked) throws SQLException {
            execute("DROP TABLE deq_nid");
            execute("CREATE TABLE deq_nid(id BIGINT, code VARCHAR_IGNORECASE(50), name VARCHAR(50))");
            execute("INSERT INTO deq_nid VALUES(8, 'abc', 'old-1'), (8, 'def', 'old-2')");
            final CrudDao<DeqNid, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeqNidDao.class, ds) : JdbcUtil.createDao(DeqNidDao.class, ds);
            final DeqNid first = new DeqNid();
            first.setCode("abc");
            first.setName("first");
            final DeqNid alias = new DeqNid();
            alias.setCode("ABC");
            alias.setName("second");

            // Both inputs resolve to the same row, so a count of two means the by-ID UPDATE also wrote 'def'.
            assertThrows(DuplicateResultException.class, () -> dao.batchUpsert(List.of(first, alias), List.of("code"), 1));
            assertEquals(List.of("8/abc/old-1", "8/def/old-2"), query("SELECT id, code, name FROM deq_nid ORDER BY name"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void ambiguousMatchCannotUpdateMultipleRowsWithNullIds(final boolean unchecked) throws SQLException {
            execute("DROP TABLE deq_nid");
            execute("CREATE TABLE deq_nid(id BIGINT, code VARCHAR_IGNORECASE(50), name VARCHAR(50))");
            execute("INSERT INTO deq_nid VALUES(NULL, 'abc', 'old-1'), (NULL, 'Abc', 'old-2')");
            final CrudDao<DeqNid, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeqNidDao.class, ds) : JdbcUtil.createDao(DeqNidDao.class, ds);
            final DeqNid first = new DeqNid();
            first.setCode("abc");
            first.setName("new");
            final DeqNid second = new DeqNid();
            second.setCode("Abc");
            second.setName("newer");

            assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(first), List.of("code")));
            assertThrows(DuplicateResultException.class, () -> dao.batchUpsert(List.of(first, second), List.of("code"), 1));
            assertEquals(List.of("null/abc/old-1", "null/Abc/old-2"), query("SELECT id, code, name FROM deq_nid ORDER BY name"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void databaseConfirmsUnicodeCasePairsAcrossBatches(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            execute("UPDATE deq_item SET code = 'i' WHERE id = 1");
            final List<DeqItem> saved = dao.batchUpsert(List.of(item("i", null, null, "first"), item("\u0131", null, null, "second")), List.of("code"), 1);
            assertSame(saved.get(0), saved.get(1));
            assertEquals(List.of("1/second", "2/old-2"), rows(dao));
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 16, 128 })
        void mixedTextKeysRecheckOnlyBatchesThatHadHits(final int batchSize) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(false);
            final List<DeqItem> input = new ArrayList<>();
            input.add(item("abc", null, null, "existing"));
            for (int i = 0; i < 64; i++) {
                input.add(item("fresh-" + i, null, null, "new"));
            }

            selectCount.set(0);
            final List<DeqItem> saved = dao.batchUpsert(input, List.of("code"), batchSize);
            // Only the first query found a row. Its other keys need one collation check
            // together. With a single key per query there are no undecided keys at all.
            final int batches = Math.ceilDiv(input.size(), batchSize);
            assertEquals(batches + (batchSize == 1 ? 0 : 1), selectCount.get());
            assertEquals(1L, saved.getFirst().getId());
            assertSame(input.getLast(), saved.getLast());
            assertEquals(66, rows(dao).size());
        }

        @ParameterizedTest
        @CsvSource({ "1, false, SWEDISH, Y, Ü", "10, false, SWEDISH, Y, Ü", "1, true, SWEDISH, Y, Ü", "10, true, SWEDISH, Y, Ü", "1, false, DANISH, aa, å",
                "10, true, DANISH, aa, å", "10, false, DANISH, æ, ä", "10, true, NORWEGIAN, aa, å", "10, false, FINNISH, vuosi, wuosi",
                "10, true, LITHUANIAN, i, y", "10, false, SWEDISH, Y, Ű", "10, true, DANISH, aa, ǻ" })
        void matchingTwoExactSpellingsMustStillRejectANonUniqueMatchKey(final int batchSize, final boolean composite, final String collation,
                final String first, final String second) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:non_unique_match_" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION " + collation + " STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE deq_item(id BIGINT PRIMARY KEY, code VARCHAR(50), tag CHAR(5), amount NUMERIC(10,2), name VARCHAR(50))");
                stmt.execute("INSERT INTO deq_item(id, code, name) VALUES(1, '" + first + "', 'old-1'), (2, '" + second + "', 'old-2')");
                final DeqItemDao dao = JdbcUtil.createDao(DeqItemDao.class, source);
                final List<DeqItem> input = List.of(item(first, null, null, "new"), item(second, null, null, "newer"));
                // A second, null component must keep the collation check on the other component.
                final List<String> properties = composite ? List.of("tag", "code") : List.of("code");
                assertThrows(DuplicateResultException.class, () -> dao.batchUpsert(input, properties, batchSize));
                assertEquals(List.of("1/old-1", "2/old-2"), rows(dao));
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void twoExactSpellingsCannotOverwriteBothRowsWithNullIds(final int batchSize) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:ambiguous_swedish_upsert_" + UUID.randomUUID());
            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE deq_nid(id BIGINT, code VARCHAR(50), name VARCHAR(50))");
                stmt.execute("INSERT INTO deq_nid VALUES(NULL, 'Y', 'old-1'), (NULL, '\u00dc', 'old-2')");
                final DeqNidDao dao = JdbcUtil.createDao(DeqNidDao.class, source);
                final DeqNid first = new DeqNid();
                first.setCode("Y");
                first.setName("new");
                final DeqNid second = new DeqNid();
                second.setCode("\u00dc");
                second.setName("newer");

                assertThrows(DuplicateResultException.class, () -> dao.batchUpsert(List.of(first, second), List.of("code"), batchSize));
                assertEquals(List.of("old-1", "old-2"), dao.list(Filters.isNotNull("name")).stream().map(DeqNid::getName).sorted().toList());
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void distinctMatchesWithNullIdsAreVerifiedOnlyWhenNeeded(final int batchSize) throws SQLException {
            execute("INSERT INTO deq_nid VALUES(NULL, 'other', 'old-2')");
            final DeqNidDao dao = JdbcUtil.createDao(DeqNidDao.class, ds);
            final DeqNid first = new DeqNid();
            first.setCode("abc");
            first.setName("first");
            final DeqNid second = new DeqNid();
            second.setCode("other");
            second.setName("last");

            selectCount.set(0);
            dao.batchUpsert(List.of(first, second), List.of("code"), batchSize);
            assertEquals(batchSize == 1 ? 2 : 3, selectCount.get());
            assertEquals(List.of("null/abc/first", "null/other/last"), query("SELECT id, code, name FROM deq_nid ORDER BY code"));
        }

        @Test
        void multipleUpdatedRowsAfterAConcurrentInsertRollBackTheBatch() throws SQLException {
            execute("DROP TABLE deq_nid");
            execute("CREATE TABLE deq_nid(id BIGINT, code VARCHAR_IGNORECASE(50), name VARCHAR(50))");
            execute("INSERT INTO deq_nid VALUES(NULL, 'abc', 'old-1'), (NULL, 'xyz', 'old-2')");
            final DeqNidDao delegate = JdbcUtil.createDao(DeqNidDao.class, ds);
            final AtomicInteger writes = new AtomicInteger();
            final DeqNidDao racing = (DeqNidDao) Proxy.newProxyInstance(DeqNidDao.class.getClassLoader(), new Class<?>[] { DeqNidDao.class },
                    (proxy, method, args) -> {
                        if ("update".equals(method.getName()) && writes.incrementAndGet() == 2) {
                            // Commit a conflicting spelling on a separate connection after both lookups.
                            execute("INSERT INTO deq_nid VALUES(NULL, 'XYZ', 'old-3')");
                        }
                        return invoke(delegate, method, args);
                    });
            final DeqNid first = new DeqNid();
            first.setCode("abc");
            first.setName("new-1");
            final DeqNid second = new DeqNid();
            second.setCode("xyz");
            second.setName("new-2");

            assertThrows(DuplicateResultException.class, () -> BatchUpsert.execute(racing, List.of(first, second), List.of("code"), 1));
            assertEquals(2, writes.get());
            assertEquals(List.of("null/abc/old-1", "null/xyz/old-2", "null/XYZ/old-3"), query("SELECT id, code, name FROM deq_nid ORDER BY name"));
        }

        // Swedish primary-strength collation equates Y and \u00dc. An exact match for Y must not
        // turn a second spelling into an insert, even when both lookups returned the same row.
        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 10 })
        void databaseConfirmsAliasesOutsideTheUsualTextComparisons(final int batchSize) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:swedish_upsert_" + UUID.randomUUID());

            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION SWEDISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE deq_item(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, code VARCHAR(50) UNIQUE, "
                        + "tag CHAR(5), amount NUMERIC(10,2), name VARCHAR(50))");
                stmt.execute("INSERT INTO deq_item(code, name) VALUES('Y', 'old')");

                final DeqItemDao dao = JdbcUtil.createDao(DeqItemDao.class, source);
                final List<DeqItem> saved = dao.batchUpsert(
                        List.of(item("Y", null, null, "first"), item("new", null, null, "inserted"), item("\u00dc", null, null, "second")), List.of("code"),
                        batchSize);
                assertSame(saved.getFirst(), saved.getLast());
                assertEquals(List.of("1/second", "2/inserted"), rows(dao));

                final List<DeqItem> reversed = dao.batchUpsert(List.of(item("\u00dc", null, null, "alias"), item("Y", null, null, "last")), List.of("code"),
                        batchSize);
                assertSame(reversed.getFirst(), reversed.getLast());
                assertEquals(List.of("1/last", "2/inserted"), rows(dao));

                // Neither input has the spelling stored in the table.
                final List<DeqItem> aliases = dao.batchUpsert(List.of(item("y", null, null, "one"), item("\u00dc", null, null, "two")), List.of("code"),
                        batchSize);
                assertSame(aliases.getFirst(), aliases.getLast());
                assertEquals(List.of("1/two", "2/inserted"), rows(dao));
            }
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 10 })
        void collationVariantsShareAnExistingRowAcrossLookups(final int batchSize) throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:accent_upsert_" + UUID.randomUUID());

            try (Connection connection = source.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("SET COLLATION ENGLISH STRENGTH PRIMARY");
                stmt.execute("CREATE TABLE deq_item(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, code VARCHAR(50), "
                        + "tag CHAR(5), amount NUMERIC(10,2), name VARCHAR(50))");
                stmt.execute("INSERT INTO deq_item(code, name) VALUES('\u00e1bc', 'old')");

                final DeqItemDao dao = JdbcUtil.createDao(DeqItemDao.class, source);
                final List<DeqItem> saved = dao.batchUpsert(List.of(item("\u00e1bc", null, null, "first"), item("abc", null, null, "second")), List.of("code"),
                        batchSize);
                assertSame(saved.get(0), saved.get(1));
                assertEquals(List.of("1/second"), rows(dao));

                stmt.execute("UPDATE deq_item SET code = 'foo-bar'");
                final List<DeqItem> aliases = dao.batchUpsert(
                        List.of(item("foo-bar", null, null, "exact"), item("foobar", null, null, "no dash"), item("foo bar", null, null, "space")),
                        List.of("code"), batchSize);
                assertSame(aliases.getFirst(), aliases.get(1));
                assertSame(aliases.getFirst(), aliases.getLast());
                assertEquals(List.of("1/space"), rows(dao));

                stmt.execute("UPDATE deq_item SET code = 'arch\u00e6ology'");
                final List<DeqItem> expanded = dao.batchUpsert(
                        List.of(item("arch\u00e6ology", null, null, "exact"), item("archaeology", null, null, "expanded")), List.of("code"), batchSize);
                assertSame(expanded.getFirst(), expanded.getLast());
                assertEquals(List.of("1/expanded"), rows(dao));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void caseSensitiveMatchesRemainDistinct(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            execute("UPDATE deq_item SET name = 'Case' WHERE id = 1");
            execute("UPDATE deq_item SET name = 'case' WHERE id = 2");
            final List<DeqItem> saved = dao.batchUpsert(List.of(item("a", null, null, "case"), item("b", null, null, "Case")), List.of("name"));
            assertEquals(List.of(2L, 1L), saved.stream().map(DeqItem::getId).toList());
            assertEquals(List.of("1/b/Case", "2/a/case"), query("SELECT id, code, name FROM deq_item ORDER BY id"));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void twoRowsSharingAKeyAreStillReported(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            execute("INSERT INTO deq_item(id, code, name) VALUES(3, 'abc', 'old-3')");

            assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(item("abc", null, null, "x")), List.of("code")));
            assertThrows(IllegalStateException.class,
                    () -> dao.batchUpsert(List.of(item("ABC", null, null, "x"), item("Abc", null, null, "y")), List.of("code"), 1));
            assertEquals(List.of("1/old-1", "2/old-2", "3/old-3"), rows(dao));
        }

        // Inside a transaction, the lookups by entity run in the scope of the batch upsert; one that finds several rows throws
        // DuplicateResultException, as upsert does, and marks the transaction rollback-only.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void lookupsByEntityRunInTheScopeOfAnOuterTransaction(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);
            SqlTransaction tran = JdbcUtil.beginTransaction(ds);

            try {
                final List<DeqItem> result = dao.batchUpsert(List.of(item("ABC", null, null, "x"), item("new", null, null, "n")), List.of("code"));

                assertEquals(1L, result.get(0).getId());
                assertEquals(SqlTransaction.Status.ACTIVE, tran.status());
                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(List.of("1/x", "2/old-2", "100/n"), rows(dao));

            // 'abc' and 'Abc' both match "aBC" in the database (no unique key on code).
            execute("INSERT INTO deq_item(id, code, name) VALUES(3, 'Abc', 'old-3')");
            tran = JdbcUtil.beginTransaction(ds);

            try {
                assertThrows(DuplicateResultException.class,
                        () -> dao.batchUpsert(List.of(item("aBC", null, null, "y"), item("other", null, null, "o")), List.of("code")));
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, tran.status());
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(List.of("1/x", "2/old-2", "3/old-3", "100/n"), rows(dao));
        }

        // A row with a NULL id paired by its lookup is updated by its match key (the id alone need not identify it).
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aNullIdRowPairedByItsLookupIsUpdatedByItsMatchKey(final boolean unchecked) throws SQLException {
            final CrudDao<DeqNid, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedDeqNidDao.class, ds) : JdbcUtil.createDao(DeqNidDao.class, ds);
            final DeqNid entity = new DeqNid();
            entity.setCode("ABC");
            entity.setName("new");

            final List<DeqNid> result = dao.batchUpsert(List.of(entity), List.of("code"));

            assertNull(result.get(0).getId());
            assertEquals("abc", result.get(0).getCode());
            assertEquals(List.of("null/abc/new"), query("SELECT id, code, name FROM deq_nid"));
        }

        // The stored match value is kept for an entity paired by its lookup, as for one paired by Java equality (the match
        // properties are not merged into the loaded row); single-entity upsert(entity, matchPropNames) matches this behavior.
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void theStoredMatchValueIsKept(final boolean unchecked) throws SQLException {
            final CrudDao<DeqItem, Long, ?> dao = deqDao(unchecked);

            final List<DeqItem> result = dao.batchUpsert(List.of(item("ABC", null, null, "x")), List.of("code"));

            assertEquals("abc", result.get(0).getCode());
            assertEquals(List.of("1/abc/x", "2/def/old-2"), query("SELECT id, code, name FROM deq_item ORDER BY id"));

            dao.upsert(item("DEF", null, null, "y"), List.of("code"));
            assertEquals(List.of("1/abc/x", "2/def/y"), query("SELECT id, code, name FROM deq_item ORDER BY id"));
        }
    }

    // ==================== ValidatedBatchList End-to-End & Mutating Override (H2) ====================

    @SuppressWarnings("unchecked")
    @Test
    public void validatedBatchList_noLeakNonAliasingSetEndToEndAndMutatingOverride() throws SQLException {
        final BatchSimpleEntity a = new BatchSimpleEntity(1L, "a");
        final BatchSimpleEntity b = new BatchSimpleEntity(2L, "b");
        final BatchSimpleEntity c = new BatchSimpleEntity(3L, "c");

        final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> readOnly = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
        final Iterator<BatchSimpleEntity> readIt = readOnly.iterator();
        assertSame(a, readIt.next());
        assertSame(b, readIt.next());
        assertTrue(readOnly.isUnmodified(), "read-only iteration must not mark ValidatedBatchList modified");

        final List<Consumer<BatchUpsert.ValidatedBatchList<BatchSimpleEntity>>> mutators = List.of(l -> l.remove(0), l -> l.remove(a),
                BatchUpsert.ValidatedBatchList::removeFirst, BatchUpsert.ValidatedBatchList::removeLast, l -> l.removeRange(0, 1), l -> l.subList(0, 1).clear(),
                l -> l.removeAll(List.of(a)), l -> l.retainAll(List.of(a)), l -> l.removeIf(e -> e.getId() == 1L), BatchUpsert.ValidatedBatchList::clear,
                l -> l.replaceAll(e -> c), l -> l.sort(Comparator.comparing(BatchSimpleEntity::getId)), l -> l.add(1, c), l -> l.addFirst(c), l -> l.addLast(c),
                l -> l.addAll(List.of(c)), l -> l.addAll(1, List.of(c)), l -> l.reversed().set(0, c), l -> l.reversed().add(c), l -> l.reversed().addFirst(c),
                l -> l.reversed().removeLast(), l -> {
                    final Iterator<BatchSimpleEntity> it = l.reversed().iterator();
                    it.next();
                    it.remove();
                }, l -> {
                    final Iterator<BatchSimpleEntity> it = l.iterator();
                    it.next();
                    it.remove();
                }, l -> {
                    final ListIterator<BatchSimpleEntity> it = l.listIterator(1);
                    it.next();
                    it.set(c);
                }, l -> l.listIterator(1).add(c), l -> {
                    final ListIterator<BatchSimpleEntity> it = l.listIterator(1);
                    it.previous();
                    it.remove();
                }, l -> l.subList(0, 2).set(0, c), l -> l.subList(1, 2).add(c), l -> l.subList(0, 1).remove(0), l -> l.subList(0, 2).addAll(List.of(c)),
                l -> l.subList(0, 2).removeIf(e -> e.getId() == 2L), l -> l.subList(0, 2).replaceAll(e -> c),
                l -> l.subList(0, 2).sort(Comparator.comparing(BatchSimpleEntity::getId)), l -> l.subList(0, 2).subList(0, 1).clear(), l -> {
                    final ListIterator<BatchSimpleEntity> it = l.subList(0, 2).listIterator();
                    it.next();
                    it.set(c);
                });
        for (final Consumer<BatchUpsert.ValidatedBatchList<BatchSimpleEntity>> mutator : mutators) {
            final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> vbl = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
            assertTrue(vbl.isUnmodified());
            mutator.accept(vbl);
            assertFalse(vbl.isUnmodified(), "every mutator must mark ValidatedBatchList modified");
        }

        // Reads, including those AbstractList implements through listIterator(), and merely obtaining an iterator or a view,
        // keep the list reusable without the second copy and null scan.
        final List<Consumer<BatchUpsert.ValidatedBatchList<BatchSimpleEntity>>> readers = List.of(l -> l.indexOf(b), l -> l.lastIndexOf(a),
                l -> l.equals(List.of(a, b)), l -> l.hashCode(), l -> l.contains(c), l -> l.toString(), l -> l.listIterator(1), l -> {
                    final ListIterator<BatchSimpleEntity> it = l.listIterator(2);
                    it.previous();
                    it.previous();
                }, l -> l.subList(0, 1), l -> l.subList(0, 2).indexOf(b), l -> l.subList(0, 2).get(1), l -> l.reversed().get(0), l -> l.reversed().indexOf(a),
                l -> l.stream().count());
        for (final Consumer<BatchUpsert.ValidatedBatchList<BatchSimpleEntity>> reader : readers) {
            final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> vbl = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
            reader.accept(vbl);
            assertTrue(vbl.isUnmodified(), "a read must not mark ValidatedBatchList modified");
            assertEquals(List.of(a, b), vbl);
        }

        // H2 end-to-end tests for CrudDao, UncheckedCrudDao, and a dynamic proxy overriding batchUpsert.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_vbl_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE batch_simple_entity (id BIGINT PRIMARY KEY, name VARCHAR(64))");

            final BatchSimpleCrudDao checkedDao = JdbcUtil.createDao(BatchSimpleCrudDao.class, ds);
            final BatchSimpleUncheckedCrudDao uncheckedDao = JdbcUtil.createDao(BatchSimpleUncheckedCrudDao.class, ds);
            // Use a dynamic proxy rather than declaring a DAO interface overriding batchUpsert in this package.
            final AtomicReference<Consumer<Collection<? extends BatchSimpleEntity>>> mutatingHook = new AtomicReference<>();
            final AtomicReference<Collection<?>> insertArgument = new AtomicReference<>();
            final BatchSimpleCrudDao mutatingDao = (BatchSimpleCrudDao) Proxy.newProxyInstance(BatchSimpleCrudDao.class.getClassLoader(),
                    new Class<?>[] { BatchSimpleCrudDao.class }, (proxy, method, args) -> {
                        if ("batchInsert".equals(method.getName())) {
                            insertArgument.set((Collection<?>) args[0]);
                        }
                        if ("batchUpsert".equals(method.getName())) {
                            if (args != null && args.length == 3) {
                                final Consumer<Collection<? extends BatchSimpleEntity>> hook = mutatingHook.get();
                                if (hook != null) {
                                    hook.accept((Collection<? extends BatchSimpleEntity>) args[0]);
                                }
                            }
                            return InvocationHandler.invokeDefault(proxy, method, args);
                        }
                        try {
                            return method.invoke(checkedDao, args);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });

            // 1) Checked CrudDao batchUpsert(Set, batchSize) all-insert returns a plain ArrayList (never ValidatedBatchList),
            // and re-passing the returned list back into batchUpsert works and is not aliased.
            final Set<BatchSimpleEntity> checkedSet = new LinkedHashSet<>(List.of(new BatchSimpleEntity(1L, "one"), new BatchSimpleEntity(2L, "two")));
            final List<BatchSimpleEntity> checkedInserted = checkedDao.batchUpsert(checkedSet, 10);
            assertEquals(ArrayList.class, checkedInserted.getClass(), "all-insert batchUpsert must return a plain ArrayList");
            assertEquals(2, checkedInserted.size());

            checkedInserted.get(0).setName("one-updated");
            final List<BatchSimpleEntity> checkedRepassed = checkedDao.batchUpsert(checkedInserted, 10);
            assertEquals(ArrayList.class, checkedRepassed.getClass());
            assertNotSame(checkedInserted, checkedRepassed);
            assertEquals("one-updated", checkedDao.getOrNull(1L).getName());

            // Re-passing a returned all-insert list after mutating element 0 to null must fail validation.
            final List<BatchSimpleEntity> freshChecked = checkedDao.batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(3L, "three"))), 10);
            assertEquals(ArrayList.class, freshChecked.getClass());
            freshChecked.set(0, null);
            assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(freshChecked, 10));

            // 2) UncheckedCrudDao batchUpsert(Set, batchSize) end-to-end (all-insert + mixed insert/update).
            final Set<BatchSimpleEntity> uncheckedSet = new LinkedHashSet<>(List.of(new BatchSimpleEntity(10L, "ten"), new BatchSimpleEntity(11L, "eleven")));
            final List<BatchSimpleEntity> uncheckedInserted = uncheckedDao.batchUpsert(uncheckedSet, 10);
            assertEquals(ArrayList.class, uncheckedInserted.getClass());
            assertEquals(2, uncheckedInserted.size());
            assertEquals("ten", uncheckedDao.getOrNull(10L).getName());

            final Set<BatchSimpleEntity> mixedSet = new LinkedHashSet<>(List.of(new BatchSimpleEntity(10L, "ten-v2"), new BatchSimpleEntity(12L, "twelve")));
            final List<BatchSimpleEntity> uncheckedMixed = uncheckedDao.batchUpsert(mixedSet, 10);
            assertEquals(ArrayList.class, uncheckedMixed.getClass());
            assertEquals("ten-v2", uncheckedDao.getOrNull(10L).getName());
            assertEquals("twelve", uncheckedDao.getOrNull(12L).getName());

            // 3) Overriding 3-arg batchUpsert to mutate the handed-off ValidatedBatchList before super.batchUpsert(...).
            try {
                // set(0, null) -> re-validated -> IAE
                mutatingHook.set(entities -> ((List<BatchSimpleEntity>) entities).set(0, null));
                assertThrows(IllegalArgumentException.class,
                        () -> mutatingDao.batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(20L, "x"), new BatchSimpleEntity(21L, "y"))), 10));

                // add(int, null) -> re-validated -> IAE
                mutatingHook.set(entities -> ((List<BatchSimpleEntity>) entities).add(1, null));
                assertThrows(IllegalArgumentException.class,
                        () -> mutatingDao.batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(20L, "x"), new BatchSimpleEntity(21L, "y"))), 10));

                // clear() -> empty result, no rows inserted
                mutatingHook.set(Collection::clear);
                final List<BatchSimpleEntity> clearedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(22L, "x"), new BatchSimpleEntity(23L, "y"))), 10);
                assertEquals(ArrayList.class, clearedResult.getClass());
                assertTrue(clearedResult.isEmpty());
                assertNull(checkedDao.getOrNull(22L));

                // remove(0) -> inserts only remaining element, returned plain ArrayList not aliased to override's reference
                final AtomicReference<Collection<? extends BatchSimpleEntity>> capturedRef = new AtomicReference<>();
                mutatingHook.set(entities -> {
                    capturedRef.set(entities);
                    ((List<BatchSimpleEntity>) entities).remove(0);
                });
                final List<BatchSimpleEntity> removedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(24L, "skip"), new BatchSimpleEntity(25L, "keep"))), 10);
                assertEquals(ArrayList.class, removedResult.getClass());
                assertNotSame(capturedRef.get(), removedResult);
                assertEquals(1, removedResult.size());
                assertEquals(25L, removedResult.getFirst().getId());
                assertNull(checkedDao.getOrNull(24L));
                assertNotNull(checkedDao.getOrNull(25L));

                // iterator().remove() -> inserts only remaining element, returned plain ArrayList not aliased
                mutatingHook.set(entities -> {
                    capturedRef.set(entities);
                    final Iterator<? extends BatchSimpleEntity> it = entities.iterator();
                    it.next();
                    it.remove();
                });
                final List<BatchSimpleEntity> iterRemovedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(26L, "skip"), new BatchSimpleEntity(27L, "keep"))), 10);
                assertEquals(ArrayList.class, iterRemovedResult.getClass());
                assertNotSame(capturedRef.get(), iterRemovedResult);
                assertEquals(1, iterRemovedResult.size());
                assertEquals(27L, iterRemovedResult.getFirst().getId());
                assertNull(checkedDao.getOrNull(26L));
                assertNotNull(checkedDao.getOrNull(27L));

                // Unmodified reuse path marks ValidatedBatchList consumed and still returns plain non-aliased ArrayList.
                mutatingHook.set(capturedRef::set);
                final List<BatchSimpleEntity> reusedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new BatchSimpleEntity(28L, "first"), new BatchSimpleEntity(29L, "second"))), 10);
                assertEquals(ArrayList.class, reusedResult.getClass());
                assertNotSame(capturedRef.get(), reusedResult);
                assertEquals(ArrayList.class, insertArgument.get().getClass());
                assertNotSame(capturedRef.get(), insertArgument.get());
                assertNotSame(insertArgument.get(), reusedResult);
                insertArgument.get().clear();
                assertEquals(2, reusedResult.size());
                assertTrue(capturedRef.get() instanceof BatchUpsert.ValidatedBatchList);
                final BatchUpsert.ValidatedBatchList<BatchSimpleEntity> consumed = (BatchUpsert.ValidatedBatchList<BatchSimpleEntity>) capturedRef.get();
                assertFalse(consumed.isUnmodified(), "ValidatedBatchList must be marked consumed so it can never be reused on a second call");

                // Re-passing a consumed captured ValidatedBatchList mutated to hold null must trigger re-validation and throw IAE.
                consumed.set(0, null);
                assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(consumed, 10));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(consumed, List.of("id"), 10));
            } finally {
                mutatingHook.set(null);
            }
        }
    }

    // ==================== Shared Test Fixtures ====================

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    public static class SubItem extends Item {
        private String extra;

        public SubItem() {
        }

        public SubItem(final Long id, final String code, final String label, final String extra) {
            super(id, code, label);
            this.extra = extra;
        }

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    public static class ReadOnlySubItem extends Item {
        public ReadOnlySubItem() {
        }

        public ReadOnlySubItem(final Long id, final String code, final String label) {
            super(id, code, label);
        }

        public String getComputed() {
            return getCode() + ":" + getLabel();
        }
    }

    @Table("batch_simple_entity")
    public static class BatchSimpleEntity {
        @Id
        private Long id;
        private String name;

        public BatchSimpleEntity() {
        }

        public BatchSimpleEntity(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    public interface BatchSimpleCrudDao extends CrudDao<BatchSimpleEntity, Long, BatchSimpleCrudDao> {
    }

    public interface BatchSimpleUncheckedCrudDao extends UncheckedCrudDao<BatchSimpleEntity, Long, BatchSimpleUncheckedCrudDao> {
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

    @Table("spelling_user")
    public static class SpellingUser {
        @Id
        private Long id;
        private String email;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface SpellingUserDao extends CrudDao<SpellingUser, Long, SpellingUserDao> {
    }

    public interface UncheckedSpellingUserDao extends UncheckedCrudDao<SpellingUser, Long, UncheckedSpellingUserDao> {
    }

    @Table("nullable_spelling_user")
    public static class NullableIdUser extends SpellingUser {
    }

    public interface NullableIdUserDao extends CrudDao<NullableIdUser, Long, NullableIdUserDao> {
    }

    public static final class CountUpdate implements Trigger {
        @Override
        public void fire(final Connection conn, final Object[] oldRow, final Object[] newRow) throws SQLException {
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("INSERT INTO update_audit VALUES (1)");
            }
        }
    }

    @Table("deq_item")
    public static class DeqItem {
        @Id
        private Long id;
        private String code;
        private String tag;
        private BigDecimal amount;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public void setAmount(final BigDecimal amount) {
            this.amount = amount;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface DeqItemDao extends CrudDao<DeqItem, Long, DeqItemDao> {
    }

    public interface UncheckedDeqItemDao extends UncheckedCrudDao<DeqItem, Long, UncheckedDeqItemDao> {
    }

    @Table("deq_nid")
    public static class DeqNid {
        @Id
        private Long id;
        private String code;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface DeqNidDao extends CrudDao<DeqNid, Long, DeqNidDao> {
    }

    public interface UncheckedDeqNidDao extends UncheckedCrudDao<DeqNid, Long, UncheckedDeqNidDao> {
    }

    @Test
    public void batchUpsert_concurrentlyEmptiedNonListCollectionReturnsEmptyAfterValidatingMatchProps() throws SQLException {
        when(dao.targetEntityClass()).thenReturn(Item.class);
        final Collection<Item> concurrentlyEmptied = new AbstractCollection<>() {
            @Override
            public Iterator<Item> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };

        assertTrue(BatchUpsert.execute(dao, concurrentlyEmptied, match, 2).isEmpty());
        verify(dao, never()).list(any(Condition.class));
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Table("idless_item")
    public static class IdlessItem {
        private String code;
        private String label;
    }

    public interface IdlessItemDao extends CrudDao<IdlessItem, String, IdlessItemDao> {
    }

    @Test
    public void batchUpsert_idlessEntityAcrossMultipleBatchesDeduplicatesRepeatedRowWithoutRowId() throws SQLException {
        final IdlessItemDao idlessDao = mock(IdlessItemDao.class);
        final DataSource source = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(idlessDao.dataSource()).thenReturn(source);
        when(idlessDao.targetEntityClass()).thenReturn(IdlessItem.class);
        when(source.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);

        final IdlessItem stored = new IdlessItem("abc", "old");
        final IdlessItem firstInput = new IdlessItem("abc", "first");
        final IdlessItem secondInput = new IdlessItem("ABC", "second");
        // Batch 1 ("abc") and Batch 2 ("ABC") both return the same case-insensitive row "abc"
        when(idlessDao.list(any(Condition.class))).thenReturn(List.of(stored), List.of(new IdlessItem("abc", "old")));
        when(idlessDao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(stored));

        final List<IdlessItem> result = BatchUpsert.execute(idlessDao, List.of(firstInput, secondInput), List.of("code"), 1);

        assertEquals(2, result.size());
        assertSame(stored, result.get(0));
        assertSame(stored, result.get(1));
        assertEquals("second", stored.getLabel());
        verify(idlessDao).batchUpdate(List.of(stored), 1);
        verify(conn).commit();
    }
}
