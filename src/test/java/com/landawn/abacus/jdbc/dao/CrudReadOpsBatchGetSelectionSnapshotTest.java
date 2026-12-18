package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import java.sql.Connection;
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
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * {@code CrudReadOps.batchGet} reads the caller's {@code selectPropNames} once: the overridable {@code dataSource()} that pins a
 * multi-batch read runs after the ID-based de-duplication was decided on, and a callback that changed the caller's collection
 * made the batches select other columns. With an ID-less projection every row read as the same null ID, and the rows of every
 * batch after the first one were dropped.
 */
public class CrudReadOpsBatchGetSelectionSnapshotTest extends TestBase {

    interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    public static final class Item {
        @Id
        private Long id;
        private String name;

        public Item() {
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

    @Test
    public void testBatchGet_CallbackChangingSelectionDuringRead_AllBatchesUseTheOriginalSelection() throws SQLException {
        final ItemDao dao = Mockito.mock(ItemDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(Item.class).when(dao).targetEntityClass();

        // The default (empty) selection includes the ID, so rows read in different batches are de-duplicated by ID.
        final List<String> selection = new ArrayList<>();
        final List<List<String>> selectedPerBatch = new ArrayList<>();

        // A routing callback that changes the caller's selection while the read is pinned to its data source.
        Mockito.doAnswer(invocation -> {
            selection.add("name");
            return null;
        }).when(dao).dataSource();

        // Simulates the projection: the ID is populated only when the selection reads it.
        Mockito.doAnswer(invocation -> {
            final Collection<String> names = invocation.getArgument(0);
            final Condition cond = invocation.getArgument(1);
            selectedPerBatch.add(new ArrayList<>(names));
            final boolean readsId = names.isEmpty() || names.contains("id");
            final List<Item> rows = new ArrayList<>();

            for (final Object param : cond.parameters()) {
                final Object value = param instanceof final DaoUtil.TypedParameter typed ? typed.value() : param;
                final Item item = new Item();
                item.setId(readsId ? (Long) value : null);
                item.setName("item-" + value);
                rows.add(item);
            }

            return rows;
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));

        final List<Item> result = dao.batchGet(List.of(1L, 2L, 3L, 4L), selection, 2);

        assertEquals(List.of("item-1", "item-2", "item-3", "item-4"), result.stream().map(Item::getName).toList());
        assertEquals(List.of(List.of(), List.of()), selectedPerBatch);
    }

    // An override of list(...) may edit the selection it is given. One that drops an id property leaves the id of every row it
    // reads at its initial value, so the rows of different batches all look like the same row: they must be kept.

    @Table(name = "bgs_boxed")
    public static final class BoxedRow {
        @Id
        public Long id = -1L;
        public String name;
    }

    @Table(name = "bgs_prim")
    public static final class PrimitiveRow {
        @Id
        public long id;
        public String name;
    }

    @Table(name = "bgs_pair")
    public static final class PairRow {
        @Id
        public Long orderId;
        @Id
        public int line;
        public String name;
    }

    @Table(name = "bgs_code")
    public static final class CodeRow {
        @Id
        public String code;
        @Id
        public int line;
        public String name;
    }

    public interface CodeDao extends CrudDao<CodeRow, EntityId, CodeDao> {
    }

    public static final class ReplaceSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition) {
                args[0] = List.of("name");
            }
        }
    }

    @Handler(impl = ReplaceSelection.class, filter = "list")
    public interface HandledDao extends CrudDao<BoxedRow, Long, HandledDao> {
    }

