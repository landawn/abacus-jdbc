package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Tuple.Tuple3;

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

    public interface MutatingDao extends CrudDao<Item, Long, MutatingDao> {
        @Override
        default List<Item> batchUpsert(final Collection<? extends Item> items, final Collection<String> names, final int batchSize) throws SQLException {
            final List<Item> result = CrudDao.super.batchUpsert(items, names, batchSize);
            items.clear(); // A forwarding overload can edit its local input after a successful write.
            if (names.contains("name")) {
                names.clear(); // Only the explicitly supplied match columns belong to this overload.
            }
            return result;
        }
    }

    @Handler(qualifier = "CLEAR_BATCH", filter = "batchUpsert")
    public interface InterceptedDao extends CrudDao<Item, Long, InterceptedDao> {
        Jdbc.Handler<InterceptedDao> CLEAR_BATCH = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (args.length == 3) {
                ((Collection<?>) args[0]).clear();
                ((Collection<?>) args[1]).clear();
            }
        });
    }

    @Test
    void cachedUpsertOverloadsShareOneSnapshotUnlessAnOverrideNeedsMutableRows() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:upsert_snapshot_" + UUID.randomUUID());
        final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
        final Object[] seen = new Object[4];
        Mockito.doAnswer(invocation -> {
            final Tuple3<java.lang.reflect.Method, ?, ?> signature = invocation.getArgument(4);
            if ("batchUpsert".equals(signature._1.getName())) {
                final Object[] args = invocation.getArgument(3);
                seen[args.length] = args[0];
            }
            return null;
        }).when(cache).update(Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement();
             var scope = JdbcUtil.openDaoCacheScope(cache)) {
            statement.execute("CREATE TABLE upsert_cache_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            final Item item = new Item();
            item.id = 7;
            item.name = "inserted";
            final List<Item> rows = new ArrayList<>(List.of(item));
            assertEquals(rows, JdbcUtil.createDao(ItemDao.class, source).batchUpsert(rows));
            assertSame(rows, seen[1]);
            assertEquals(rows, seen[2]);
            assertNotSame(rows, seen[2]);
            assertSame(seen[2], seen[3], "Copies at each delegating overload multiply memory use for large batches");

            item.name = "updated";
            final MutatingDao custom = JdbcUtil.createDao(MutatingDao.class, source);
            final List<Item> result = custom.batchUpsert(rows);
            assertEquals(List.of(item), rows);
            assertEquals("updated", result.getFirst().name);
            final List<String> matchByName = new ArrayList<>(List.of("name"));
            custom.batchUpsert(rows, matchByName);
            assertEquals(List.of("name"), matchByName);
            assertEquals(List.of(item), rows);

            JdbcUtil.createDao(InterceptedDao.class, source).batchUpsert(rows, matchByName);
            assertEquals(List.of(), seen[3], "The inner handler could edit its local list");
            assertEquals(List.of("name"), matchByName);
            assertEquals(List.of(item), rows);
            try (ResultSet stored = statement.executeQuery("SELECT name FROM upsert_cache_item WHERE id = 7")) {
                assertTrue(stored.next());
                assertEquals("updated", stored.getString(1));
            }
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
