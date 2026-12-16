package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Throwables;

@Tag("2025")
@Tag("integration")
class CrudDataSourceRoutingTest {
    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Runnable> ON_TARGET_LOOKUP = new ThreadLocal<>();

    public interface RetargetableDao extends CrudDao<Item, Long, RetargetableDao> {
        @Override
        default Class<Item> targetEntityClass() {
            final Runnable callback = ON_TARGET_LOOKUP.get();
            if (callback != null) {
                callback.run();
            }
            return Item.class;
        }
    }

    public interface RoutedDao extends CrudDao<Item, Long, RoutedDao> {
        @Query(value = "INSERT INTO route_item (id, label) VALUES (:id, :label)", batch = true)
        void writeItems(List<Item> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (:id, :label)", batch = true)
        void writeSet(Set<Item> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, ?)", batch = true, batchSize = 1)
        void writeValues(List<Object[]> rows) throws SQLException;

        @Transactional
        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, ?)", batch = true, batchSize = 1)
        void writeValuesInTransaction(List<Object[]> rows) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (3, {p})", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
        void writeName(@SqlFragment("p") Object parameter, List<String> names) throws SQLException;

        @Query(value = "INSERT INTO route_item (id, label) VALUES (?, {label})", batch = true)
        void writeWithLabel(@SqlFragmentList("label") List<String> label, List<Long> ids) throws SQLException;

        @Query(value = "UPDATE route_item SET {assignments} WHERE id = ?", batch = true)
        int writeLabel(@SqlFragmentList("assignments") String[] assignments, List<Long> ids) throws SQLException;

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

