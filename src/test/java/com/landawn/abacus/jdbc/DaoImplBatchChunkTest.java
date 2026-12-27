package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;

@Tag("2025")
class DaoImplBatchChunkTest extends DaoImplAnnotatedQueryTestSupport {
    @Table("chunk_item")
    @lombok.Data
    public static class Item {
        @Id
        private Long id;
        private String name;
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
        @Query(value = "INSERT INTO chunk_item (name) VALUES (:name)", batch = true)
        List<Long> addItems(List<Item> items, int batchSize) throws SQLException;

        @Query(value = "DELETE FROM chunk_item WHERE id = ?", batch = true, collectionAsSingleParameter = true)
        long removeItems(List<Long> ids, int batchSize) throws SQLException;
    }

    @lombok.Data
    public static class Parent {
        private long id;
        @JoinedBy("id=parentId")
        private List<Child> children;
    }

    @lombok.Data
    public static class Child {
        private long parentId;
    }

    public interface ParentDao extends Dao<Parent, ParentDao>, JoinEntityHelper<Parent, ParentDao> {
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void joinsBindTheLastCapturedKeyEvenIfTheInputIsClearedAfterTheFirstChunk(final boolean delete) throws SQLException {
        final ParentDao dao = create(ParentDao.class);
        final List<Parent> input = new ArrayList<>();
        for (int i = 1; i <= JdbcUtil.DEFAULT_BATCH_SIZE + 1; i++) {
            final Parent parent = new Parent();
            parent.setId(i);
            input.add(parent);
        }
        final long lastKey = input.getLast().getId();

        if (delete) {
            when(statement.executeUpdate()).thenAnswer(invocation -> {
                input.clear();
                return 2;
            }).thenReturn(1);
            assertEquals(3, dao.deleteJoinEntities(input, "children"));
            verify(statement, times(2)).executeUpdate();
            verify(connection).commit();
        } else {
            when(statement.executeQuery()).thenAnswer(invocation -> {
                input.clear();
                return rows;
            });
            dao.loadJoinEntities(input, "children", null);
            verify(statement, times(2)).executeQuery();
        }

        verify(statement).setLong(1, lastKey);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void insertKeepsDefaultKeyPositionsWhenTheCallerClearsItsListBetweenChunks(final boolean annotated) throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final List<Item> original = List.of(new Item(), new Item(), new Item());
        final List<Item> input = new ArrayList<>(original);
        when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
        when(statement.executeBatch()).thenAnswer(invocation -> {
            input.clear();
            return new int[] { 1, 1 };
        }).thenReturn(new int[] { 1 });
        when(statement.getGeneratedKeys()).thenReturn(rows);
        when(rows.next()).thenReturn(true, true, false, true, false);
        when(rows.getLong(1)).thenReturn(0L, 0L, 47L);
        when(rows.getObject(1)).thenReturn(0L, 0L, 47L);

        final List<Long> ids = annotated ? dao.addItems(input, 2) : dao.batchInsert(input, 2);

        assertEquals(List.of(0L, 0L, 47L), ids);
        assertEquals(ids, original.stream().map(Item::getId).toList());
        verify(statement, times(3)).addBatch();
        verify(statement, times(2)).executeBatch();
        verify(connection).commit();
    }

    @Test
    void deleteBindsTheCapturedIdsInOrderAndCountsOnlyPositiveResults() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final List<Long> input = new ArrayList<>(List.of(11L, 12L, 13L));
        when(statement.executeBatch()).thenAnswer(invocation -> {
            input.clear();
            return new int[] { 2, Statement.SUCCESS_NO_INFO };
        }).thenReturn(new int[] { 3 });

        assertEquals(5, dao.batchDeleteByIds(input, 2));

        final InOrder calls = inOrder(statement, connection);
        calls.verify(statement).setLong(1, 11L);
        calls.verify(statement).setLong(1, 12L);
        calls.verify(statement).executeBatch();
        calls.verify(statement).setLong(1, 13L);
        calls.verify(statement).executeBatch();
        calls.verify(connection).commit();
    }

    @Test
    void saveUsesOneBatchWhenTheChunkLimitExceedsTheInputSize() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        when(statement.executeBatch()).thenReturn(new int[] { Integer.MAX_VALUE, 1 });

        dao.batchSave(List.of(new Item(), new Item()), Integer.MAX_VALUE);

        verify(statement, times(2)).addBatch();
        verify(statement).executeBatch();
        verify(connection).commit();
    }

    @Test
    void largeUpdateOverflowAcrossChunksRollsBackBeforeCommit() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        when(statement.executeLargeBatch()).thenReturn(new long[] { Long.MAX_VALUE, 0 }, new long[] { 1 });

        assertThrows(ArithmeticException.class, () -> dao.removeItems(List.of(1L, 2L, 3L), 2));

        verify(statement, times(2)).executeLargeBatch();
        verify(connection).rollback();
        verify(connection, never()).commit();
    }
}
