package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

@Tag("2025")
@Tag("integration")
class DaoUpsertCacheTest {
    @Table(name = "upsert_cache_item")
    public static final class Item {
        @Id
        public long id;
        public String name;
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    public interface ForwardingDao extends CrudDao<Item, Long, ForwardingDao> {
        @Override
        default Item upsert(final Item item, final Condition cond) throws SQLException {
            return CrudDao.super.upsert(item, cond);
        }

        @Override
        default List<Item> batchUpsert(final Collection<? extends Item> items, final Collection<String> names, final int batchSize) throws SQLException {
            return CrudDao.super.batchUpsert(items, names, batchSize);
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    void upsertChecksTheDatabaseEvenWhenTheScopeCachedThePreviousRow(final boolean batch, final boolean forwarding) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:upsert_cache_" + UUID.randomUUID());

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement();
             var scope = JdbcUtil.openDaoCacheScope()) {
            statement.execute("CREATE TABLE upsert_cache_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            statement.execute("INSERT INTO upsert_cache_item VALUES (1, 'original')");
            final CrudDao<Item, Long, ?> dao = forwarding ? JdbcUtil.createDao(ForwardingDao.class, source) : JdbcUtil.createDao(ItemDao.class, source);
            // Warm precisely the lookup the built-in operation uses, including the ID's JDBC type.
            final Condition condition = batch ? Filters.in("id", List.of(DaoUtil.TypedParameter.of(1L, ParserUtil.getBeanInfo(Item.class).getPropInfo("id"))))
                    : Filters.eq("id", 1L);
            assertEquals("original", read(dao, condition, batch));
            assertEquals(1, statement.executeUpdate("DELETE FROM upsert_cache_item"));
            assertEquals("original", read(dao, condition, batch), "An external delete leaves the scoped cache intact");

            final Item item = new Item();
            item.id = 1;
            item.name = "replacement";
            if (batch) {
                dao.batchUpsert(List.of(item));
            } else {
                dao.upsert(item, condition);
            }

            try (ResultSet rows = statement.executeQuery("SELECT name FROM upsert_cache_item WHERE id = 1")) {
                assertTrue(rows.next(), "The missing row must be inserted");
                assertEquals("replacement", rows.getString(1));
            }
            assertEquals("replacement", read(dao, condition, batch), "The upsert invalidates the old cache entry");
            statement.executeUpdate("DELETE FROM upsert_cache_item");
            assertEquals("replacement", read(dao, condition, batch), "Ordinary reads use the cache again");
        }
    }

    private static String read(final CrudDao<Item, Long, ?> dao, final Condition condition, final boolean batch) throws SQLException {
        return batch ? dao.list(condition).getFirst().name : dao.findOnlyOne(condition).get().name;
    }
}
