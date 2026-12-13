package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.NonUpdateDao;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DaoImplRequiresNewRoutingAndJoinHelperRulesTest extends TestBase {

    static final JdbcDataSource FIRST = new JdbcDataSource();
    static final JdbcDataSource SECOND = new JdbcDataSource();
    /** While set, each dataSource() call of RoutingDao is counted and every call after the first routes to SECOND. */
    static final AtomicBoolean ROUTING = new AtomicBoolean();
    static final AtomicInteger DATA_SOURCE_CALLS = new AtomicInteger();

    private Connection firstKeeper;
    private Connection secondKeeper;

    @BeforeAll
    void createDatabases() throws SQLException {
        FIRST.setURL("jdbc:h2:mem:requires_new_first_" + UUID.randomUUID());
        SECOND.setURL("jdbc:h2:mem:requires_new_second_" + UUID.randomUUID());
        firstKeeper = FIRST.getConnection();
        secondKeeper = SECOND.getConnection();
    }

    @AfterAll
    void closeDatabases() throws SQLException {
        firstKeeper.close();
        secondKeeper.close();
    }

    @AfterEach
    void stopRouting() {
        ROUTING.set(false);
    }

    // REQUIRES_NEW suspended the caller's transaction of one dataSource() result and began the new transaction on a second
    // call's result: with a routing dataSource() the method ran in a transaction of another data source than the one
    // suspended. dataSource() is now read once per call.
    @Test
    void requiresNewSuspendsAndBeginsOnTheSameDataSource() throws SQLException {
        final RoutingDao dao = JdbcUtil.createDao(RoutingDao.class, FIRST);
        final SqlTransaction outer = JdbcUtil.beginTransaction(FIRST);

        try {
            DATA_SOURCE_CALLS.set(0);
            ROUTING.set(true);

            final Object[] seen = dao
                    .requiresNew(() -> new Object[] { DATA_SOURCE_CALLS.get(), JdbcUtil.isInTransaction(FIRST), JdbcUtil.isInTransaction(SECOND) });

            ROUTING.set(false);

            assertEquals(1, seen[0], "dataSource() read once");
            assertTrue((Boolean) seen[1], "the new transaction is begun on the data source whose transaction was suspended");
            assertFalse((Boolean) seen[2], "no transaction on the data source of a second dataSource() call");
            assertTrue(JdbcUtil.isInTransaction(FIRST), "the suspended transaction is resumed");
            assertFalse(JdbcUtil.isInTransaction(SECOND));
        } finally {
            ROUTING.set(false);
            outer.rollbackIfNotCommitted();
        }

        assertFalse(JdbcUtil.isInTransaction(FIRST));
        assertFalse(JdbcUtil.isInTransaction(SECOND));
    }

    @ParameterizedTest
    @ValueSource(strings = { "insert", "insertColumns", "insertSql", "batch", "batchColumns", "batchSql", "custom", "customBatch", "customUpdate", "save",
            "saveColumns", "saveSql", "delete", "deleteIds" })
    void writesUseOneSourceForRollbackAndStatements(final String mode) throws SQLException {
        for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE IF NOT EXISTS rn_row (id BIGINT PRIMARY KEY)");
            JdbcUtil.executeUpdate(keeper, "DELETE FROM rn_row");
        }

        final RoutingInsertDao dao = JdbcUtil.createDao(RoutingInsertDao.class, FIRST);
        final Row first = new Row();
        final Row second = new Row();
        first.setId(1L);
        second.setId(2L);
        final String sql = "INSERT INTO rn_row (id) VALUES (:id)";
        DATA_SOURCE_CALLS.set(0);
        ROUTING.set(true);

        try (SqlTransaction ignored = JdbcUtil.beginTransaction(FIRST)) {
            switch (mode) {
                case "insert" -> dao.insert(first);
                case "insertColumns" -> dao.insert(first, List.of("id"));
                case "insertSql" -> dao.insert(sql, first);
                case "batch" -> dao.batchInsert(List.of(first, second), 1);
                case "batchColumns" -> dao.batchInsert(List.of(first, second), List.of("id"), 1);
                case "batchSql" -> dao.batchInsert(sql, List.of(first, second), 1);
                case "save" -> dao.batchSave(List.of(first, second), 1);
                case "saveColumns" -> dao.batchSave(List.of(first, second), List.of("id"), 1);
                case "saveSql" -> dao.batchSave(sql, List.of(first, second), 1);
                case "delete" -> dao.batchDelete(List.of(first, second), 1);
                case "deleteIds" -> dao.batchDeleteByIds(List.of(1L, 2L), 1);
                case "custom" -> dao.addRow(first);
                case "customBatch" -> dao.addRows(List.of(first, second));
                case "customUpdate" -> dao.updateRows(List.of(first, second));
                default -> throw new AssertionError(mode);
            }
        }

        assertEquals(1, DATA_SOURCE_CALLS.get());
        assertEquals(0, JdbcUtil.prepareQuery(firstKeeper, "SELECT COUNT(*) FROM rn_row").queryForInt().get());
        assertEquals(0, JdbcUtil.prepareQuery(secondKeeper, "SELECT COUNT(*) FROM rn_row").queryForInt().get());
    }

    interface RoutedJoinDao extends Dao<DaoImplJoinRoutingTest.Parent, RoutedJoinDao>, JoinEntityHelper<DaoImplJoinRoutingTest.Parent, RoutedJoinDao> {
        @Override
        default DataSource dataSource() {
            return !ROUTING.get() || DATA_SOURCE_CALLS.incrementAndGet() == 1 ? FIRST : SECOND;
        }
    }

    @Test
    void joinDeleteUsesOneSourceForLookupAndEveryChunk() throws SQLException {
        final int count = JdbcUtil.DEFAULT_BATCH_SIZE + 1;
        for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE orphan (parent_id BIGINT)");
            JdbcUtil.executeUpdate(keeper, "INSERT INTO orphan VALUES (1), (" + count + ")");
        }
        final RoutedJoinDao dao = JdbcUtil.createDao(RoutedJoinDao.class, FIRST);
        final var parents = java.util.stream.IntStream.rangeClosed(1, count).mapToObj(id -> {
            final var row = new DaoImplJoinRoutingTest.Parent();
            row.setId(id);
            return row;
        }).toList();
        DATA_SOURCE_CALLS.set(0);
        ROUTING.set(true);
        try (SqlTransaction ignored = JdbcUtil.beginTransaction(FIRST)) {
            assertEquals(2, dao.deleteJoinEntities(parents, "orphans"));
        }
        assertEquals(1, DATA_SOURCE_CALLS.get());
        for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
            assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT COUNT(*) FROM orphan").queryForInt().get());
        }
    }

    interface RoutedScoreDao extends CrudDao<DaoBatchCountOverflowTest.Score, Long, RoutedScoreDao> {
        @Override
        default DataSource dataSource() {
            return !ROUTING.get() || DATA_SOURCE_CALLS.incrementAndGet() == 1 ? FIRST : SECOND;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "update", "updateColumns", "mixedSave" })
    void routedBatchKeepsBothPreparedStatementsOnTheTransaction(final String mode) throws SQLException {
        for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE IF NOT EXISTS batch_overflow (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INT)");
            JdbcUtil.executeUpdate(keeper, "DELETE FROM batch_overflow");
            JdbcUtil.executeUpdate(keeper, "INSERT INTO batch_overflow VALUES (10, 1), (20, 1)");
        }
        final RoutedScoreDao dao = JdbcUtil.createDao(RoutedScoreDao.class, FIRST);
        final var first = new DaoBatchCountOverflowTest.Score();
        final var second = new DaoBatchCountOverflowTest.Score();
        first.setScore(2);
        second.setScore(3);
        final boolean mixed = mode.equals("mixedSave");
        first.setId(mixed ? null : 10L);
        second.setId(mixed ? 30L : 20L);
        DATA_SOURCE_CALLS.set(0);
        ROUTING.set(true);
        try (SqlTransaction ignored = JdbcUtil.beginTransaction(FIRST)) {
            switch (mode) {
                case "update" -> assertEquals(2, dao.batchUpdate(List.of(first, second), 1));
                case "updateColumns" -> assertEquals(2, dao.batchUpdate(List.of(first, second), List.of("score"), 1));
                case "mixedSave" -> dao.batchSave(List.of(first, second), 1);
                default -> throw new AssertionError(mode);
            }
        }
        assertEquals(1, DATA_SOURCE_CALLS.get());
        for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
            assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT SUM(score) FROM batch_overflow").queryForInt().get());
        }
    }

    // A delete-capable join helper (JoinEntityHelper) on a DaoBase interface that is not a read/write Dao is rejected.
    @Test
    void deleteCapableJoinHelperRequiresReadWriteDao() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DeleteHelperOnNonUpdateDao.class, FIRST));

        assertTrue(e.getMessage().contains(DeleteHelperOnNonUpdateDao.class.getSimpleName()), e.getMessage());
        assertTrue(e.getMessage().contains("must also extend a corresponding read/write Dao interface"), e.getMessage());
    }

    // A CRUD join helper on a Dao that is not a CRUD DAO is rejected with the same message.
    @Test
    void crudJoinHelperRequiresCrudDao() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(CrudHelperOnPlainDao.class, FIRST));

        assertTrue(e.getMessage().contains(CrudHelperOnPlainDao.class.getSimpleName()), e.getMessage());
        assertTrue(e.getMessage().contains("must also extend a corresponding read/write Dao interface"), e.getMessage());
    }

    // A join helper without any DaoBase interface gets the join-helper message, other non-DaoBase interfaces the general one.
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    void joinHelperWithoutDaoBaseIsRejectedWithItsOwnMessage() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) HelperOnly.class, FIRST));

        assertTrue(e.getMessage().contains(HelperOnly.class.getSimpleName()), e.getMessage());
        assertTrue(e.getMessage().contains("extending JoinEntityHelper/CrudJoinEntityHelper must also extend a corresponding read Dao interface"),
                e.getMessage());

        e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) NotADao.class, FIRST));

        assertTrue(e.getMessage().contains("'daoInterface' must extend DaoBase"), e.getMessage());
    }

    @Table("rn_row")
    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public interface RoutingInsertDao extends CrudDao<Row, Long, RoutingInsertDao> {
        @Query("INSERT INTO rn_row (id) VALUES (:id)")
        Long addRow(Row row) throws SQLException;

        @Query(value = "INSERT INTO rn_row (id) VALUES (:id)", batch = true)
        List<Long> addRows(List<Row> rows) throws SQLException;

        @Query(value = "UPDATE rn_row SET id = id WHERE id = :id", batch = true)
        int updateRows(List<Row> rows) throws SQLException;

        @Override
        default DataSource dataSource() {
            return !ROUTING.get() || DATA_SOURCE_CALLS.incrementAndGet() == 1 ? FIRST : SECOND;
        }
    }

    public interface RoutingDao extends Dao<Row, RoutingDao> {
        @Override
        default DataSource dataSource() {
            if (!ROUTING.get()) {
                return FIRST;
            }

            return DATA_SOURCE_CALLS.incrementAndGet() == 1 ? FIRST : SECOND;
        }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        default Object[] requiresNew(final Supplier<Object[]> work) {
            return work.get();
        }
    }

    @Table("rn_parent")
    public static class Parent {
        @Id
        private long id;
        @JoinedBy("id=parentId")
        private List<Child> children;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<Child> getChildren() {
            return children;
        }

        public void setChildren(final List<Child> children) {
            this.children = children;
        }
    }

    @Table("rn_child")
    public static class Child {
        @Id
        private long id;
        private long parentId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getParentId() {
            return parentId;
        }

        public void setParentId(final long parentId) {
            this.parentId = parentId;
        }
    }

    public interface ParentDao extends Dao<Parent, ParentDao> {
    }

    public interface ParentCrudDao extends CrudDao<Parent, Long, ParentCrudDao> {
    }

    public interface DeleteHelperOnNonUpdateDao extends NonUpdateDao<Parent, DeleteHelperOnNonUpdateDao>, JoinEntityHelper<Parent, ParentDao> {
    }

    public interface CrudHelperOnPlainDao extends Dao<Parent, CrudHelperOnPlainDao>, CrudJoinEntityHelper<Parent, Long, ParentCrudDao> {
    }

    public interface HelperOnly extends JoinEntityHelper<Parent, ParentDao> {
    }

    public interface NotADao {
    }
}
