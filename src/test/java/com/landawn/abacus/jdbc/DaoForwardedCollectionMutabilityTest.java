package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

/**
 * A library overload such as {@code batchInsert(Collection)} forwards its collection to another proxy call. An application
 * override of that call, or a handler that runs for it, may edit its own input, whether or not a cache scope made the proxy
 * capture the arguments first. Before, only {@code batchUpsert} received a mutable copy; the other overloads received the
 * unmodifiable capture, and editing it threw {@link UnsupportedOperationException} inside a cache scope only.
 */
@Tag("2025")
@Tag("integration")
class DaoForwardedCollectionMutabilityTest {
    private static final long PROTECTED_ID = 1L;

    @Table(name = "fwd_item")
    public static final class Item {
        @Id
        public long id;
        public String name;

        static Item of(final long id, final String name) {
            final Item item = new Item();
            item.id = id;
            item.name = name;
            return item;
        }
    }

    public interface FilteringDao extends CrudDao<Item, Long, FilteringDao> {
        // Drops the unnamed rows from its own input before inserting the rest.
        @Override
        default List<Long> batchInsert(final Collection<? extends Item> items, final int batchSize) throws SQLException {
            items.removeIf(item -> item.name == null);
            return batchInsert(items, List.of("id", "name"), batchSize);
        }

        // Never deletes the protected row.
        @Override
        default int batchDeleteByIds(final Collection<? extends Long> ids, final int batchSize) throws SQLException {
            ids.removeIf(id -> id == PROTECTED_ID);
            int deleted = 0;
            for (final Long id : ids) {
                deleted += deleteById(id);
            }
            return deleted;
        }

        // Never reads the name, which get(id, selectPropNames) forwards to this method.
        @Override
        default Item getOrNull(final Long id, final Collection<String> selectPropNames) throws SQLException {
            selectPropNames.remove("name");
            return findFirst(selectPropNames, Filters.eq("id", id)).orElseNull();
        }
    }

    @Handler(qualifier = "DROP_UNNAMED", filter = "batchInsert")
    public interface HandledDao extends CrudDao<Item, Long, HandledDao> {
        // Runs for the nested batchInsert(Collection, int) call too, which receives the forwarded rows.
        @SuppressWarnings("unchecked")
        Jdbc.Handler<HandledDao> DROP_UNNAMED = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            if (args.length == 2) {
                ((Collection<Item>) args[0]).removeIf(item -> item.name == null);
            }
        });
    }

    private JdbcDataSource dataSource;
    private Connection keeper;

    @BeforeEach
    void createTable() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:forwarded_collection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keeper = dataSource.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE fwd_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
        }
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        } finally {
            keeper.close();
        }
    }

    private List<Long> storedIds() throws SQLException {
        final List<Long> ids = new ArrayList<>();
        try (Statement statement = keeper.createStatement();
             var rows = statement.executeQuery("SELECT id FROM fwd_item ORDER BY id")) {
            while (rows.next()) {
                ids.add(rows.getLong(1));
            }
        }
        return ids;
    }

    private static List<Item> rowsWithOneUnnamed() {
        return new ArrayList<>(List.of(Item.of(1, "first"), Item.of(2, null), Item.of(3, "third")));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOverrideOfTheInnerOverloadMayEditTheForwardedRows(final boolean cacheScope) throws SQLException {
        final FilteringDao dao = JdbcUtil.createDao(FilteringDao.class, dataSource);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            assertEquals(List.of(1L, 3L), dao.batchInsert(rowsWithOneUnnamed()));
            assertEquals(List.of(1L, 3L), storedIds());

            assertEquals(1, dao.batchDeleteByIds(new ArrayList<>(List.of(1L, 3L))));
            assertEquals(List.of(1L), storedIds());

            final Item item = dao.get(1L, new ArrayList<>(List.of("id", "name"))).orElseNull();
            assertEquals(1L, item.id);
            assertNull(item.name);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aHandlerOfTheNestedCallMayEditTheForwardedRows(final boolean cacheScope) throws SQLException {
        final HandledDao dao = JdbcUtil.createDao(HandledDao.class, dataSource);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            assertEquals(List.of(1L, 3L), dao.batchInsert(rowsWithOneUnnamed()));
        }
        assertEquals(List.of(1L, 3L), storedIds());
    }
}
