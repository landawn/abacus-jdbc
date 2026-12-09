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

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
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
