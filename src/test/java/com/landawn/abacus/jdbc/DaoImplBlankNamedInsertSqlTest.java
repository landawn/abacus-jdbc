package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.NonUpdateDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;

/**
 * A whitespace-only {@code namedInsertSql} is rejected with {@code IllegalArgumentException} by every built-in method
 * taking one, on every kind of DAO and also for an empty collection: on a non-update DAO, {@code insert},
 * {@code batchInsert} and {@code batchSave} failed its SQL-kind check instead, with a misleading
 * {@code UnsupportedOperationException}.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class DaoImplBlankNamedInsertSqlTest extends TestBase {

    @Table("bn_item")
    public static class BnItem {
        @Id
        private long id;
        private String name;

        public BnItem() {
        }

        BnItem(final long id, final String name) {
            this.id = id;
            this.name = name;
        }

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface BnNonUpdateDao extends NonUpdateDao<BnItem, BnNonUpdateDao> {
    }

    public interface BnUncheckedNonUpdateDao extends UncheckedNonUpdateDao<BnItem, BnUncheckedNonUpdateDao> {
    }

    public interface BnNonUpdateCrudDao extends NonUpdateCrudDao<BnItem, Long, BnNonUpdateCrudDao> {
    }

    public interface BnUncheckedNonUpdateCrudDao extends UncheckedNonUpdateCrudDao<BnItem, Long, BnUncheckedNonUpdateCrudDao> {
    }

    public interface BnCrudDao extends CrudDao<BnItem, Long, BnCrudDao> {
    }

    public interface BnUncheckedCrudDao extends UncheckedCrudDao<BnItem, Long, BnUncheckedCrudDao> {
    }

    private static final String INSERT_SQL = "INSERT INTO bn_item (id, name) VALUES (:id, :name)";
    private static final String UPDATE_SQL = "UPDATE bn_item SET name = :name WHERE id = :id";
    private static final String[] BLANKS = { " ", " \t\r\n " };

    private DataSource ds;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:dao_impl_blank_named_insert_sql;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE bn_item (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        }
    }

    @AfterAll
    public void closeDb() {
        ((com.zaxxer.hikari.HikariDataSource) ds).close();
    }

    @BeforeEach
    public void cleanTable() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE bn_item");
        }
    }

    private long count() throws SQLException {
        return JdbcUtil.prepareQuery(ds, "SELECT COUNT(*) FROM bn_item").queryForLong().orElseThrow();
    }

    @Test
    public void testNonUpdateDaoSaveRejectsBlankNamedInsertSql() throws SQLException {
        final BnNonUpdateDao dao = JdbcUtil.createDao(BnNonUpdateDao.class, ds);
        final BnUncheckedNonUpdateDao uncheckedDao = JdbcUtil.createDao(BnUncheckedNonUpdateDao.class, ds);
        final List<BnItem> items = List.of(new BnItem(1, "a"));

        for (final String blank : BLANKS) {
            assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items, 10));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, null, 10));

            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.save(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, items));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, List.of(), 10));
        }

        for (final String missing : new String[] { null, "" }) {
            assertThrows(IllegalArgumentException.class, () -> dao.save(missing, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(missing, items));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(missing, List.of()));
        }

        // The SQL-kind gate still answers for SQL that is not blank, also for an empty collection.
        assertThrows(UnsupportedOperationException.class, () -> dao.save(UPDATE_SQL, new BnItem(1, "a")));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(UPDATE_SQL, items));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchSave(UPDATE_SQL, List.of()));
        assertEquals(0, count());

        dao.save(INSERT_SQL, new BnItem(1, "a"));
        dao.batchSave(INSERT_SQL, List.of(new BnItem(2, "b"), new BnItem(3, "c")));
        dao.batchSave(INSERT_SQL, List.of());
        uncheckedDao.batchSave("  " + INSERT_SQL + "  ", List.of(new BnItem(4, "d")));
        assertEquals(4, count());
    }

    @Test
    public void testNonUpdateCrudDaoInsertRejectsBlankNamedInsertSql() throws SQLException {
        final BnNonUpdateCrudDao dao = JdbcUtil.createDao(BnNonUpdateCrudDao.class, ds);
        final BnUncheckedNonUpdateCrudDao uncheckedDao = JdbcUtil.createDao(BnUncheckedNonUpdateCrudDao.class, ds);
        final List<BnItem> items = List.of(new BnItem(1, "a"));

        for (final String blank : BLANKS) {
            assertThrows(IllegalArgumentException.class, () -> dao.insert(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items, 10));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, List.of()));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, null, 10));
            assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));

            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.insert(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, items));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, List.of(), 10));
        }

        for (final String missing : new String[] { null, "" }) {
            assertThrows(IllegalArgumentException.class, () -> dao.insert(missing, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(missing, List.of()));
        }

        // A blank SQL is reported before a null entity, as an empty one is.
        assertThrows(IllegalArgumentException.class, () -> dao.insert(" ", null));

        assertThrows(UnsupportedOperationException.class, () -> dao.insert(UPDATE_SQL, new BnItem(1, "a")));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(UPDATE_SQL, items));
        assertThrows(UnsupportedOperationException.class, () -> dao.batchInsert(UPDATE_SQL, List.of()));
        assertEquals(0, count());

        assertEquals(1L, dao.insert(INSERT_SQL, new BnItem(1, "a")));
        assertEquals(List.of(2L, 3L), dao.batchInsert(INSERT_SQL, List.of(new BnItem(2, "b"), new BnItem(3, "c"))));
        assertEquals(List.of(), dao.batchInsert(INSERT_SQL, List.of()));
        assertEquals(List.of(4L), uncheckedDao.batchInsert("  " + INSERT_SQL + "  ", List.of(new BnItem(4, "d"))));
        assertEquals(4, count());
    }

    @Test
    public void testOrdinaryDaoRejectsBlankNamedInsertSql() throws SQLException {
        final BnCrudDao dao = JdbcUtil.createDao(BnCrudDao.class, ds);
        final BnUncheckedCrudDao uncheckedDao = JdbcUtil.createDao(BnUncheckedCrudDao.class, ds);
        final List<BnItem> items = List.of(new BnItem(1, "a"));

        for (final String blank : BLANKS) {
            assertThrows(IllegalArgumentException.class, () -> dao.insert(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, items));
            assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(blank, List.of()));
            assertThrows(IllegalArgumentException.class, () -> dao.save(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, items));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(blank, List.of()));

            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.insert(blank, new BnItem(1, "a")));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchInsert(blank, List.of()));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchSave(blank, List.of()));
        }

        assertEquals(0, count());

        assertEquals(1L, dao.insert(INSERT_SQL, new BnItem(1, "a")));
        dao.batchSave(INSERT_SQL, List.of(new BnItem(2, "b")));
        assertEquals(List.of(), uncheckedDao.batchInsert(INSERT_SQL, List.of()));
        assertEquals(2, count());
    }
}
