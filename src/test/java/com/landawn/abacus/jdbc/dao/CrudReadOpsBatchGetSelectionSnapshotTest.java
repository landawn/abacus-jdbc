package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Month;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.BatchProjection;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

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

    public interface ForwardingCodeDao extends CrudDao<CodeRow, EntityId, ForwardingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(CodeRow.class);
        }
    }

    public interface UncheckedForwardingCodeDao extends UncheckedCrudDao<CodeRow, EntityId, UncheckedForwardingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) {
            try {
                return List.copyOf(prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("code").to(CodeRow.class)));
            } catch (final SQLException e) {
                throw new UncheckedSQLException(e);
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void forwardingOverridesDeduplicateCompleteIdsAcrossBatches(final boolean cache, final boolean unchecked) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
            final CrudDao<CodeRow, EntityId, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedForwardingCodeDao.class, ds)
                    : JdbcUtil.createDao(ForwardingCodeDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            final List<String> all = List.of("code", "line", "name");
            // The comparison uses the ID actually read, including a zero-valued component. An omitted line is also zero.
            assertEquals(1, dao.batchGet(ids, all, 2).size());
            assertEquals(1, dao.batchGet(ids, all, 1).size());
            assertEquals(1, dao.batchGet(ids, 1).size());
            assertEquals(2, dao.batchGet(ids, List.of("code", "name"), 1).size());
            final List<EntityId> extended = new ArrayList<>(ids);
            extended.add(EntityId.of("code", "absent", "line", 0));
            assertEquals(List.of("row-0"), dao.batchGet(extended, all, 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @CacheResult(enabled = true, filter = { "list", "batchGet" })
    public interface DelegatingCodeDao extends ReadOnlyCrudDao<CodeRow, EntityId, DelegatingCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return list(cond);
        }
    }

    public interface NestedCodeDao extends CrudDao<CodeRow, EntityId, NestedCodeDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            if (names != null) {
                return prepareQuery(names, cond).list(CodeRow.class);
            }
            // The outer query's aliases both resolve to this one row via an independently batched lookup.
            return batchGet(List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "missing", "line", 0)), List.of("code", "line", "name"), 1);
        }
    }

    @Tag("integration")
    @Test
    void nestedBatchGetSharesOnlyTheMappedRowsItReturnsWithTheOuterRead() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            final NestedCodeDao dao = JdbcUtil.createDao(NestedCodeDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertFalse(BatchProjection.isReading(dao));
        } finally {
            close(keeper[0]);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aNestedListCacheHitCannotHideTheMappedIdsFromAnotherBatchGet(final boolean localCache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null;
             Statement stmt = keeper[0].createStatement()) {
            final DelegatingCodeDao dao = JdbcUtil.createDao(DelegatingCodeDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            // A single batch can populate both list caches. Multi-batch reads must observe the actual rows.
            assertEquals(1, dao.batchGet(ids.subList(0, 1), 1).size());
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            stmt.executeUpdate("UPDATE bgs_code SET name = 'changed'");
            // Direct SQL does not invalidate the completed batchGet. A new lookup must read through to SQL.
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            final List<EntityId> extended = new ArrayList<>(ids);
            extended.add(EntityId.of("code", "absent", "line", 0));
            assertEquals(List.of("changed"), dao.batchGet(extended, 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @CacheResult(enabled = true, filter = "list")
    public interface CachedDelegate extends ReadOnlyCrudDao<CodeRow, EntityId, CachedDelegate> {
    }

    public interface OtherProxyDao extends CrudDao<CodeRow, EntityId, OtherProxyDao> {
        ThreadLocal<CachedDelegate> DELEGATE = new ThreadLocal<>();

        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return DELEGATE.get().list(names, cond);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anotherProxysWarmCacheCannotChangeTheResultOfBatchGet(final boolean localCache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
            final CachedDelegate delegate = JdbcUtil.createDao(CachedDelegate.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            OtherProxyDao.DELEGATE.set(delegate);
            final OtherProxyDao dao = JdbcUtil.createDao(OtherProxyDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            // Warm each delegate list entry without populating the outer DAO's completed batchGet cache.
            for (final EntityId id : ids) {
                assertEquals(1, delegate.batchGet(List.of(id), 1).size());
            }
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertEquals(1, dao.batchGet(ids.reversed(), 1).size());
            assertFalse(BatchProjection.isReading(dao));
        } finally {
            OtherProxyDao.DELEGATE.remove();
            close(keeper[0]);
        }
    }

    public interface CodeQueries<R> {
        @CacheResult(enabled = true)
        @Query("SELECT code, line, name FROM bgs_code WHERE {condition}")
        List<R> findCodes(@SqlFragment("condition") Condition cond) throws SQLException;
    }

    public interface OtherEntityDao extends ReadOnlyDao<BoxedRow, OtherEntityDao>, CodeQueries<CodeRow> {
    }

    public interface CrossEntityDao extends CrudDao<CodeRow, EntityId, CrossEntityDao> {
        ThreadLocal<OtherEntityDao> DELEGATE = new ThreadLocal<>();

        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return DELEGATE.get().findCodes(cond);
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void delegatedQueryUsesItsResolvedRowClassEvenWhenItsDaoTargetsAnotherTable(final boolean localCache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
            final OtherEntityDao delegate = JdbcUtil.createDao(OtherEntityDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            CrossEntityDao.DELEGATE.set(delegate);
            final CrossEntityDao dao = JdbcUtil.createDao(CrossEntityDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertEquals(1, dao.batchGet(ids, 1).size());
            // Warm the delegate outside capture. Reversal changes the outer key while reusing both delegate keys.
            for (final EntityId id : ids) {
                assertEquals(1, dao.batchGet(List.of(id), 1).size());
            }
            assertEquals(List.of("row-0"), dao.batchGet(ids.reversed(), 1).stream().map(row -> row.name).toList());
        } finally {
            CrossEntityDao.DELEGATE.remove();
            close(keeper[0]);
        }
    }

    public interface StreamIdDao extends CrudDao<CodeRow, EntityId, StreamIdDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final Jdbc.ColumnGetter<?> getter = names == null ? Jdbc.ColumnGetter.GET_CHARACTER_STREAM : Jdbc.ColumnGetter.GET_BINARY_STREAM;
            return prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().get("code", getter).to(CodeRow.class));
        }
    }

    @Tag("integration")
    @Test
    void oneShotIdColumnsAreConsumedOnceForBothTheKeyAndTheEntity() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final StreamIdDao dao = JdbcUtil.createDao(StreamIdDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            for (final int size : new int[] { 2, 1 }) {
                assertEquals(List.of("abc"), dao.batchGet(ids, size).stream().map(row -> row.code).toList());
                assertEquals(List.of("abc"), dao.batchGet(ids, List.of("code", "line", "name"), size).stream().map(row -> row.code).toList());
            }
        } finally {
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_lists")
    public static final class ListKeyRow {
        @Id
        public List<Integer> code;
        @Id
        public int line;
        public String name;
    }

    public interface ListKeyDao extends CrudDao<ListKeyRow, EntityId, ListKeyDao> {
        @Override
        default List<ListKeyRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<ListKeyRow> rows = prepareQuery(names, cond).list(ListKeyRow.class);
            rows.forEach(row -> row.code.clear());
            return rows;
        }
    }

    @Table(name = "bgs_lists")
    public record SingleListKeyRow(@Id List<Integer> code, String name) {
    }

    public interface SingleListKeyDao extends CrudDao<SingleListKeyRow, Object, SingleListKeyDao> {
        @Override
        default List<SingleListKeyRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<SingleListKeyRow> rows = prepareQuery(names, cond).list(SingleListKeyRow.class);
            rows.forEach(row -> row.code().clear());
            return rows;
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void clearingACollectionInAScalarOrCompositeIdCannotMergeDistinctRows(final boolean composite) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_lists (code VARCHAR(20), line INT, name VARCHAR(20), PRIMARY KEY (code, line))");
            stmt.execute("INSERT INTO bgs_lists VALUES ('[1]', 4, 'A'), ('[2]', 4, 'B')");
            if (composite) {
                final ListKeyDao dao = JdbcUtil.createDao(ListKeyDao.class, ds);
                final List<EntityId> ids = List.of(EntityId.of("code", List.of(1), "line", 4), EntityId.of("code", List.of(2), "line", 4));
                final List<ListKeyRow> rows = dao.batchGet(ids, 1);
                assertEquals(List.of("A", "B"), rows.stream().map(row -> row.name).toList());
                rows.forEach(row -> assertTrue(row.code.isEmpty()));
            } else {
                final SingleListKeyDao dao = JdbcUtil.createDao(SingleListKeyDao.class, ds);
                final List<SingleListKeyRow> rows = dao.batchGet(List.of(List.of(1), List.of(2)), 1);
                assertEquals(List.of("A", "B"), rows.stream().map(SingleListKeyRow::name).toList());
                rows.forEach(row -> assertTrue(row.code().isEmpty()));
            }
        } finally {
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_lobs")
    public record LobRow(@Id String code, Blob payload) {
        private static final ThreadLocal<List<Blob>> READ = ThreadLocal.withInitial(ArrayList::new);

        public LobRow {
            // Observe the original locator even when batchGet uses the unhandled, built-in list.
            READ.get().add(payload);
        }
    }

    public interface PlainLobDao extends CrudDao<LobRow, String, PlainLobDao> {
    }

    public interface LobDao extends CrudDao<LobRow, String, LobDao> {
        @Override
        default List<LobRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return names == null ? prepareQuery(names, cond).list(LobRow.class)
                    : prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("code").to(LobRow.class));
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "builtin", "override", "builder" })
    void discardedLocatorsAreFreedWhileTheReturnedBlobRemainsReadable(final String mode) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_lobs (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB)");
            stmt.execute("INSERT INTO bgs_lobs VALUES ('abc', X'010203')");
            final CrudDao<LobRow, String, ?> dao = mode.equals("builtin") ? JdbcUtil.createDao(PlainLobDao.class, ds) : JdbcUtil.createDao(LobDao.class, ds);
            final var transaction = JdbcUtil.beginTransaction(ds);
            try {
                final List<LobRow> rows = dao.batchGet(List.of("abc", "ABC"), mode.equals("builder") ? List.of("code", "payload") : null, 1);
                assertEquals(1, rows.size());
                assertEquals(2, LobRow.READ.get().size());
                assertEquals(3L, rows.getFirst().payload().length());
                assertThrows(SQLException.class, () -> LobRow.READ.get().getLast().length());
                rows.getFirst().payload().free();
            } finally {
                transaction.rollback();
            }
        } finally {
            LobRow.READ.remove();
            close(keeper[0]);
        }
    }

    private record Locators(Blob payload, Clob notes, Blob extra, Blob attachment) {
    }

    @Table(name = "bgs_wrapped")
    public record WrappedLobs(@Id String code, java.util.Optional<Blob> payload, u.Optional<Clob> notes, u.Nullable<Blob> extra, Holder<Blob> attachment) {
        private static final ThreadLocal<List<Locators>> READ = ThreadLocal.withInitial(ArrayList::new);

        public WrappedLobs {
            // Observe the default readers' locators before batchGet discards the duplicate.
            READ.get().add(new Locators(payload.orElseThrow(), notes.orElseNull(), extra.orElseNull(), attachment.value()));
        }
    }

    public interface WrappedLobDao extends CrudDao<WrappedLobs, String, WrappedLobDao> {
    }

    public interface BuilderLobDao extends CrudDao<WrappedLobs, String, BuilderLobDao> {
        @Override
        default List<WrappedLobs> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().to(WrappedLobs.class));
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "builtin", "selected", "builder" })
    void defaultTypeReadersReleaseOnlyDiscardedHolderLocators(final String mode) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_wrapped (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB, notes CLOB, extra BLOB, attachment BLOB)");
            stmt.execute("INSERT INTO bgs_wrapped VALUES ('abc', X'01', 'text', X'02', X'03')");
            final CrudDao<WrappedLobs, String, ?> dao = mode.equals("builder") ? JdbcUtil.createDao(BuilderLobDao.class, ds)
                    : JdbcUtil.createDao(WrappedLobDao.class, ds);
            final var transaction = JdbcUtil.beginTransaction(ds);
            try {
                final List<String> names = mode.equals("selected") ? List.of("code", "payload", "notes", "extra", "attachment") : null;
                final List<WrappedLobs> result = dao.batchGet(List.of("abc", "ABC"), names, 1);
                assertEquals(1, result.size());
                assertEquals(2, WrappedLobs.READ.get().size());
                final WrappedLobs kept = result.getFirst();
                final Locators dropped = WrappedLobs.READ.get().getLast();
                assertEquals(1L, kept.payload().orElseThrow().length());
                assertEquals("text", kept.notes().orElseNull().getSubString(1, 4));
                assertEquals(1L, kept.extra().orElseNull().length());
                assertEquals(1L, kept.attachment().value().length());
                assertThrows(SQLException.class, () -> dropped.payload().length());
                assertThrows(SQLException.class, () -> dropped.notes().length());
                assertThrows(SQLException.class, () -> dropped.extra().length());
                assertThrows(SQLException.class, () -> dropped.attachment().length());
                kept.payload().orElseThrow().free();
                kept.notes().orElseNull().free();
                kept.extra().orElseNull().free();
                kept.attachment().value().free();
            } finally {
                transaction.rollback();
            }
        } finally {
            WrappedLobs.READ.remove();
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_materialized")
    public record MaterializedRow(@Id String code, byte[] payload) {
    }

    public interface MaterializingDao extends CrudDao<MaterializedRow, String, MaterializingDao> {
        @Override
        default List<MaterializedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(
                    Jdbc.BiRowMapper.builder().get("code", Jdbc.ColumnGetter.GET_CLOB).get("payload", Jdbc.ColumnGetter.GET_BLOB).to(MaterializedRow.class));
        }
    }

    @Tag("integration")
    @Test
    void materializedLobIdsAndValuesSurviveCrossBatchMatching() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_materialized (code VARCHAR_IGNORECASE(20) PRIMARY KEY, payload BLOB)");
            stmt.execute("INSERT INTO bgs_materialized VALUES ('abc', X'010203'), ('def', X'04')");
            final MaterializingDao dao = JdbcUtil.createDao(MaterializingDao.class, ds);
            final List<MaterializedRow> rows = dao.batchGet(List.of("abc", "ABC", "def"), 1);
            assertEquals(List.of("abc", "def"), rows.stream().map(MaterializedRow::code).toList());
            assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getFirst().payload());
            assertArrayEquals(new byte[] { 4 }, rows.getLast().payload());
        } finally {
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_move")
    public static final class MovingRow {
        @Id
        public String code;
        public String name;
        public Blob sourceLob;
        public Object backup;
    }

    public static final class MoveLob implements Jdbc.Handler<DaoBase<?, ?>> {
        static final ThreadLocal<List<Blob>> READ = ThreadLocal.withInitial(ArrayList::new);

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            for (final Object item : (List<?>) result) {
                final MovingRow row = (MovingRow) item;
                READ.get().add(row.sourceLob);
                row.backup = row.sourceLob;
                row.sourceLob = null;
            }
        }
    }

    @Handler(impl = MoveLob.class, filter = "list")
    public interface MoveLobDao extends CrudDao<MovingRow, String, MoveLobDao> {
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void afterInvokeCanMoveALocatorToAnUnselectedOrNullProperty(final boolean selectBackup) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_move (code VARCHAR_IGNORECASE(20) PRIMARY KEY, name VARCHAR(20), source_lob BLOB, backup BLOB)");
            stmt.execute("INSERT INTO bgs_move VALUES ('abc', 'row', X'010203', NULL)");
            final MoveLobDao dao = JdbcUtil.createDao(MoveLobDao.class, ds);
            final var transaction = JdbcUtil.beginTransaction(ds);
            try {
                final List<MovingRow> rows = dao.batchGet(List.of("abc", "ABC"), selectBackup ? null : List.of("code", "sourceLob"), 1);
                assertEquals(1, rows.size());
                assertEquals(2, MoveLob.READ.get().size());
                assertNull(rows.getFirst().sourceLob);
                final Blob retained = (Blob) rows.getFirst().backup;
                assertEquals(3, retained.length());
                assertThrows(SQLException.class, () -> MoveLob.READ.get().getLast().length());
                retained.free();
            } finally {
                transaction.rollback();
            }
        } finally {
            MoveLob.READ.remove();
            close(keeper[0]);
        }
    }

    @CacheResult(enabled = true, filter = "list")
    public interface ProjectedLobDao extends ReadOnlyCrudDao<MovingRow, String, ProjectedLobDao> {
    }

    public static final class ToggleLob implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            args[0] = ((Collection<?>) args[0]).contains("sourceLob") ? List.of("code", "name") : List.of("code", "name", "sourceLob");
        }
    }

    @Handler(impl = ToggleLob.class, filter = "list")
    @CacheResult(enabled = true, filter = "list")
    public interface ToggledLobDao extends ReadOnlyCrudDao<MovingRow, String, ToggledLobDao> {
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void onlyTheEffectiveHandleSelectionBypassesTheListCache(final boolean toggle, final boolean requestLob) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_move (code VARCHAR_IGNORECASE(20) PRIMARY KEY, name VARCHAR(20), source_lob BLOB, backup BLOB)");
            stmt.execute("INSERT INTO bgs_move VALUES ('abc', 'initial', NULL, NULL)");
            final var options = JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build();
            final ReadOnlyCrudDao<MovingRow, String, ?> dao = toggle ? JdbcUtil.createDao(ToggledLobDao.class, ds, options)
                    : JdbcUtil.createDao(ProjectedLobDao.class, ds, options);
            final List<String> names = requestLob ? List.of("code", "name", "sourceLob") : List.of("code", "name");
            final List<String> aliases = List.of("abc", "ABC");
            for (final String id : aliases) {
                assertEquals("initial", dao.batchGet(List.of(id), names, 1).getFirst().name);
            }
            // Direct SQL leaves the two cached list entries intact. A selected locator must force fresh reads.
            stmt.executeUpdate("UPDATE bgs_move SET name = 'changed'");
            final String expected = requestLob != toggle ? "changed" : "initial";
            assertEquals(List.of(expected), dao.batchGet(aliases, names, 1).stream().map(row -> row.name).toList());
            assertFalse(BatchProjection.isReading(dao));
        } finally {
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_json")
    public record JsonKey(@Id @com.fasterxml.jackson.annotation.JsonRawValue String code,
            @Id @com.alibaba.fastjson2.annotation.JSONField(jsonDirect = true) String monthName) {
    }

    public interface JsonKeyDao extends CrudDao<JsonKey, EntityId, JsonKeyDao> {
        @Override
        default List<JsonKey> list(final Collection<String> names, final Condition cond) throws SQLException {
            final boolean convert = cond.parameters().stream().anyMatch(p -> "\"may\"".equals(p instanceof final DaoUtil.TypedParameter t ? t.value() : p));
            return convert
                    ? prepareQuery(names, cond)
                            .list(Jdbc.BiRowMapper.builder().get("code", (rs, i) -> Month.MAY).get("monthName", (rs, i) -> Month.JUNE).to(JsonKey.class))
                    : prepareQuery(names, cond).list(JsonKey.class);
        }
    }

    @Tag("integration")
    @Test
    void rawJsonIdsMatchAcrossEnumAndStringGettersInEitherOrder() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_json (code VARCHAR_IGNORECASE(20), month_name VARCHAR(20), PRIMARY KEY (code, month_name))");
            stmt.execute("INSERT INTO bgs_json VALUES ('\"MAY\"', '\"JUNE\"')");
            final JsonKeyDao dao = JdbcUtil.createDao(JsonKeyDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "\"may\"", "monthName", "\"JUNE\""),
                    EntityId.of("code", "\"MAY\"", "monthName", "\"JUNE\""));
            final List<JsonKey> expected = List.of(new JsonKey("\"MAY\"", "\"JUNE\""));
            assertEquals(expected, dao.batchGet(ids, 1));
            assertEquals(expected, dao.batchGet(ids.reversed(), 1));
        } finally {
            close(keeper[0]);
        }
    }

    public interface MixedGetterDao extends CrudDao<CodeRow, EntityId, MixedGetterDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final boolean useString = cond.parameters()
                    .stream()
                    .anyMatch(p -> "ABC".equals(p instanceof final DaoUtil.TypedParameter typed ? typed.value() : p));
            return useString ? prepareQuery(names, cond).list(Jdbc.BiRowMapper.builder().getString("line").to(CodeRow.class))
                    : prepareQuery(names, cond).list(CodeRow.class);
        }
    }

    @Tag("integration")
    @Test
    void customStringAndDefaultIntegerGettersMatchTheSameCompositeId() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final MixedGetterDao dao = JdbcUtil.createDao(MixedGetterDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertEquals(List.of("row-0"), dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
    }

    @Table(name = "bgs_binary")
    public static final class BinaryRow {
        @Id
        public byte[] id;
        public String name;
    }

    public interface BinaryDao extends CrudDao<BinaryRow, byte[], BinaryDao> {
        @Override
        default List<BinaryRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<BinaryRow> rows = prepareQuery(names, cond).list(BinaryRow.class);
            rows.forEach(row -> row.id[0] = 0);
            return rows;
        }
    }

    @Tag("integration")
    @Test
    void inPlaceEditsOfBinaryIdsCannotMergeDistinctRows() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            stmt.execute("CREATE TABLE bgs_binary (id VARBINARY(1) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO bgs_binary VALUES (X'01', 'first'), (X'02', 'second')");
            final BinaryDao dao = JdbcUtil.createDao(BinaryDao.class, ds);
            final List<BinaryRow> rows = dao.batchGet(List.of(new byte[] { 1 }, new byte[] { 2 }), 1);
            assertEquals(List.of("first", "second"), rows.stream().map(row -> row.name).toList());
            rows.forEach(row -> assertEquals(0, row.id[0]));
        } finally {
            close(keeper[0]);
        }
    }

    public interface ExtraReadDao extends CrudDao<CodeRow, EntityId, ExtraReadDao> {
        @Override
        default List<CodeRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            if (names == null) {
                throw new SQLException("failed override");
            }
            // The second query maps the full ID, but those are not the rows being returned.
            final List<CodeRow> partial = prepareQuery(List.of("code", "name"), cond).list(CodeRow.class);
            prepareQuery(names, cond).list(CodeRow.class);
            return partial;
        }
    }

    @Tag("integration")
    @Test
    void unrelatedReadsCannotSupplyTheMissingPartOfAnIdAndFailuresRestoreTheScope() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final ExtraReadDao dao = JdbcUtil.createDao(ExtraReadDao.class, ds);
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertThrows(SQLException.class, () -> dao.batchGet(ids, 1));
            assertFalse(BatchProjection.isReading(dao));
            assertEquals(2, dao.batchGet(ids, List.of("code", "line", "name"), 1).size());
            assertFalse(BatchProjection.isReading(dao));
        } finally {
            close(keeper[0]);
        }
    }

    public static final class ObserveList implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            // Force handler dispatch for the nested overload only.
        }
    }

    public interface CachedListDao extends ReadOnlyCrudDao<CodeRow, EntityId, CachedListDao> {
        @Override
        @CacheResult(enabled = true)
        List<CodeRow> list(Collection<String> names, Condition cond) throws SQLException;

        @Handler(impl = ObserveList.class)
        default List<CodeRow> list() {
            return List.of();
        }

        @Override
        @Handler(impl = ObserveList.class)
        default List<CodeRow> list(final Condition cond) {
            return List.of();
        }

        @Handler(impl = ObserveList.class)
        default List<CodeRow> list(final String name, final Condition cond) {
            return List.of();
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void cacheCallbackCallingAnotherHandledListOverloadLeavesTheOuterReadAlone(final int arity) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            class ReentrantCache extends HashMap<String, Object> {
                CachedListDao dao;
                int calls;

                @Override
                public Object get(final Object key) {
                    if (calls++ == 0) {
                        switch (arity) {
                            case 0 -> dao.list();
                            case 1 -> dao.list(Filters.eq("line", 0));
                            default -> dao.list("name", Filters.eq("line", 0));
                        }
                    }
                    return super.get(key);
                }
            }
            final ReentrantCache cache = new ReentrantCache();
            cache.dao = JdbcUtil.createDao(CachedListDao.class, ds, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap(cache)).build());
            // Consuming the first batch's observation would also disable matching for these aliases.
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            assertEquals(List.of("row-0"), cache.dao.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertTrue(cache.calls > 0);
        } finally {
            close(keeper[0]);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "nonStringList", "mixedList" })
    void anInvalidForwardedSelectionCannotBeCastOrUsedForIdComparison(final String kind) throws SQLException {
        final ItemDao dao = Mockito.mock(ItemDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(Item.class).when(dao).targetEntityClass();
        final Object forwarded = switch (kind) {
            case "scalar" -> "invalid selection";
            case "nonStringList" -> List.of(123);
            default -> List.of("id", 123);
        };
        Mockito.doAnswer(invocation -> {
            // Isolate the observer from the built-in method's own argument validation.
            final Object token = DaoUtil.claimForwardedArgumentObserver(dao, "ItemDao.list");
            DaoUtil.reportForwardedArgument(token, forwarded, true);
            return List.of(new Item());
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        assertEquals(2, dao.batchGet(List.of(1L, 2L), List.of("id"), 1).size());
        assertFalse(BatchProjection.isReading(dao));
    }

    public static final class RedactIds implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            for (final Object row : (List<?>) result) {
                if (row instanceof final BoxedRow boxed) {
                    boxed.id = null;
                } else {
                    ((CodeRow) row).code = null;
                }
            }
        }
    }

    @Handler(impl = RedactIds.class, filter = "list")
    public interface RedactedListDao extends ReadOnlyCrudDao<BoxedRow, Long, RedactedListDao> {
    }

    @Handler(impl = RedactIds.class, filter = "list")
    @CacheResult(enabled = true, filter = "list")
    public interface RedactedCodeDao extends ReadOnlyCrudDao<CodeRow, EntityId, RedactedCodeDao> {
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void afterInvokeCannotMergeDistinctIdsOrHideMatchesAcrossBatches(final boolean localCache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = localCache ? JdbcUtil.openDaoCacheScope() : null) {
            final RedactedListDao distinct = JdbcUtil.createDao(RedactedListDao.class, ds);
            final List<BoxedRow> rows = distinct.batchGet(List.of(1L, 2L), 1);
            assertEquals(List.of("row-1", "row-2"), rows.stream().map(row -> row.name).toList());
            rows.forEach(row -> assertNull(row.id));
            assertFalse(BatchProjection.isReading(distinct));

            final RedactedCodeDao aliases = JdbcUtil.createDao(RedactedCodeDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));
            // A cached single-batch result already has its ID removed. The multi-batch read needs fresh mapped IDs.
            assertNull(aliases.batchGet(ids.subList(0, 1), 1).get(0).code);
            assertEquals(List.of("row-0"), aliases.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertFalse(BatchProjection.isReading(aliases));
        } finally {
            close(keeper[0]);
        }
    }

    public static final class RejectRows implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            assertTrue(BatchProjection.isReading(proxy));
            throw new IllegalStateException("rejected rows");
        }
    }

    @Handler(impl = RejectRows.class, filter = "list")
    public interface RejectingDao extends CrudDao<BoxedRow, Long, RejectingDao> {
    }

    @Tag("integration")
    @Test
    void failingAfterInvokeReleasesBothTheObservationAndMappingScope() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final RejectingDao dao = JdbcUtil.createDao(RejectingDao.class, ds);
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.batchGet(List.of(1L, 2L), 1));
            assertEquals("rejected rows", failure.getMessage());
            assertFalse(BatchProjection.isReading(dao));
            assertNull(DaoUtil.claimForwardedArgumentObserver(dao, "RejectingDao.list"));
        } finally {
            close(keeper[0]);
        }
    }

    public static final class CountAndRedactIds implements Jdbc.Handler<DaoBase<?, ?>> {
        static final AtomicInteger LIST_AFTER_CALLS = new AtomicInteger();

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            if ("list".equals(signature._1.getName())) {
                LIST_AFTER_CALLS.incrementAndGet();
                for (final Object row : (List<?>) result) {
                    ((CodeRow) row).code = null;
                }
            }
        }
    }

    @Handler(impl = CountAndRedactIds.class, filter = "list", externalCallsOnly = true)
    @CacheResult(enabled = true, filter = "list")
    public interface ExternalOnlyListDao extends ReadOnlyCrudDao<CodeRow, EntityId, ExternalOnlyListDao> {
    }

    @Handler(impl = CountAndRedactIds.class, filter = ".*", externalCallsOnly = true)
    @CacheResult(enabled = true, filter = "list")
    public interface ExternalOnlyAllDao extends ReadOnlyCrudDao<CodeRow, EntityId, ExternalOnlyAllDao> {
    }

    @Tag("integration")
    @Test
    void externalCallsOnlyHandlerTracksIdsWhenBatchGetIsUnhandledAndPreservesCacheWhenHandled() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (Statement stmt = keeper[0].createStatement()) {
            final List<EntityId> ids = List.of(EntityId.of("code", "abc", "line", 0), EntityId.of("code", "ABC", "line", 0));

            // batchGet has no handler, so list is not considered nested and its externalCallsOnly afterInvoke still runs.
            CountAndRedactIds.LIST_AFTER_CALLS.set(0);
            final ExternalOnlyListDao listOnly = JdbcUtil.createDao(ExternalOnlyListDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            assertNull(listOnly.batchGet(ids.subList(0, 1), 1).get(0).code);
            assertEquals(List.of("row-0"), listOnly.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertTrue(CountAndRedactIds.LIST_AFTER_CALLS.get() >= 3);
            assertFalse(BatchProjection.isReading(listOnly));

            // batchGet IS handled, so nested list skips externalCallsOnly handlers and can still hit the list cache.
            CountAndRedactIds.LIST_AFTER_CALLS.set(0);
            final ExternalOnlyAllDao allMethods = JdbcUtil.createDao(ExternalOnlyAllDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            assertEquals(List.of("row-0"), allMethods.batchGet(ids.subList(0, 1), 1).stream().map(row -> row.name).toList());
            stmt.executeUpdate("UPDATE bgs_code SET name = 'changed'");
            // Batch 1 ("abc") hits the cached "row-0", batch 2 ("ABC") reads "changed", and both deduplicate to "row-0".
            assertEquals(List.of("row-0"), allMethods.batchGet(ids, 1).stream().map(row -> row.name).toList());
            assertEquals(0, CountAndRedactIds.LIST_AFTER_CALLS.get());
            assertFalse(BatchProjection.isReading(allMethods));
        } finally {
            close(keeper[0]);
        }
    }

    public static final class ReplaceWithInvalidSelection implements Jdbc.Handler<DaoBase<?, ?>> {
        static volatile Object replacement;
        static volatile boolean sawReadingInAfterInvoke;

        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            args[0] = replacement;
        }

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            sawReadingInAfterInvoke = BatchProjection.isReading(proxy);
        }
    }

    @Handler(impl = ReplaceWithInvalidSelection.class, filter = "list")
    public interface InvalidSelectionDao extends CrudDao<BoxedRow, Long, InvalidSelectionDao> {
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "scalar", "nonStringList", "mixedList" })
    void invalidSelectionFromBeforeInvokeReachesListValidationThroughRealProxy(final String kind) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            ReplaceWithInvalidSelection.replacement = switch (kind) {
                case "scalar" -> "invalid selection";
                case "nonStringList" -> List.of(123);
                default -> List.of("id", 123);
            };
            ReplaceWithInvalidSelection.sawReadingInAfterInvoke = true;

            final InvalidSelectionDao dao = JdbcUtil.createDao(InvalidSelectionDao.class, ds);
            final ClassCastException failure = assertThrows(ClassCastException.class, () -> dao.batchGet(List.of(1L, 2L), List.of("id"), 1));
            assertFalse(ReplaceWithInvalidSelection.sawReadingInAfterInvoke);
            assertFalse(BatchProjection.isReading(dao));
            assertNull(DaoUtil.claimForwardedArgumentObserver(dao, "InvalidSelectionDao.list"));
            assertTrue(Stream.of(failure.getStackTrace())
                    .noneMatch(frame -> frame.getClassName().endsWith("DaoUtil") && "reportForwardedArgument".equals(frame.getMethodName())));
        } finally {
            close(keeper[0]);
        }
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

    public static final class ReplaceWithSet implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            // contains("id") is true under this comparator, but the only column sent to SQL is "name".
            final TreeSet<String> selection = new TreeSet<>((left, right) -> 0);
            selection.add("name");
            args[0] = selection;
        }
    }

    @Handler(impl = ReplaceWithSet.class, filter = "list")
    public interface SetSelectionDao extends CrudDao<BoxedRow, Long, SetSelectionDao> {
    }

    public interface RedactingDao extends CrudDao<BoxedRow, Long, RedactingDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            final List<BoxedRow> rows = prepareQuery(names, cond).list(BoxedRow.class);
            rows.forEach(row -> row.id = null);
            return rows;
        }
    }

    public interface ReplacingDao extends CrudDao<BoxedRow, Long, ReplacingDao> {
        @Override
        default List<BoxedRow> list(final Collection<String> names, final Condition cond) throws SQLException {
            return prepareQuery(names, cond).list(BoxedRow.class).stream().map(row -> {
                final BoxedRow replacement = new BoxedRow();
                replacement.name = row.name;
                return replacement;
            }).toList();
        }
    }

    public interface CompleteQueryDao extends CrudDao<BoxedRow, Long, CompleteQueryDao> {
        @Override
        @Query("SELECT CASE WHEN id <= 2 THEN CAST(1 AS BIGINT) ELSE NULL END AS id, name FROM (SELECT {columns} FROM bgs_boxed) WHERE {condition}")
        List<BoxedRow> list(@SqlFragmentList("columns") Collection<String> names, @SqlFragment("condition") Condition cond) throws SQLException;
    }

    @Tag("integration")
    @Test
    void annotatedListMatchesBothNonNullAndNullScalarIdsWhenTheColumnWasMapped() throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try {
            final CompleteQueryDao dao = JdbcUtil.createDao(CompleteQueryDao.class, ds);
            final List<BoxedRow> rows = dao.batchGet(List.of(1L, 2L, 3L, 4L), List.of("id", "name"), 1);
            assertEquals(List.of("row-1", "row-3"), rows.stream().map(row -> row.name).toList());
            assertEquals(1L, rows.get(0).id);
            assertNull(rows.get(1).id);
        } finally {
            close(keeper[0]);
        }
    }

    public interface AnnotatedListDao extends CrudDao<BoxedRow, Long, AnnotatedListDao> {
        @Override
        @Query("SELECT name FROM (SELECT {columns} FROM bgs_boxed) WHERE {condition}")
        List<BoxedRow> list(@SqlFragmentList("columns") Collection<String> names, @SqlFragment("condition") Condition cond) throws SQLException;
    }

    @Tag("integration")
    @ParameterizedTest
    @CsvSource({ "set,false", "set,true", "redacted,false", "redacted,true", "replacement,false", "replacement,true", "annotated,false", "annotated,true" })
    void overriddenOrHandledReadsCannotMergeDistinctRowsByAnUnselectedOrRedactedId(final String kind, final boolean cache) throws SQLException {
        final Connection[] keeper = new Connection[1];
        final JdbcDataSource ds = database(keeper);
        try (var scope = cache ? JdbcUtil.openDaoCacheScope() : null) {
            final CrudDao<BoxedRow, Long, ?> dao = switch (kind) {
                case "set" -> JdbcUtil.createDao(SetSelectionDao.class, ds);
                case "redacted" -> JdbcUtil.createDao(RedactingDao.class, ds);
                case "replacement" -> JdbcUtil.createDao(ReplacingDao.class, ds);
                default -> JdbcUtil.createDao(AnnotatedListDao.class, ds);
            };
            assertEquals(List.of("row-1", "row-2"), dao.batchGet(List.of(1L, 2L), List.of("id", "name"), 1).stream().map(row -> row.name).toList());
        } finally {
            close(keeper[0]);
        }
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