    @ParameterizedTest
    @ValueSource(strings = { "single", "batch", "batchSized", "uncheckedSingle", "uncheckedBatch" })
    void cacheScopeRoutingCannotChangeTheUpsertMatchColumn(final String mode) throws SQLException {
        checkRoute(mode.startsWith("unchecked"), (dao, source) -> {
            final List<String> names = new ArrayList<>(List.of("id"));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                names.set(0, "label");
                return route.get();
            });

            // The label already belongs to row 2. Changing the lookup column would leave row 1 untouched.
            final Item input = new Item(1L, "second");
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                final Item result = switch (mode) {
                    case "single", "uncheckedSingle" -> dao.upsert(input, names);
                    case "batch" -> dao.batchUpsert(List.of(input), names).getFirst();
                    default -> dao.batchUpsert(List.of(input), names, 1).getFirst();
                };
                assertEquals(List.of("label"), names);
                assertEquals(1L, result.getId());
            }
        }, "second");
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

    @ParameterizedTest
    @ValueSource(strings = { "default", "columns", "sql" })
    void emptyBatchInsertSnapshotsDoNotResolveADataSource(final String mode) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Item> rows = new ArrayList<>(List.of(new Item(3L, "filtered"))) {
                @Override
                public Object[] toArray() {
                    // Simulate the final row leaving a live view during capture.
                    clear();
                    return super.toArray();
                }
            };
            final List<Long> keys = switch (mode) {
                case "default" -> dao.batchInsert(rows, 1);
                case "columns" -> dao.batchInsert(rows, List.of("id", "label"), 1);
                case "sql" -> dao.batchInsert("INSERT INTO route_item (id, label) VALUES (:id, :label)", rows, 1);
                default -> throw new AssertionError(mode);
            };
            assertEquals(List.of(), keys);
            assertSame(source, dao.dataSource(), "The first route should still be available");
        }, "first");
    }

    @Test
    void renderingASingleParameterDoesNotReplaceTheBatchRows() throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<String> names = new ArrayList<>(List.of("requested"));
            final Object parameter = new Object() {
                @Override
                public String toString() {
                    names.set(0, "replacement");
                    return ":name";
                }
            };

            ((RoutedDao) dao).writeName(parameter, names);
            assertEquals(List.of("replacement"), names);
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 3")) {
                assertEquals(List.of("requested"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void routingCannotChangeBatchRowsOrSqlFragmentLists(final boolean cached, final boolean update) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Long> ids = new ArrayList<>(List.of(update ? 2L : 3L));
            final List<String> label = new ArrayList<>(List.of("'requested'"));
            final String[] assignments = { "label = 'requested'" };
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                ids.set(0, update ? 1L : 4L);
                label.set(0, "'replacement'");
                assignments[0] = "label = 'replacement'";
                return route.get();
            });
            try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                if (update) {
                    assertEquals(1, ((RoutedDao) dao).writeLabel(assignments, ids));
                } else {
                    ((RoutedDao) dao).writeWithLabel(label, ids);
                }
            }

            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                assertEquals(update ? List.of("first", "requested") : List.of("first", "second", "requested"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void routedInsertKeepsRequestedPropertiesInACacheScope(final boolean unchecked, final boolean save) throws SQLException {
        checkRoute(unchecked, (dao, source) -> {
            final List<String> names = new ArrayList<>(List.of("id", "label"));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                names.remove("label");
                return route.get();
            });

            final Item item = new Item(3L, "requested");
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                if (save) {
                    dao.save(item, names);
                } else {
                    assertEquals(3L, dao.insert(item, names));
                }
            }

            assertEquals(List.of("id"), names);
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 3")) {
                assertEquals(List.of("requested"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @CsvSource({ "list,false", "list,true", "update,false", "update,true", "map,false", "map,true", "mapById,true" })
    void dialectDetectionAndCacheRoutingKeepTheRequestedColumns(final String operation, final boolean cached) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final Supplier<DataSource> route = ROUTE.get();
            final List<String> selection = new ArrayList<>(List.of("label"));
            final Map<String, Object> updates = new LinkedHashMap<>(Map.of("label", "requested"));
            ROUTE.set(() -> {
                selection.set(0, "list".equals(operation) ? "id" : "label = 'replacement'");
                updates.put("label", "replacement");
                return route.get();
            });

            // Resolving H2's line comment syntax can call dataSource() before the SQL is built.
            final var condition = Filters.expr("id = 2 // note");
            try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                switch (operation) {
                    case "list" -> {
                        final Item row = dao.list(selection, condition).getFirst();
                        assertEquals("second", row.getLabel());
                        assertNull(row.getId());
                    }
                    case "update" -> assertEquals(1, dao.update(new Item(2L, "requested"), selection, condition));
                    case "map" -> assertEquals(1, dao.update(updates, condition));
                    case "mapById" -> assertEquals(1, dao.update(updates, 2L));
                    default -> throw new AssertionError(operation);
                }
            }
            assertEquals("replacement", updates.get("label"));
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id = 2")) {
                assertEquals(List.of("list".equals(operation) ? "second" : "requested"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(strings = { "prepareQuery", "prepareNamedQuery", "forEach", "paginate" })
    void dialectDetectionKeepsTheProjectionOutsideTheCacheWrapper(final String operation) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final Supplier<DataSource> route = ROUTE.get();
            final List<String> selection = new ArrayList<>(List.of("label"));
            ROUTE.set(() -> {
                selection.set(0, "id");
                return route.get();
            });

            // All four paths can resolve H2's comment syntax before building their SELECT.
            final var condition = Filters.expr("id = 2 // note\n ORDER BY id");
            final List<String> values = new ArrayList<>();
            switch (operation) {
                case "prepareQuery", "prepareNamedQuery" -> {
                    try (var query = operation.equals("prepareQuery") ? dao.prepareQuery(selection, condition) : dao.prepareNamedQuery(selection, condition)) {
                        values.addAll(query.list(String.class));
                    }
                }
                case "forEach" -> dao.forEach(selection, condition, row -> values.add(row.getString(1)));
                case "paginate" -> {
                    final Jdbc.ResultExtractor<String> text = row -> row.next() ? row.getString(1) : null;
                    try (var pages = dao.paginate(selection, condition, 2, (q, previous) -> {
                    }, text)) {
                        values.add(pages.first().get());
                    }
                }
                default -> throw new AssertionError(operation);
            }
            assertEquals(List.of("id"), selection);
            assertEquals(List.of("second"), values);
        }, "first");
    }

    @Test
    void routingAnUpdateMapDoesNotCollapseEqualKeysOrDropNullValues() throws SQLException {
        checkRoute(false, (dao, source) -> {
            final Map<String, Object> duplicate = new IdentityHashMap<>();
            duplicate.put(new String("label"), "one");
            duplicate.put(new String("label"), "two");
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                assertThrows(IllegalArgumentException.class, () -> dao.update(duplicate, 2L));

                final Map<String, Object> updates = new LinkedHashMap<>();
                updates.put("label", null);
                assertEquals(1, dao.update(updates, 2L));
            }
            try (var query = JdbcUtil.prepareQuery(source, "SELECT id FROM route_item WHERE label IS NULL")) {
                assertEquals(List.of(2L), query.list(Long.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void invalidatingAnEmptyInputViewDuringRoutingCannotEvictRowsOrFailTheWrite(final boolean inTransaction) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Long> backing = new ArrayList<>();
            final List<Long> ids = backing.subList(0, 0);
            final Supplier<DataSource> route = ROUTE.get();
            final Map<String, Object> entries = new LinkedHashMap<>();
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries))) {
                ROUTE.set(() -> source);
                assertEquals("second", dao.getOrNull(2L).getLabel());
                assertEquals(1, entries.size());
                final Object cached = entries.values().iterator().next();
                ROUTE.set(() -> {
                    backing.add(2L); // The original view can no longer be read safely.
                    return route.get();
                });
                try (var transaction = inTransaction ? JdbcUtil.beginTransaction(source) : null) {
                    assertEquals(0, dao.batchDeleteByIds(ids, 1));
                    if (transaction != null) {
                        transaction.commit();
                    }
                }

                assertEquals(1, entries.size(), "An empty batch must not evict the cached row");
                assertSame(cached, entries.values().iterator().next());
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void clearingTheCallersBatchCannotSkipCacheInvalidation(final boolean unchecked) throws SQLException {
        checkRoute(unchecked, (dao, source) -> {
            final Supplier<DataSource> route = ROUTE.get();
            final List<Long> ids = new ArrayList<>(List.of(2L));
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                ROUTE.set(() -> source);
                assertEquals("second", dao.getOrNull(2L).getLabel());
                ROUTE.set(() -> {
                    ids.clear();
                    return route.get();
                });
                assertEquals(1, dao.batchDeleteByIds(ids, 1));
                assertEquals(List.of(), ids);

                final Supplier<DataSource> next = ROUTE.get();
                ROUTE.set(() -> source);
                assertNull(dao.getOrNull(2L), "The cached row must be evicted when the captured batch executed");
                ROUTE.set(next);
            }
        }, "first");
    }

    @ParameterizedTest
    @CsvSource({ "save,false", "save,true", "update,false", "update,true", "delete,false", "delete,true", "deleteIds,false", "deleteIds,true" })
    void routingCannotChangeTheValidatedBatchWrite(final String mode, final boolean cached) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Item> rows = new ArrayList<>(List.of(new Item(mode.equals("save") ? 3L : 2L, "requested")));
            final List<Long> ids = new ArrayList<>(List.of(2L));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                rows.set(0, new Item(mode.equals("save") ? 4L : 1L, "replacement"));
                ids.set(0, 1L);
                return route.get();
            });

            try (JdbcUtil.DaoCacheScope scope = cached ? JdbcUtil.openDaoCacheScope() : null) {
                switch (mode) {
                    case "save" -> dao.batchSave(rows, 1);
                    case "update" -> dao.batchUpdate(rows, 1);
                    case "delete" -> dao.batchDelete(rows, 1);
                    case "deleteIds" -> dao.batchDeleteByIds(ids, 1);
                    default -> throw new AssertionError(mode);
                }
            }

            assertEquals("replacement", rows.getFirst().getLabel());
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                final List<String> expected = switch (mode) {
                    case "save" -> List.of("first", "second", "requested");
                    case "update" -> List.of("first", "requested");
                    default -> List.of("first");
                };
                assertEquals(expected, query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(strings = { "upsert", "upsertById", "uncheckedUpsert", "insert", "uncheckedInsert", "annotatedInsert" })
    void cacheScopeRoutingCannotSubstituteBatchRows(final String mode) throws SQLException {
        final boolean insert = mode.equals("insert") || mode.endsWith("Insert");
        checkRoute(mode.startsWith("unchecked"), (dao, source) -> {
            final List<Item> rows = new ArrayList<>(List.of(new Item(insert ? 3L : 1L, "requested")));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                rows.set(0, new Item(insert ? 4L : 2L, "replacement"));
                return route.get();
            });

            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                switch (mode) {
                    case "upsertById" -> dao.batchUpsert(rows);
                    case "upsert", "uncheckedUpsert" -> dao.batchUpsert(rows, List.of("id"), 1);
                    case "annotatedInsert" -> ((RoutedDao) dao).writeItems(rows);
                    default -> dao.batchInsert(rows);
                }
            }

            assertEquals("replacement", rows.getFirst().getLabel());
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                assertEquals(insert ? List.of("first", "second", "requested") : List.of("requested", "second"), query.list(String.class));
            }
        }, insert ? "first" : "requested");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void customCacheReceivesTheDeclaredArgumentWhileTheInsertUsesTheCapturedRows(final boolean afterCommit) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final Set<Item> rows = new LinkedHashSet<>(List.of(new Item(3L, "requested")));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                rows.clear();
                rows.add(new Item(4L, "replacement"));
                return route.get();
            });

            final Jdbc.DaoCache cache = Mockito.mock(Jdbc.DaoCache.class);
            final List<Object> seen = new ArrayList<>();
            Mockito.doAnswer(invocation -> {
                final Object[] arguments = invocation.getArgument(3);
                seen.add(arguments[0]);
                return null;
            }).when(cache).update(Mockito.anyString(), Mockito.isNull(), Mockito.same(dao), Mockito.any(), Mockito.any());

            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(cache);
                 var transaction = afterCommit ? JdbcUtil.beginTransaction(source) : null) {
                ((RoutedDao) dao).writeSet(rows);
                if (afterCommit) {
                    assertEquals(0, seen.size());
                    transaction.commit();
                }
            }

            assertEquals(1, seen.size());
            assertSame(rows, seen.getFirst(), "A cache callback may cast its argument to the DAO method's declared Set type");
            assertEquals("replacement", rows.iterator().next().getLabel());
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id > 2 ORDER BY id")) {
                assertEquals(List.of("requested"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void routingCannotReplaceALaterChunkOfArrayRows(final boolean transactional) throws SQLException {
        checkRoute(false, (dao, source) -> {
            final List<Object[]> rows = new ArrayList<>(List.of(new Object[] { 3L, "third" }, new Object[] { 4L, "fourth" }));
            final Supplier<DataSource> route = ROUTE.get();
            ROUTE.set(() -> {
                rows.set(1, new Object[] { 5L, "replacement" });
                return route.get();
            });

            // Without a cache scope, routing happens in the transaction wrapper or in the INSERT itself.
            if (transactional) {
                ((RoutedDao) dao).writeValuesInTransaction(rows);
            } else {
                ((RoutedDao) dao).writeValues(rows);
            }

            assertEquals("replacement", rows.getLast()[1]);
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item WHERE id > 2 ORDER BY id")) {
                assertEquals(List.of("third", "fourth"), query.list(String.class));
            }
        }, "first");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void idBasedUpsertCapturesRowsBeforeAskingTheDaoForItsEntityType(final boolean explicitSize) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:target_lookup_" + System.nanoTime());
        try (Connection connection = source.getConnection()) {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE route_item (id BIGINT PRIMARY KEY, label VARCHAR(32))");
            JdbcUtil.executeUpdate(connection, "INSERT INTO route_item VALUES (1, 'first'), (2, 'second')");
            final RetargetableDao dao = JdbcUtil.createDao(RetargetableDao.class, source);
            final List<Item> rows = new ArrayList<>(List.of(new Item(1L, "requested")));
            ON_TARGET_LOOKUP.set(() -> rows.set(0, new Item(2L, "replacement")));
            try {
                if (explicitSize) {
                    dao.batchUpsert(rows, 1);
                } else {
                    dao.batchUpsert(rows);
                }
            } finally {
                ON_TARGET_LOOKUP.remove();
            }
            assertEquals("replacement", rows.getFirst().getLabel());
            try (var query = JdbcUtil.prepareQuery(source, "SELECT label FROM route_item ORDER BY id")) {
                assertEquals(List.of("requested", "second"), query.list(String.class));
            }
        }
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
