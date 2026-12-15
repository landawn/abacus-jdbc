package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Throwables;

@Tag("2025")
@Tag("integration")
class CrudDataSourceRoutingTest {
    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

    public interface RoutedDao extends CrudDao<Item, Long, RoutedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedUncheckedDao extends UncheckedCrudDao<Item, Long, RoutedUncheckedDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedTextDao extends CrudDao<TextItem, String, RoutedTextDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    public interface RoutedUncheckedTextDao extends UncheckedCrudDao<TextItem, String, RoutedUncheckedTextDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    @Table(name = "route_text_item")
    public static class TextItem {
        @Id
        public String id;
        public String label;

        public TextItem() {
        }

        TextItem(final String id, final String label) {
            this.id = id;
            this.label = label;
        }
    }

    @Table(name = "route_item")
    public static class Item {
        @Id
        private Long id;
        private String label;

        public Item() {
        }

        Item(final long id, final String label) {
            this.id = id;
            this.label = label;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Test
    void batchGetReadsEveryChunkFromOneDatabase() throws SQLException {
        checkRoute(false, (dao, source) -> assertEquals(List.of("first", "second"), dao.batchGet(List.of(1L, 2L), 1).stream().map(Item::getLabel).toList()),
                "first");
    }

    @Test
    void countReadsEveryChunkFromOneDatabase() throws SQLException {
        checkRoute(true, (dao, source) -> assertEquals(2, dao.count(List.of(1L, 2L), 1)), "first");
    }

    @Test
    void batchRefreshReadsEveryChunkFromOneDatabase() throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Item> items = List.of(new Item(1L, "old"), new Item(2L, "old"));
            assertEquals(2, dao.batchRefresh(items, 1));
            assertEquals("second", items.getLast().getLabel());
        }, "first");
    }

    // Two text IDs fit in one batch, so only the alias checks can need more queries. Both spellings select the
    // same row on a case-insensitive column, and each one is then confirmed by its own query. Those follow-up
    // queries must read the database of the first query, not the one the route selects next.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void batchRefreshConfirmsTextAliasesInOneBatchOnTheSameDatabase(final boolean unchecked) throws SQLException {
        final JdbcDataSource first = new JdbcDataSource();
        final JdbcDataSource other = new JdbcDataSource();
        first.setURL("jdbc:h2:mem:route_text_first_" + System.nanoTime());
        other.setURL("jdbc:h2:mem:route_text_other_" + System.nanoTime());

        try (Connection a = first.getConnection();
             Connection b = other.getConnection()) {
            for (final Connection conn : List.of(a, b)) {
                JdbcUtil.executeUpdate(conn, "CREATE TABLE route_text_item (id VARCHAR_IGNORECASE(10) PRIMARY KEY, label VARCHAR(32))");
            }
            JdbcUtil.executeUpdate(a, "INSERT INTO route_text_item VALUES ('abc', 'first')");
            JdbcUtil.executeUpdate(b, "INSERT INTO route_text_item VALUES ('abc', 'other')");

            ROUTE.set(() -> first);
            final CrudDao<TextItem, String, ?> dao = unchecked ? JdbcUtil.createDao(RoutedUncheckedTextDao.class, first)
                    : JdbcUtil.createDao(RoutedTextDao.class, first);

            ROUTE.set(() -> {
                ROUTE.set(() -> other);
                return first;
            });
            final List<TextItem> items = List.of(new TextItem("abc", "old"), new TextItem("ABC", "old"));
            assertEquals(2, dao.batchRefresh(items));
            assertEquals(List.of("first", "first"), items.stream().map(item -> item.label).toList());

            assertNull(DaoUtil.pinnedDataSource(dao));
            assertSame(other, dao.dataSource());
        } finally {
            ROUTE.remove();
        }
    }

    @Test
    void upsertWritesToTheDatabaseSelectedForTheTransactionCheck() throws SQLException {
        checkRoute(false, (dao, source) -> dao.upsert(new Item(1L, "changed")), "changed");
    }

    @Test
    void batchUpsertUsesTheSameDatabaseForTheTransactionLookupsAndWrites() throws SQLException {
        checkRoute(true, (dao, source) -> dao.batchUpsert(List.of(new Item(1L, "changed"), new Item(2L, "changed")), 1), "changed");
    }

    @Test
    void uncheckedUpsertParticipatesInTheExistingTransactionAndRollsBackWithIt() throws SQLException {
        checkRoute(true, (dao, source) -> {
            try (var transaction = JdbcUtil.beginTransaction(source)) {
                dao.upsert(new Item(1L, "pending"));
                try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 1")) {
                    assertEquals("pending", query.queryForString().get());
                }
                transaction.rollbackIfNotCommitted();
            }
        }, "first");
    }

    @Test
    void failedRouteResolutionAllowsARetryOnTheSameThread() throws SQLException {
        checkRoute(false, (dao, source) -> {
            final Supplier<DataSource> retry = ROUTE.get();
            final IllegalStateException failure = new IllegalStateException("route unavailable");
            ROUTE.set(() -> {
                ROUTE.set(retry);
                throw failure;
            });

            assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.count(List.of(1L, 2L), 1)));
            assertNull(DaoUtil.pinnedDataSource(dao));
            assertEquals(2, dao.count(List.of(1L, 2L), 1));
        }, "first");
    }

    @Test
    void failedLookupRestoresTheRoute() throws SQLException {
        checkRoute(false, (dao, source) -> assertThrows(DuplicateResultException.class, () -> dao.upsert(new Item(1L, "changed"), Filters.alwaysTrue())),
                "first");
    }

    private static void checkRoute(final boolean unchecked, final Throwables.BiConsumer<CrudDao<Item, Long, ?>, DataSource, SQLException> operation,
            final String expectedFirstLabel) throws SQLException {
        final JdbcDataSource first = new JdbcDataSource();
        final JdbcDataSource other = new JdbcDataSource();
        first.setURL("jdbc:h2:mem:route_first_" + System.nanoTime());
        other.setURL("jdbc:h2:mem:route_other_" + System.nanoTime());

        try (Connection a = first.getConnection();
             Connection b = other.getConnection()) {
            for (final Connection conn : List.of(a, b)) {
                JdbcUtil.executeUpdate(conn, "CREATE TABLE route_item (id BIGINT PRIMARY KEY, label VARCHAR(32))");
            }
            JdbcUtil.executeUpdate(a, "INSERT INTO route_item VALUES (1, 'first'), (2, 'second')");
            JdbcUtil.executeUpdate(b, "INSERT INTO route_item VALUES (1, 'other')");

            ROUTE.set(() -> first);
            final CrudDao<Item, Long, ?> dao = unchecked ? JdbcUtil.createDao(RoutedUncheckedDao.class, first) : JdbcUtil.createDao(RoutedDao.class, first);

            // The first route resolution chooses A. The next independent operation should see B.
            ROUTE.set(() -> {
                ROUTE.set(() -> other);
                return first;
            });
            operation.accept(dao, first);
            assertNull(DaoUtil.pinnedDataSource(dao));
            assertSame(other, dao.dataSource());
            assertEquals("other", dao.getOrNull(1L).getLabel());
            ROUTE.set(() -> first);
            assertEquals(expectedFirstLabel, dao.getOrNull(1L).getLabel());
        } finally {
            ROUTE.remove();
        }
    }
}
