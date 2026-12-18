package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;

import lombok.Data;

/**
 * A DAO whose {@code dataSource()} returns {@code null} cannot open a transaction. A multi-row batch, which promises one,
 * throws the same {@link IllegalStateException} as a multi-row batchUpsert before any statement runs; it failed with an
 * unrelated {@link IllegalArgumentException} about a null data source. So does a {@code @Transactional} method whose
 * propagation is not {@code SUPPORTS}: the interceptor needs the data source before the method body runs.
 */
class DaoImplNullDataSourceBatchTest extends DaoImplAnnotatedQueryTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "batchInsert", "batchSave", "batchUpdate", "batchDelete", "batchDeleteByIds", "customBatchUpdate", "customBatchInsert" })
    void aMultiRowBatchWithoutADataSourceThrowsIllegalStateException(final String operation) throws SQLException {
        final NullSourceItemDao dao = create(NullSourceItemDao.class);
        final List<Item> items = List.of(new Item(1L, "a"), new Item(2L, "b"));

        final Executable call = switch (operation) {
            case "batchInsert" -> () -> dao.batchInsert(items);
            case "batchSave" -> () -> dao.batchSave(items);
            case "batchUpdate" -> () -> dao.batchUpdate(items);
            case "batchDelete" -> () -> dao.batchDelete(items);
            case "batchDeleteByIds" -> () -> dao.batchDeleteByIds(List.of(1L, 2L));
            case "customBatchUpdate" -> () -> dao.renameAll(items);
            default -> () -> dao.addAll(items);
        };

        final IllegalStateException failure = assertThrows(IllegalStateException.class, call);
        assertTrue(failure.getMessage().contains("dataSource()"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @org.junit.jupiter.api.Test
    void deletingTheJoinEntitiesOfSeveralOwnersWithoutADataSourceThrowsIllegalStateException() throws SQLException {
        JdbcUtil.createDao(NullSourceChildDao.class, source);
        final NullSourceParentDao dao = create(NullSourceParentDao.class);
        final NullSourceParent first = new NullSourceParent();
        first.setId(1L);
        final NullSourceParent second = new NullSourceParent();
        second.setId(2L);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.deleteJoinEntities(List.of(first, second), "children"));
        assertTrue(failure.getMessage().contains("dataSource()"), failure.getMessage());
        final IllegalStateException byType = assertThrows(IllegalStateException.class,
                () -> dao.deleteJoinEntities(List.of(first, second), NullSourceChild.class));
        assertTrue(byType.getMessage().contains("dataSource()"), byType.getMessage());
        final IllegalStateException all = assertThrows(IllegalStateException.class, () -> dao.deleteAllJoinEntities(List.of(first, second)));
        assertTrue(all.getMessage().contains("dataSource()"), all.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = { "multiRowBatch", "singleRowBatch", "single", "requiresNew", "mandatory", "notSupported", "never" })
    void aTransactionalMethodWithoutADataSourceThrowsIllegalStateException(final String method) throws SQLException {
        final TransactionalNullSourceItemDao dao = create(TransactionalNullSourceItemDao.class);
        final List<Item> items = List.of(new Item(1L, "a"), new Item(2L, "b"));

        final Executable call = switch (method) {
            case "multiRowBatch" -> () -> dao.renameAll(items);
            case "singleRowBatch" -> () -> dao.renameAll(List.of(new Item(1L, "a")));
            case "single" -> () -> dao.rename(1L, "a");
            case "requiresNew" -> () -> dao.renameInNewTransaction(1L, "a");
            case "mandatory" -> () -> dao.renameInCallersTransaction(1L, "a");
            case "notSupported" -> () -> dao.renameOutsideTransaction(1L, "a");
            default -> () -> dao.renameNeverInTransaction(1L, "a");
        };

        final IllegalStateException failure = assertThrows(IllegalStateException.class, call);
        assertTrue(failure.getMessage().contains("dataSource()"), failure.getMessage());
        verify(connection, never()).prepareStatement(anyString());
    }

    public interface TransactionalNullSourceItemDao extends CrudDao<Item, Long, TransactionalNullSourceItemDao> {
        @Override
        default DataSource dataSource() {
            return null;
        }

        @Transactional
        @Query(value = "UPDATE item SET name = :name WHERE id = :id", batch = true)
        int renameAll(List<Item> items) throws SQLException;

        @Transactional
        @Query("UPDATE item SET name = :name WHERE id = :id")
        int rename(@com.landawn.abacus.jdbc.annotation.Bind("id") long id, @com.landawn.abacus.jdbc.annotation.Bind("name") String name) throws SQLException;

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("UPDATE item SET name = :name WHERE id = :id")
        int renameInNewTransaction(@com.landawn.abacus.jdbc.annotation.Bind("id") long id, @com.landawn.abacus.jdbc.annotation.Bind("name") String name)
                throws SQLException;

        @Transactional(propagation = Propagation.MANDATORY)
        @Query("UPDATE item SET name = :name WHERE id = :id")
        int renameInCallersTransaction(@com.landawn.abacus.jdbc.annotation.Bind("id") long id, @com.landawn.abacus.jdbc.annotation.Bind("name") String name)
                throws SQLException;

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("UPDATE item SET name = :name WHERE id = :id")
        int renameOutsideTransaction(@com.landawn.abacus.jdbc.annotation.Bind("id") long id, @com.landawn.abacus.jdbc.annotation.Bind("name") String name)
                throws SQLException;

        @Transactional(propagation = Propagation.NEVER)
        @Query("UPDATE item SET name = :name WHERE id = :id")
        int renameNeverInTransaction(@com.landawn.abacus.jdbc.annotation.Bind("id") long id, @com.landawn.abacus.jdbc.annotation.Bind("name") String name)
                throws SQLException;
    }

    public interface NullSourceParentDao extends Dao<NullSourceParent, NullSourceParentDao>, JoinEntityHelper<NullSourceParent, NullSourceParentDao> {
        @Override
        default DataSource dataSource() {
            return null;
        }
    }

    public interface NullSourceChildDao extends Dao<NullSourceChild, NullSourceChildDao> {
    }

    @Data
    public static class NullSourceParent {
        private long id;
        @JoinedBy("id=parentId")
        private List<NullSourceChild> children;
    }

    @Data
    public static class NullSourceChild {
        private long parentId;
    }

    public interface NullSourceItemDao extends CrudDao<Item, Long, NullSourceItemDao> {
        @Override
        default DataSource dataSource() {
            return null;
        }

        @Query(value = "UPDATE item SET name = :name WHERE id = :id", batch = true)
        int renameAll(List<Item> items) throws SQLException;

        @Query(value = "INSERT INTO item (id, name) VALUES (:id, :name)", batch = true)
        void addAll(List<Item> items) throws SQLException;
    }

    @Table("item")
    public static class Item {
        @Id
        private Long id;
        private String name;

        public Item() {
        }

        Item(final Long id, final String name) {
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
}
