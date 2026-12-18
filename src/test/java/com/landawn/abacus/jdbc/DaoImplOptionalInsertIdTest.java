package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.util.u;

/**
 * A custom {@code @Query} INSERT of the DAO entity into its own table returns the entity's id when the driver returns
 * no generated key, whether the method declares {@code ID} or {@code Optional<ID>}. An {@code Optional<ID>} stays empty
 * when the statement affected no row: the entity's id was not inserted.
 */
class DaoImplOptionalInsertIdTest extends DaoImplAnnotatedQueryTestSupport {

    @BeforeEach
    void setUpInsert() throws SQLException {
        when(connection.prepareStatement(anyString(), any(String[].class))).thenReturn(statement);
        when(connection.prepareStatement(anyString(), eq(Statement.RETURN_GENERATED_KEYS))).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
    }

    @Test
    void optionalIdReturn_noGeneratedKeyReturnsTheEntitysExplicitId() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet noKeys = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(noKeys);

        final Item item = new Item(18L, "existing");

        assertEquals(u.Optional.of(18L), dao.addItem(item));
        assertEquals(18L, item.getId());
    }

    @Test
    void optionalIdReturn_matchesThePlainIdReturn() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet first = noKeys();
        final ResultSet second = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(first, second);

        assertEquals(18L, dao.addItemReturningId(new Item(18L, "plain")));
        assertEquals(u.Optional.of(18L), dao.addItem(new Item(18L, "optional")));
    }

    @Test
    void optionalIdReturn_unsetIdWithoutGeneratedKeyStaysEmpty() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet noKeys = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(noKeys);

        assertEquals(u.Optional.empty(), dao.addItem(new Item(null, "unset")));
    }

    @Test
    void optionalIdReturn_noAffectedRowStaysEmptyDespiteAnExplicitId() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet noKeys = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(noKeys);
        when(statement.executeUpdate()).thenReturn(0);

        final Item item = new Item(18L, "skipped");

        assertEquals(u.Optional.empty(), dao.addItemIfSelected(item));
        assertEquals(18L, item.getId());
    }

    @Test
    void optionalIdReturn_noAffectedRowStaysEmptyOnTheUncheckedDao() throws SQLException {
        final UncheckedItemDao dao = create(UncheckedItemDao.class);
        final ResultSet noKeys = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(noKeys);
        when(statement.executeUpdate()).thenReturn(0);

        assertEquals(u.Optional.empty(), dao.addItemIfSelected(new Item(18L, "skipped")));
    }

    @Test
    void optionalIdReturn_severalAffectedRowsStillFallBackToTheEntitysId() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet noKeys = noKeys();
        when(statement.getGeneratedKeys()).thenReturn(noKeys);
        when(statement.executeUpdate()).thenReturn(2);

        assertEquals(u.Optional.of(18L), dao.addItemIfSelected(new Item(18L, "copied")));
    }

    @Test
    void optionalIdReturn_zeroUpdateCountWithAGeneratedKeyRowStaysEmpty() throws SQLException {
        final ItemDao dao = create(ItemDao.class);
        final ResultSet keys = noKeys();
        when(keys.next()).thenReturn(true);
        when(keys.getLong(1)).thenReturn(18L);
        when(statement.getGeneratedKeys()).thenReturn(keys);
        when(statement.executeUpdate()).thenReturn(0);

        assertEquals(u.Optional.empty(), dao.addItemIfSelected(new Item(18L, "skipped")));
    }

    /** The reviewer's scenario on a real driver: INSERT ... SELECT ... WHERE 1 = 0 inserts nothing. */
    @Tag("integration")
    @Test
    void optionalIdReturn_insertSelectOfNoRowIsEmptyOnH2() throws SQLException {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:optional_insert_id_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = h2.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE item (id BIGINT PRIMARY KEY, name VARCHAR(32))");

            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, h2);

            assertEquals(u.Optional.empty(), dao.addItemIfSelected(new Item(18L, "none")));
            assertEquals(0, dao.count(com.landawn.abacus.query.Filters.alwaysTrue()));
            assertEquals(u.Optional.of(19L), dao.addItemSelectingAll(new Item(19L, "one")));
            assertEquals(1, dao.count(com.landawn.abacus.query.Filters.alwaysTrue()));
        }
    }

    private ResultSet noKeys() throws SQLException {
        final ResultSet keys = mock(ResultSet.class);
        when(keys.getMetaData()).thenReturn(columns);
        when(keys.next()).thenReturn(false);
        return keys;
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
        @Query("INSERT INTO item (id, name) VALUES (:id, :name)")
        u.Optional<Long> addItem(Item item) throws SQLException;

        @Query("INSERT INTO item (id, name) VALUES (:id, :name)")
        Long addItemReturningId(Item item) throws SQLException;

        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 0")
        u.Optional<Long> addItemIfSelected(Item item) throws SQLException;

        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 1")
        u.Optional<Long> addItemSelectingAll(Item item) throws SQLException;
    }

    public interface UncheckedItemDao extends UncheckedCrudDao<Item, Long, UncheckedItemDao> {
        @Query("INSERT INTO item (id, name) SELECT :id, :name FROM DUAL WHERE 1 = 0")
        u.Optional<Long> addItemIfSelected(Item item);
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