    public static final class ReentrantReplaceSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        private static final ThreadLocal<Boolean> REENTERING = ThreadLocal.withInitial(() -> Boolean.FALSE);

        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof final Condition condition) {
                if (!Boolean.TRUE.equals(REENTERING.get())) {
                    REENTERING.set(Boolean.TRUE);
                    try {
                        ((ReadOps<?, ?>) proxy).list(List.of("id", "name"), condition);
                    } catch (final SQLException e) {
                        throw new UncheckedSQLException(e);
                    } finally {
                        REENTERING.set(Boolean.FALSE);
                    }
                }
                args[0] = List.of("name");
            }
        }
    }

    @Handler(impl = ReentrantReplaceSelection.class, filter = "list")
    public interface ReentrantHandledDao extends CrudDao<BoxedRow, Long, ReentrantHandledDao> {
    }

    public static final class RestoreInAfterInvoke implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition && args[0] instanceof final Collection<?> selection) {
                selection.remove("id");
            }
        }

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if (args.length == 2 && args[1] instanceof Condition && args[0] instanceof final Collection<?> selection) {
                @SuppressWarnings("unchecked")
                final Collection<String> strings = (Collection<String>) selection;
                if (!strings.contains("id")) {
                    strings.add("id");
                }
            }
        }
    }

    @Handler(impl = RestoreInAfterInvoke.class, filter = "list")
    public interface AfterRestoreHandledDao extends CrudDao<BoxedRow, Long, AfterRestoreHandledDao> {
    }

    public interface DerivedProjectionDao extends CrudDao<BoxedRow, Long, DerivedProjectionDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return prepareQuery(List.of("name"), cond).list(BoxedRow.class);
        }
    }

    public interface RestoredProjectionDao extends CrudDao<BoxedRow, Long, RestoredProjectionDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            final boolean removed = selectPropNames.remove("id");
            try {
                return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
            } finally {
                if (removed) {
                    selectPropNames.add("id");
                }
            }
        }
    }

    @Tag("integration")
    @Test
    public void testBatchGet_ReentrantListCallDoesNotConsumeTheOuterProjectionObservation() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final ReentrantHandledDao dao = JdbcUtil.createDao(ReentrantHandledDao.class, ds);
            assertEquals(List.of("row-1", "row-2"),
                    dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @Test
    public void testBatchGet_HandlerRestoringTheProjectionAfterTheCallCannotCauseFalseIdMatches() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final AfterRestoreHandledDao dao = JdbcUtil.createDao(AfterRestoreHandledDao.class, ds);
            assertEquals(List.of("row-1", "row-2"),
                    dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "derived,false", "derived,true", "restored,false", "restored,true" })
    public void testBatchGet_ProjectionDerivedOrRestoredByAnOverrideKeepsEveryRow(final String kind, final boolean cache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
            final CrudDao<BoxedRow, Long, ?> dao = "derived".equals(kind) ? JdbcUtil.createDao(DerivedProjectionDao.class, ds)
                    : JdbcUtil.createDao(RestoredProjectionDao.class, ds);
            assertEquals(List.of("row-1", "row-2", "row-3"),
                    dao.batchGet(List.of(1L, 2L, 3L), new ArrayList<>(List.of("id", "name")), 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void replacingTheListArgumentCannotCauseFalseIdMatches(final boolean cache, final boolean implicitSelection) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
            final HandledDao dao = JdbcUtil.createDao(HandledDao.class, ds);
            final List<String> selection = implicitSelection ? null : List.of("id", "name");
            assertEquals(List.of("row-1", "row-2"), dao.batchGet(List.of(1L, 2L), selection, 1).stream().map(row -> row.name).toList());
            // With a cache scope the first two list calls can now hit the cache.
            assertEquals(List.of("row-1", "row-2", "row-3"), dao.batchGet(List.of(1L, 2L, 3L), selection, 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    public interface BoxedDao extends CrudDao<BoxedRow, Long, BoxedDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("id");
            return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
        }
    }

    public interface UncheckedBoxedDao extends UncheckedCrudDao<BoxedRow, Long, UncheckedBoxedDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> selectPropNames, final Condition cond) {
            selectPropNames.remove("id");
            try {
                return prepareQuery(selectPropNames, cond).list(BoxedRow.class);
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        }
    }

    public interface PrimitiveDao extends CrudDao<PrimitiveRow, Long, PrimitiveDao> {
        @Override
        default List<PrimitiveRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("id");
            return prepareQuery(selectPropNames, cond).list(PrimitiveRow.class);
        }
    }

    // Drops the boxed part of the composite id: that part reads as null.
    public interface PairWithoutOrderDao extends CrudDao<PairRow, EntityId, PairWithoutOrderDao> {
        @Override
        default List<PairRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("orderId");
            return prepareQuery(selectPropNames, cond).list(PairRow.class);
        }
    }

    // Drops the primitive part of the composite id: that part reads as 0.
    public interface PairWithoutLineDao extends CrudDao<PairRow, EntityId, PairWithoutLineDao> {
        @Override
        default List<PairRow> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("line");
            return prepareQuery(selectPropNames, cond).list(PairRow.class);
        }
    }

    private static JdbcDataSource database(final Connection[] keeper) throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_get_selection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        keeper[0] = ds.getConnection();

        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_boxed (id BIGINT PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("CREATE TABLE bgs_prim (id BIGINT PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("CREATE TABLE bgs_code (code VARCHAR_IGNORECASE(20), line INT, name VARCHAR(20), PRIMARY KEY (code, line))");
            stmt.execute("INSERT INTO bgs_code VALUES ('abc', 0, 'row-0')");
            stmt.execute("CREATE TABLE bgs_pair (order_id BIGINT, line INT, name VARCHAR(20), PRIMARY KEY (order_id, line))");

            for (int i = 1; i <= 5; i++) {
                stmt.execute("INSERT INTO bgs_boxed VALUES (" + i + ", 'row-" + i + "')");
                stmt.execute("INSERT INTO bgs_prim VALUES (" + i + ", 'row-" + i + "')");
                // Rows sharing one part of the composite id: dropping the other part leaves them all with the same id.
                stmt.execute("INSERT INTO bgs_pair VALUES (7, " + i + ", 'row-" + i + "')");
                stmt.execute("INSERT INTO bgs_pair VALUES (" + i + ", 7, 'row-" + i + "')");
            }
        }

        return ds;
    }

    private static void close(final Connection keeper) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SHUTDOWN");
        } finally {
            keeper.close();
        }
    }

    @Tag("integration")
    @Test
    public void testBatchGet_zeroComponentOfSelectedCompositeKeyDoesNotDisableDeduplication() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);

        try {
            final CodeDao dao = JdbcUtil.createDao(CodeDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @Test
    public void testBatchGet_repeatedProjectionsWithInitializedIdsInCacheScope() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            final BoxedDao dao = JdbcUtil.createDao(BoxedDao.class, ds);
            final List<String> selection = List.of("id", "name");
            assertEquals(4, dao.batchGet(List.of(1L, 2L, 3L, 4L), selection, 2).size());
            assertEquals(5, dao.batchGet(List.of(1L, 2L, 3L, 4L, 5L), selection, 2).size());
        } finally {
            close(keeper[0]);
        }
    }

    private static final List<String> ALL_NAMES = List.of("row-1", "row-2", "row-3", "row-4", "row-5");

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "boxed,false", "boxed,true", "unchecked,false", "unchecked,true", "primitive,false", "primitive,true" })
    public void testBatchGet_ListOverrideDroppingTheId_RowsOfEveryBatchAreKept(final String kind, final boolean cacheScope) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final List<Long> ids = List.of(1L, 2L, 3L, 4L, 5L);
            final List<String> names = switch (kind) {
                case "boxed" -> JdbcUtil.createDao(BoxedDao.class, ds)
                        .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                        .stream()
                        .map(row -> row.name)
                        .sorted()
                        .toList();
                case "unchecked" -> JdbcUtil.createDao(UncheckedBoxedDao.class, ds)
                        .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                        .stream()
                        .map(row -> row.name)
                        .sorted()
                        .toList();
                default -> JdbcUtil.createDao(PrimitiveDao.class, ds)
                        .batchGet(ids, new ArrayList<>(List.of("id", "name")), 2)
                        .stream()
                        .map(row -> row.name)
                        .sorted()
                        .toList();
            };

            assertEquals(ALL_NAMES, names);
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "orderId,false", "orderId,true", "line,false", "line,true" })
    public void testBatchGet_ListOverrideDroppingACompositeIdPart_RowsOfEveryBatchAreKept(final String dropped, final boolean cacheScope) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);

        try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final List<EntityId> ids = new ArrayList<>();
            for (int i = 1; i <= 5; i++) {
                // The kept part is the same for all ids.
                ids.add("orderId".equals(dropped) ? EntityId.of("orderId", (long) i, "line", 7) : EntityId.of("orderId", 7L, "line", i));
            }

            final CrudDao<PairRow, EntityId, ?> dao = "orderId".equals(dropped) ? JdbcUtil.createDao(PairWithoutOrderDao.class, ds)
                    : JdbcUtil.createDao(PairWithoutLineDao.class, ds);

            final List<String> names = dao.batchGet(ids, new ArrayList<>(List.of("orderId", "line", "name")), 2)
                    .stream()
                    .map(row -> row.name)
                    .sorted()
                    .toList();

            assertEquals(ALL_NAMES, names);
        } finally {
            close(keeper[0]);
        }
    }
}
