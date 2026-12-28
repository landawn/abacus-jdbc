package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Reader;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.time.Month;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;
import javax.sql.RowSet;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.SimpleResultSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.annotation.Type.Scope;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedDao;
import com.landawn.abacus.jdbc.dao.UncheckedDaoBase;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.stream.Stream;

public class BatchProjectionTest extends TestBase {
    private static final List<String> DELEGATED_IDS = List.of("abc", "ABC");
    private static final ThreadLocal<AtomicInteger> SCALAR_CALLS = ThreadLocal.withInitial(AtomicInteger::new);

    public record Item(@Id byte[] key, @Id int line, String text) {
    }

    interface ItemDao extends CrudDao<Item, EntityId, ItemDao> {
    }

    public record LongItem(@Id Long id) {
    }

    public record PrimitiveLongItem(@Id long id) {
    }

    public static final class JsonRawIdBean {
        @Id
        @JsonXmlField(isJsonRawValue = true)
        public String id;
    }

    public record LibraryIds(@Id @com.fasterxml.jackson.annotation.JsonRawValue String jackson,
            @Id @com.alibaba.fastjson2.annotation.JSONField(jsonDirect = true) String fastjson,
            @Id @com.fasterxml.jackson.annotation.JsonRawValue(false) String plain, @Id @com.alibaba.fastjson2.annotation.JSONField String normal) {
    }

    public record Document(@Id String id, Blob content) {
    }

    public record LongDocument(@Id long id, Blob content) {
    }

    interface LongDocumentDao extends CrudDao<LongDocument, Long, LongDocumentDao> {
    }

    public record Keyed(@Id Object key) {
    }

    public record Count(int total) {
    }

    public static final class ReadOnlyIdBean {
        @Id
        private final int id = 7;
        private String name;

        public int getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public record ContainerId(@Id Map<String, List<Integer>> id) {
    }

    public record ObjectId(@Id Object id) {
    }

    public record CloseableRow(@Id int id, AutoCloseable value) {
    }

    public record WrapperRow(@Id int id, java.sql.Wrapper value) {
    }

    public record Materialized(@Id String code, byte[] payload, String xml, String numbers) {
    }

    @Table(name = "enclosing_docs")
    public static class Doc {
        @Id
        public String code;
        public Blob content;
    }

    public interface DocDao extends CrudDao<Doc, String, DocDao> {
    }

    public interface DelegatingDocDao extends CrudDao<Doc, String, DelegatingDocDao> {
        ThreadLocal<DocDao> DELEGATE = new ThreadLocal<>();

        @Override
        default List<Doc> list(final Collection<String> names, final Condition condition) throws SQLException {
            final Object value = condition.parameters().getFirst();
            final String code = (String) (value instanceof final DaoUtil.TypedParameter typed ? typed.value() : value);
            return DELEGATE.get().batchGet(List.of(code), names, 10);
        }
    }

    public static final class ClobReaderBean {
        @Id
        public Long id;
        @Type(name = "Clob", scope = Scope.PERSISTENCE)
        public Reader body;
    }

    public static final class BlobOptionalStreamBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public Optional<InputStream> data;
    }

    public static final class BlobListBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public List<Blob> blobs;
    }

    public static final class BlobArrayBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public Blob[] blobs;
    }

    public static final class PlainStreamAndMaterializedClobBean {
        @Id
        public Long id;
        public Reader reader;
        public InputStream stream;
        @Type(name = "Clob", scope = Scope.PERSISTENCE)
        public String text;
    }

    public static final class MovedHandlesBean {
        @Id
        public Long id;
        public Blob original;
        public Closeable closeable;
        public List<Reader> readers;
        public InputStream[] streams;
        public List<Optional<Blob>> optionalBlobs;
    }

    interface UncheckedPlainDao extends UncheckedDao<Document, UncheckedPlainDao> {
    }

    interface UncheckedRoDao extends UncheckedReadOnlyDao<Document, UncheckedRoDao> {
    }

    interface UncheckedAppendDao extends UncheckedNonUpdateDao<Document, UncheckedAppendDao> {
    }

    public interface BaseRow {
    }

    @Table(name = "cache_rows")
    public static class DelegatedRow implements BaseRow {
        @Id
        public String code;
    }

    public static class OtherEntity {
        @Id
        public long id;
    }

    interface DelegatedLookup {
        List<DelegatedRow> read(Condition condition) throws SQLException;
    }

    public interface OuterDelegatedDao extends CrudDao<DelegatedRow, String, OuterDelegatedDao> {
        ThreadLocal<DelegatedLookup> LOOKUP = new ThreadLocal<>();

        @Override
        default List<DelegatedRow> list(final Collection<String> names, final Condition condition) throws SQLException {
            return LOOKUP.get().read(condition);
        }
    }

    public interface DelegatedQueries<R> {
        @Query("SELECT code FROM cache_rows WHERE {condition}")
        List<R> read(@SqlFragment("condition") Condition condition) throws SQLException;

        @CacheResult(enabled = true)
        default Optional<R> findOptional(final Condition condition) throws SQLException {
            return read(condition).stream().findFirst();
        }

        @CacheResult(enabled = true)
        default Map<String, List<R>> findMap(final Condition condition) throws SQLException {
            final Map<String, List<R>> result = new HashMap<>();
            result.put("rows", read(condition));
            return result;
        }

        @CacheResult(enabled = true)
        default Tuple2<List<R>, Jdbc.OutParamResult> findPair(final Condition condition) throws SQLException {
            return Tuple.of(read(condition), null);
        }

        @CacheResult(enabled = true)
        default Tuple2<String, List<R>> findSecond(final Condition condition) throws SQLException {
            return Tuple.of("rows", read(condition));
        }

        @CacheResult(enabled = true)
        default Map<R, String> findKeys(final Condition condition) throws SQLException {
            final Map<R, String> result = new HashMap<>();
            for (final R row : read(condition)) {
                result.put(row, "row");
            }
            return result;
        }
    }

    public interface DelegateCacheDao extends ReadOnlyDao<OtherEntity, DelegateCacheDao>, DelegatedQueries<DelegatedRow> {
        @CacheResult(enabled = true)
        default List<BaseRow> findBase(final Condition condition) throws SQLException {
            return new ArrayList<>(read(condition));
        }

        @CacheResult(enabled = true)
        default List<Object> findObjects(final Condition condition) throws SQLException {
            return new ArrayList<>(read(condition));
        }

        @CacheResult(enabled = true)
        default Object findScalar() {
            return SCALAR_CALLS.get().incrementAndGet();
        }
    }

    public interface DelegatedProceduresDao extends Dao<OtherEntity, DelegatedProceduresDao> {
        @Query(value = "{call get_rows(?)}", procedure = true, op = QueryOperation.listAll)
        List<List<DelegatedRow>> findAll(String key) throws SQLException;
    }

    // H2 also calls the alias with a null key to discover the result columns.
    public static ResultSet delegatedCacheRows(final String key) {
        final SimpleResultSet rows = new SimpleResultSet();
        rows.addColumn("CODE", Types.VARCHAR, 10, 0);
        if ("abc".equalsIgnoreCase(key)) {
            rows.addRow("abc");
        }
        return rows;
    }

    private final ItemDao dao = mock(ItemDao.class);
    private final BeanInfo bean = ParserUtil.getBeanInfo(Item.class);
    private final PropInfo key = bean.getPropInfo("key");
    private final PropInfo line = bean.getPropInfo("line");
    private final PropInfo[] ids = { key, line };
    private final BeanInfo longDocBean = ParserUtil.getBeanInfo(LongDocument.class);
    private final PropInfo longDocContent = longDocBean.getPropInfo("content");

    private static <T, TD extends UncheckedDaoBase<T, TD>> Class<TD> acceptUncheckedRoot(final UncheckedDaoBase<T, TD> dao) {
        return dao.targetEntityClass() == null ? null : null;
    }

    private static JdbcDataSource delegatedDatabase() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:delegated_" + UUID.randomUUID());
        return ds;
    }

    private static void populateDelegatedRows(final Connection db) throws SQLException {
        try (var stmt = db.createStatement()) {
            stmt.execute("CREATE TABLE cache_rows (code VARCHAR_IGNORECASE(10) PRIMARY KEY)");
            stmt.execute("INSERT INTO cache_rows VALUES ('abc')");
        }
    }

    private static void checkDelegatedAliases(final OuterDelegatedDao outerDao, final DelegatedLookup lookup) throws SQLException {
        OuterDelegatedDao.LOOKUP.set(lookup);
        try {
            assertEquals(1, outerDao.batchGet(DELEGATED_IDS, 1).size());
            // Warm both delegate entries outside projection capture. Reverse the IDs to avoid
            // hitting the completed outer batch while reusing the exact same delegated queries.
            for (final String k : DELEGATED_IDS) {
                assertEquals(1, outerDao.batchGet(List.of(k), 1).size());
            }
            assertEquals(List.of("abc"), outerDao.batchGet(DELEGATED_IDS.reversed(), 1).stream().map(row -> row.code).toList());
            assertFalse(BatchProjection.isReading(outerDao));
        } finally {
            OuterDelegatedDao.LOOKUP.remove();
        }
    }

    // ---- Constructor & enclosingIds ----

    @Test
    void aProjectionWithoutIdsCapturesThoseOfTheNearestProjectionOfTheSameEntity() {
        final var info = ParserUtil.getBeanInfo(Doc.class);
        final PropInfo[] docIds = { info.getPropInfo("code") };
        final Doc doc = new Doc();
        try (var handles = new BatchProjection.Handles();
             var alone = new BatchProjection(null, info, new PropInfo[0], handles)) {
            assertNull(BatchProjection.beginRow(info, docIds, null));
            assertNull(alone.idOf(doc));
        }
        try (var handles = new BatchProjection.Handles();
             var outer = new BatchProjection(null, info, docIds, handles);
             var middle = new BatchProjection(null, info, new PropInfo[0], handles);
             var inner = new BatchProjection(null, info, new PropInfo[0], handles)) {
            assertNull(outer.idOf(doc));
            final BatchProjection.Row row = BatchProjection.beginRow(info, docIds, null);
            row.read(0, "abc");
            row.finish(doc);
            assertArrayEquals(new Object[] { "abc" }, outer.idOf(doc));
            assertArrayEquals(outer.idOf(doc), inner.idOf(doc));
        }
    }

    // Doc has a Blob, so the delegate's single-batch read opens its own projection to track the handle.
    @Tag("integration")
    @Test
    void batchGetRemovesDuplicatesReadThroughANestedSingleBatchGet() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:enclosing_ids_" + UUID.randomUUID());
        try (var db = ds.getConnection();
             var stmt = db.createStatement()) {
            stmt.execute("CREATE TABLE enclosing_docs (code VARCHAR_IGNORECASE(10) PRIMARY KEY, content BLOB)");
            stmt.execute("INSERT INTO enclosing_docs VALUES ('abc', X'01'), ('def', X'02')");

            DelegatingDocDao.DELEGATE.set(JdbcUtil.createDao(DocDao.class, ds));
            try {
                final List<Doc> docs = JdbcUtil.createDao(DelegatingDocDao.class, ds).batchGet(List.of("abc", "ABC", "def"), 1);
                assertEquals(List.of("abc", "def"), docs.stream().map(doc -> doc.code).toList());
            } finally {
                DelegatingDocDao.DELEGATE.remove();
            }
        }
    }

    @Test
    void nestedScopesWithDifferentIdsDoNotLeakIdArrayToOuter() {
        final Item item = new Item(new byte[] { 1, 2 }, 7, "x");
        final BatchProjection outer = new BatchProjection(dao, bean, new PropInfo[] { key, line }, new BatchProjection.Handles());
        final BatchProjection inner = new BatchProjection(dao, bean, new PropInfo[] { line, key }, new BatchProjection.Handles());
        try (outer;
             inner) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { line, key }, null);
            assertNotNull(row);
            row.read(0, 7);
            row.read(1, new byte[] { 1, 2 });
            row.finish(item);
        }

        assertNull(outer.idOf(item));
        final Object[] innerIds = inner.idOf(item);
        assertNotNull(innerIds);
        assertEquals(7, innerIds[0]);
    }

    @Test
    void nestedScopesWithDifferentIdLengthsStayIsolated() {
        final Item item = new Item(new byte[] { 3 }, 9, "y");
        final BatchProjection outer = new BatchProjection(dao, bean, new PropInfo[] { key, line }, new BatchProjection.Handles());
        final BatchProjection inner = new BatchProjection(dao, bean, new PropInfo[] { key }, new BatchProjection.Handles());
        try (outer;
             inner) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { key }, null);
            assertNotNull(row);
            row.read(0, new byte[] { 3 });
            row.finish(item);
        }

        assertNull(outer.idOf(item));
        assertNotNull(inner.idOf(item));
        assertEquals(1, inner.idOf(item).length);
    }

    // ---- isReading & containsRows ----

    @Test
    void inspectingCachedRowsLeavesCurrentAndEnclosingScopesOpen() {
        final BeanInfo nested = ParserUtil.getBeanInfo(LongItem.class);
        final Item item = new Item(new byte[] { 1 }, 2, "outer");
        final LongItem other = new LongItem(3L);
        try (var outer = new BatchProjection(dao, bean, ids, new BatchProjection.Handles())) {
            try (var inner = new BatchProjection(null, nested, new PropInfo[] { nested.getPropInfo("id") }, new BatchProjection.Handles())) {
                assertTrue(BatchProjection.containsRows(List.of(item)));
                assertTrue(BatchProjection.containsRows(List.of(other)));
            }
            assertFalse(BatchProjection.containsRows(other));
            assertTrue(BatchProjection.containsRows(item));
        }
        assertFalse(BatchProjection.containsRows(item));
    }

    @Test
    void cacheInspectionDistinguishesAnErasedResultFromKnownRowTypesWithoutConsumingLazyValues() {
        final LongDocumentDao delegate = mock(LongDocumentDao.class);
        final LongDocument doc = new LongDocument(1L, null);
        final Iterable<LongDocument> lazy = () -> {
            throw new AssertionError("cache inspection must not iterate a lazy source");
        };
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            assertFalse(BatchProjection.isReading(delegate, Keyed.class, Set.of(Object.class, Keyed.class)));
            assertTrue(BatchProjection.isReading(delegate, Keyed.class, Set.of(Record.class)));
            assertTrue(BatchProjection.containsRows(lazy));
            assertTrue(BatchProjection.containsRows(Map.of("rows", Tuple.of(doc, 7))));
            assertTrue(BatchProjection.containsRows(new Object[] { null, Triple.of("left", "middle", Map.entry("key", doc)) }));
            assertFalse(BatchProjection.containsRows(Map.of("summary", Tuple.of("total", 7))));
            assertFalse(BatchProjection.containsRows(new Object[] { null, List.of("no rows") }));
            Object nested = "value";
            for (int i = 0; i < 40; i++) {
                nested = List.of(nested);
            }
            // Beyond the inspection limit a cache hit cannot safely rule out an embedded row.
            assertTrue(BatchProjection.containsRows(nested));
        }
        assertFalse(BatchProjection.containsRows(lazy));
    }

    @Test
    void erasedResultsCanShareContainersOrReferBackToThemselves() {
        final var info = ParserUtil.getBeanInfo(DelegatedRow.class);
        final List<Object> cycle = new ArrayList<>();
        cycle.add(cycle);
        try (var scope = new BatchProjection(null, info, new PropInfo[] { info.getPropInfo("code") }, new BatchProjection.Handles())) {
            assertFalse(BatchProjection.containsRows(cycle));
            assertTrue(BatchProjection.containsRows(Map.of(new DelegatedRow(), "key")));
            assertTrue(BatchProjection.containsRows(Tuple.of("rows", List.of(new DelegatedRow()))));
            cycle.add(Map.of("wrapped", Optional.of(new DelegatedRow[] { new DelegatedRow() })));
            assertTrue(BatchProjection.containsRows(cycle));
        }
        assertFalse(BatchProjection.containsRows(cycle));
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void wrappedAndBroadResultsAreFreshButUnrelatedScalarsRemainCached(final boolean local) throws SQLException {
        final JdbcDataSource ds = delegatedDatabase();
        try (var db = ds.getConnection()) {
            populateDelegatedRows(db);
            final OuterDelegatedDao outerDao = JdbcUtil.createDao(OuterDelegatedDao.class, ds);
            final DelegateCacheDao delegate = JdbcUtil.createDao(DelegateCacheDao.class, ds,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final List<DelegatedLookup> lookups = List.of(c -> delegate.findOptional(c).stream().toList(), c -> delegate.findMap(c).get("rows"),
                    c -> new ArrayList<>(delegate.findKeys(c).keySet()), c -> delegate.findSecond(c)._2, c -> delegate.findPair(c)._1,
                    c -> delegate.findBase(c).stream().map(DelegatedRow.class::cast).toList(),
                    c -> delegate.findObjects(c).stream().map(DelegatedRow.class::cast).toList());
            for (final DelegatedLookup lookup : lookups) {
                try (var scope = local ? JdbcUtil.openDaoCacheScope() : null) {
                    final Object cached = delegate.findScalar();
                    checkDelegatedAliases(outerDao, condition -> {
                        assertEquals(cached, delegate.findScalar());
                        return lookup.read(condition);
                    });
                }
            }
            assertEquals(local ? lookups.size() : 1, SCALAR_CALLS.get().get());
        } finally {
            SCALAR_CALLS.remove();
        }
    }

    @Tag("integration")
    @Test
    void procedureResultSetsUseTheInnermostRowType() throws SQLException {
        final JdbcDataSource ds = delegatedDatabase();
        try (var db = ds.getConnection();
             var stmt = db.createStatement();
             var scope = JdbcUtil.openDaoCacheScope()) {
            populateDelegatedRows(db);
            stmt.execute("CREATE ALIAS get_rows FOR 'com.landawn.abacus.jdbc.BatchProjectionTest.delegatedCacheRows'");
            final DelegatedProceduresDao procedures = JdbcUtil.createDao(DelegatedProceduresDao.class, ds);
            checkDelegatedAliases(JdbcUtil.createDao(OuterDelegatedDao.class, ds), condition -> {
                final Object value = condition.parameters().getFirst();
                return procedures.findAll((String) (value instanceof final DaoUtil.TypedParameter t ? t.value() : value)).getFirst();
            });
        }
    }

    // ---- idOf & ID capture ----

    @Test
    void aReentrantLayoutCannotChangeTheOuterRowsIdOrCountANestedId() {
        final BatchProjection scope = new BatchProjection(dao, bean, ids, new BatchProjection.Handles());
        final byte[] bytes = { 1, 2 };
        final Item item = new Item(bytes, 0, "a");
        try (scope) {
            final PropInfo[] reverse = { line, null, key };
            final BatchProjection.Row outer = BatchProjection.beginRow(bean, reverse, null);
            assertNotNull(outer);
            outer.read(0, 0);
            assertNull(BatchProjection.beginRow(bean, new PropInfo[] { key, line }, new String[] { "child.key", null }));
            assertNull(BatchProjection.beginRow(bean, new PropInfo[] { key, key }, null));
            outer.read(2, bytes);
            outer.finish(item);
            bytes[0] = 9;
        }

        assertFalse(BatchProjection.isReading(dao));
        assertArrayEquals(new Object[] { new byte[] { 1, 2 }, 0 }, scope.idOf(item));
        // Records compare by value. An equal replacement was never populated by this mapper.
        assertNull(scope.idOf(new Item(bytes, 0, "a")));
        assertNull(BatchProjection.beginRow(bean, ids, null));
    }

    @Test
    void customGettersUseTheDeclaredIdTypeAndPrimitiveDefault() throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_getters");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, bean, ids, new BatchProjection.Handles())) {
            // getObject("line") uses the property's JDBC type. A custom getter can return an actual null.
            for (final Jdbc.BiRowMapper<Item> mapper : List.of(Jdbc.BiRowMapper.builder().getString("line").to(Item.class),
                    Jdbc.BiRowMapper.builder().get("line", (rs, i) -> rs.getObject(i)).to(Item.class),
                    Jdbc.BiRowMapper.builder().getObject("line").to(Item.class))) {
                try (var rs = stmt.executeQuery("SELECT X'07', '01' UNION ALL SELECT X'07', NULL")) {
                    for (final int expected : new int[] { 1, 0 }) {
                        assertTrue(rs.next());
                        final Item item = mapper.apply(rs, List.of("key", "line"));
                        assertEquals(expected, item.line());
                        assertArrayEquals(new Object[] { new byte[] { 7 }, expected }, scope.idOf(item));
                    }
                }
            }
            assertNull(scope.idOf(null));
        }
    }

    @Test
    void integerGetterAndAlternateStringSpellingsCaptureTheSameBoxedLong() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(LongItem.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_long");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") }, new BatchProjection.Handles())) {
            for (final Jdbc.BiRowMapper<LongItem> mapper : List.of(Jdbc.BiRowMapper.builder().getInt("id").to(LongItem.class),
                    Jdbc.BiRowMapper.builder().getString("id").to(LongItem.class), Jdbc.BiRowMapper.to(LongItem.class))) {
                try (var rs = stmt.executeQuery("SELECT '01' UNION ALL SELECT '1'")) {
                    for (int i = 0; i < 2; i++) {
                        assertTrue(rs.next());
                        final LongItem row = mapper.apply(rs, List.of("id"));
                        assertEquals(1L, row.id());
                        assertArrayEquals(new Object[] { 1L }, scope.idOf(row));
                    }
                }
            }
        }

        final BeanInfo primInfo = ParserUtil.getBeanInfo(PrimitiveLongItem.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_prim_long");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, primInfo, new PropInfo[] { primInfo.getPropInfo("id") }, new BatchProjection.Handles())) {
            for (final Jdbc.BiRowMapper<PrimitiveLongItem> mapper : List.of(Jdbc.BiRowMapper.builder().getInt("id").to(PrimitiveLongItem.class),
                    Jdbc.BiRowMapper.to(PrimitiveLongItem.class))) {
                try (var rs = stmt.executeQuery("SELECT 1")) {
                    assertTrue(rs.next());
                    final PrimitiveLongItem row = mapper.apply(rs, List.of("id"));
                    assertEquals(1L, row.id());
                    final Object[] captured = scope.idOf(row);
                    assertArrayEquals(new Object[] { 1L }, captured);
                    assertEquals(Long.class, captured[0].getClass());
                }
            }
        }
    }

    @Test
    void jsonRawValueIdMatchesSetPropValueInsideAndOutsideScope() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(JsonRawIdBean.class);
        final Jdbc.BiRowMapper<JsonRawIdBean> mapper = Jdbc.BiRowMapper.builder().get("id", (rs, i) -> Map.of("k", rs.getInt(i))).to(JsonRawIdBean.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_json_raw");
             var stmt = connection.createStatement()) {
            final JsonRawIdBean outside;
            try (var rs = stmt.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                outside = mapper.apply(rs, List.of("id"));
            }
            assertEquals("{\"k\": 1}", outside.id);

            try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") }, new BatchProjection.Handles());
                 var rs = stmt.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                final JsonRawIdBean inside = mapper.apply(rs, List.of("id"));
                assertEquals(outside.id, inside.id);
                assertArrayEquals(new Object[] { outside.id }, scope.idOf(inside));
            }
        }
    }

    @Test
    void rawJsonAnnotationsHonorTheFieldFlagsForBothOptionalLibraries() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(LibraryIds.class);
        final List<String> labels = List.of("jackson", "fastjson", "plain", "normal");
        final PropInfo[] fields = labels.stream().map(info::getPropInfo).toArray(PropInfo[]::new);
        final var builder = Jdbc.BiRowMapper.builder();
        for (final String label : labels) {
            builder.get(label, (rs, i) -> Month.MAY);
        }
        final var mapper = builder.to(LibraryIds.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:optional_raw");
             var stmt = connection.createStatement();
             var rs = stmt.executeQuery("SELECT 1,2,3,4 UNION ALL SELECT 1,2,3,4")) {
            assertTrue(rs.next());
            final LibraryIds ordinary = mapper.apply(rs, labels);
            assertEquals(new LibraryIds("\"MAY\"", "\"MAY\"", "MAY", "MAY"), ordinary);
            try (var scope = new BatchProjection(dao, info, fields, new BatchProjection.Handles())) {
                assertTrue(rs.next());
                final LibraryIds tracked = mapper.apply(rs, labels);
                assertEquals(ordinary, tracked);
                assertArrayEquals(new Object[] { ordinary.jackson(), ordinary.fastjson(), ordinary.plain(), ordinary.normal() }, scope.idOf(tracked));
            }
        }
    }

    @Test
    void nestedContainersAreSnapshottedWithoutEditingTheMappedValues() {
        final Map<String, List<Integer>> map = new LinkedHashMap<>();
        map.put("values", new ArrayList<>(List.of(1, 2)));
        final BeanInfo info = ParserUtil.getBeanInfo(ContainerId.class);
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") }, new BatchProjection.Handles())) {
            final BatchProjection.Row row = BatchProjection.beginRow(info, new PropInfo[] { info.getPropInfo("id") }, null);
            final ContainerId entity = new ContainerId(map);
            row.read(0, map);
            row.finish(entity);
            map.get("values").clear();
            map.clear();
            assertEquals(Map.of("values", List.of(1, 2)), scope.idOf(entity)[0]);
        }
    }

    @Test
    void arrayKeysRetainTheOriginalSetAndBinaryComponentsAcrossNestedReads() {
        final BeanInfo keyed = ParserUtil.getBeanInfo(Keyed.class);
        final PropInfo[] fields = { keyed.getPropInfo("key") };
        final Set<String> labels = new LinkedHashSet<>(List.of("a", "b"));
        final byte[] bytes = { 5, 7 };
        final Object[] keyArray = { labels, bytes };
        try (var handles = new BatchProjection.Handles();
             var outer = new BatchProjection(null, keyed, fields, handles);
             var unrelated = new BatchProjection(null, longDocBean, new PropInfo[0], handles);
             var inner = new BatchProjection(null, keyed, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(keyed, fields, null);
            final Keyed record = new Keyed(row.read(0, keyArray));
            row.finish(record);
            labels.clear();
            bytes[0] = 0;
            keyArray[1] = null;

            assertSame(keyArray, record.key());
            assertArrayEquals(new Object[] { Set.of("a", "b"), new byte[] { 5, 7 } }, (Object[]) outer.idOf(record)[0]);
            assertArrayEquals(outer.idOf(record), inner.idOf(record));
            assertNull(unrelated.idOf(record));
        }
    }

    @Test
    void cyclesAreUnverifiableButRepeatedAcyclicComponentsAreCopied() {
        final List<Object> list = new ArrayList<>();
        final Map<String, Object> map = new LinkedHashMap<>();
        final Object[] array = new Object[1];
        list.add(list);
        map.put("self", map);
        array[0] = array;
        final BeanInfo info = ParserUtil.getBeanInfo(ObjectId.class);
        final PropInfo[] fields = { info.getPropInfo("id") };
        try (var scope = new BatchProjection(dao, info, fields, new BatchProjection.Handles())) {
            for (final Object cycle : List.of(list, map, array, List.of(Map.of("nested", array)))) {
                final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
                final ObjectId record = new ObjectId(row.read(0, cycle));
                row.finish(record);
                assertSame(cycle, record.id());
                assertNull(scope.idOf(record));
            }
            final List<Integer> shared = new ArrayList<>(List.of(7));
            final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
            final ObjectId record = new ObjectId(row.read(0, List.of(shared, shared)));
            row.finish(record);
            shared.clear();
            assertEquals(List.of(List.of(7), List.of(7)), scope.idOf(record)[0]);
        }
    }

    @Test
    void readOnlyIdPropertyStillFailsWithUnsupportedOperationException() throws Exception {
        Beans.registerPropertyAccessor("id", ReadOnlyIdBean.class.getMethod("getId"));
        final BeanInfo info = ParserUtil.getBeanInfo(ReadOnlyIdBean.class);
        final PropInfo idProp = info.getPropInfo("id");
        assertTrue(idProp.isReadOnlyProperty);
        final Jdbc.BiRowMapper<ReadOnlyIdBean> mapper = Jdbc.BiRowMapper.builder().getString("id").to(ReadOnlyIdBean.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_readonly_id");
             var stmt = connection.createStatement();
             var scope = new BatchProjection(dao, info, new PropInfo[] { idProp }, new BatchProjection.Handles());
             var rs = stmt.executeQuery("SELECT 'not-a-number'")) {
            assertTrue(rs.next());
            assertThrows(UnsupportedOperationException.class, () -> mapper.apply(rs, List.of("id")));
        }
    }

    // ---- mayReadHandles ----

    @Test
    void unknownProjectionFallsBackToAllPropertiesForHandleTracking() {
        assertFalse(BatchProjection.mayReadHandles(longDocBean, List.of("id")));
        assertTrue(BatchProjection.mayReadHandles(longDocBean, List.of("id", "payload_alias")));
        assertFalse(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(Count.class), List.of("total_alias")));
    }

    @Test
    void mayReadHandlesRecognizesDbTypeStreamsAndContainers() {
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class), List.of("body")));
        assertFalse(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class), List.of("id")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobOptionalStreamBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobOptionalStreamBean.class), List.of("data")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobListBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobListBean.class), List.of("blobs")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobArrayBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobArrayBean.class), List.of("blobs")));

        final BeanInfo plainInfo = ParserUtil.getBeanInfo(PlainStreamAndMaterializedClobBean.class);
        assertFalse(BatchProjection.mayReadHandles(plainInfo));
        assertFalse(BatchProjection.mayReadHandles(plainInfo, List.of("reader", "stream", "text")));
    }

    @Test
    void getObjectCursorsInSuperinterfacePropertiesAreTrackedAndClosedOnDiscard() throws SQLException {
        for (final Class<?> type : List.of(CloseableRow.class, WrapperRow.class)) {
            final BeanInfo info = ParserUtil.getBeanInfo(type);
            assertTrue(BatchProjection.mayReadHandles(info));
            assertTrue(BatchProjection.mayReadHandles(info, List.of("id", "value")));
            assertFalse(BatchProjection.mayReadHandles(info, List.of("id")));
            final ResultSet rs = mock(ResultSet.class);
            final ResultSet cursor = mock(ResultSet.class);
            when(rs.getObject(2)).thenReturn(cursor);
            try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") }, new BatchProjection.Handles());
                 var pending = new BatchProjection.Handles()) {
                final Object row = Jdbc.BiRowMapper.to(type).apply(rs, List.of("id", "value"));
                assertSame(cursor, info.getPropInfo("value").getPropValue(row));
                pending.capture(scope, List.of(row));
                pending.deliver(List.of());
            }
            verify(cursor).close();
        }
    }

    // ---- Handles (use, capture, deliver, close) ----

    @ParameterizedTest
    @ValueSource(strings = { "retained", "discarded", "aborted", "borrowed", "ordinary" })
    void temporaryHandlesFollowConversionOwnershipIndependentlyOfDelivery(final String mode) throws SQLException {
        final Clob text = mock(Clob.class);
        final Blob binary = mock(Blob.class);
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array numbers = mock(java.sql.Array.class);
        when(text.length()).thenReturn(3L);
        when(text.getSubString(1, 3)).thenReturn("abc");
        when(binary.length()).thenReturn(2L);
        when(binary.getBytes(1, 2)).thenReturn(new byte[] { 1, 2 });
        when(xml.getString()).thenReturn("<x/>");
        when(numbers.getArray()).thenReturn(new Integer[] { 1, 2 });
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getClob(1)).thenReturn(text);
        when(rs.getBlob(2)).thenReturn(binary);
        when(rs.getSQLXML(3)).thenReturn(xml);
        when(rs.getArray(4)).thenReturn(numbers);
        final boolean borrowed = mode.equals("borrowed");
        final var builder = Jdbc.BiRowMapper.builder();
        if (borrowed) {
            builder.get("code", (r, i) -> text).get("payload", (r, i) -> binary).get("xml", (r, i) -> xml).get("numbers", (r, i) -> numbers);
        } else {
            builder.get("code", Jdbc.ColumnGetter.GET_CLOB)
                    .get("payload", Jdbc.ColumnGetter.GET_BLOB)
                    .getObject("xml", SQLXML.class)
                    .getObject("numbers", java.sql.Array.class);
        }
        final BeanInfo info = ParserUtil.getBeanInfo(Materialized.class);
        try (var scope = mode.equals("ordinary") ? null
                : new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("code") }, new BatchProjection.Handles());
             var pending = new BatchProjection.Handles()) {
            final Materialized row = builder.to(Materialized.class).apply(rs, List.of("code", "payload", "xml", "numbers"));
            assertEquals("abc", row.code());
            assertArrayEquals(new byte[] { 1, 2 }, row.payload());
            assertEquals("<x/>", row.xml());
            assertEquals("[1, 2]", row.numbers());
            if (scope != null) {
                assertArrayEquals(new Object[] { "abc" }, scope.idOf(row));
                pending.capture(scope, List.of(row));
                if (!mode.equals("aborted")) {
                    pending.deliver(mode.equals("retained") ? List.of(row) : List.of());
                }
            }
        }
        final var calls = borrowed ? never() : times(1);
        verify(text, calls).free();
        verify(binary, calls).free();
        verify(xml, calls).free();
        verify(numbers, calls).free();
    }

    @Test
    void failedConversionReleasesTheTemporaryHandleAndPreservesTheReadFailure() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Blob blob = mock(Blob.class);
        when(rs.getBlob(2)).thenReturn(blob);
        final SQLException read = new SQLException("read");
        final SQLException free = new SQLException("free");
        when(blob.length()).thenThrow(read);
        doThrow(free).when(blob).free();
        final var mapper = Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).to(Materialized.class);
        assertSame(read, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("code", "payload"))));
        assertArrayEquals(new Throwable[] { free }, read.getSuppressed());
        verify(blob).free();
    }

    @Test
    void failedSqlXmlIdConversionStillReleasesOnlyOwnedInputs() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(Materialized.class);
        for (final boolean borrowed : new boolean[] { false, true }) {
            final ResultSet rs = mock(ResultSet.class);
            final SQLXML xml = mock(SQLXML.class);
            final SQLException read = new SQLException("read XML");
            final SQLException free = new SQLException("free XML");
            when(rs.getSQLXML(1)).thenReturn(xml);
            when(xml.getString()).thenThrow(read);
            doThrow(free).when(xml).free();
            final var builder = Jdbc.BiRowMapper.builder();
            if (borrowed) {
                builder.get("code", (r, i) -> xml);
            } else {
                builder.getObject("code", SQLXML.class);
            }
            try (var scope = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("code") }, new BatchProjection.Handles())) {
                final var mapper = builder.to(Materialized.class);
                final RuntimeException failure = assertThrows(RuntimeException.class, () -> mapper.apply(rs, List.of("code")));
                assertSame(read, failure.getCause());
                assertArrayEquals(borrowed ? new Throwable[0] : new Throwable[] { free }, failure.getSuppressed());
            }
            verify(xml, borrowed ? never() : times(1)).free();
        }
    }

    @Test
    void handlesUseReleasesAfterAFailedReadAndPrefersAVmError() throws SQLException {
        for (final boolean vmError : new boolean[] { false, true }) {
            final BeanInfo docBean = ParserUtil.getBeanInfo(Document.class);
            final Blob blob = mock(Blob.class);
            final Throwable releaseFailure = vmError ? new InternalError("release") : new SQLException("release");
            doThrow(releaseFailure).when(blob).free();
            final SQLException readFailure = new SQLException("read");

            final Throwable thrown = assertThrows(Throwable.class, () -> BatchProjection.Handles.use(handles -> {
                try (var scope = new BatchProjection(mock(ItemDao.class), docBean, new PropInfo[] { docBean.getPropInfo("id") }, handles)) {
                    final BatchProjection.Row row = BatchProjection.beginRow(docBean, new PropInfo[] { docBean.getPropInfo("content") }, null);
                    row.read(0, blob);
                    final Document doc = new Document("a", blob);
                    row.finish(doc);
                    handles.capture(scope, List.of(doc));
                }
                throw readFailure;
            }));

            assertSame(vmError ? releaseFailure : readFailure, thrown);
            verify(blob, times(1)).free();
        }
    }

    @Test
    void handlesCaptureRejectsNullRowsList() {
        final BatchProjection.Handles handles = new BatchProjection.Handles();
        assertThrows(NullPointerException.class, () -> handles.capture(null, null));
    }

    @Test
    void discardedRowsReleaseOnlyOwnedHandlesThatNoReturnedRowUses() throws SQLException {
        final Blob shared = mock(Blob.class);
        final Blob discarded = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final Blob unrelated = mock(Blob.class);
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final List<String> labels = List.of("id", "content");
        final List<Blob> blobs = List.of(shared, discarded, discarded, borrowed, shared, unrelated);
        final var owned = Jdbc.BiRowMapper.builder().get("content", Jdbc.ColumnGetter.owned((rs, i) -> blobs.get(rs.getInt(i)))).to(Document.class);
        final var lent = Jdbc.BiRowMapper.builder().get("content", (rs, i) -> borrowed).to(Document.class);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:projection_handles");
             var stmt = connection.createStatement();
             var pending = new BatchProjection.Handles()) {
            Document delivered = null;
            for (int i = 0; i < blobs.size(); i++) {
                final BatchProjection projection = new BatchProjection(dao, info, new PropInfo[] { info.getPropInfo("id") }, new BatchProjection.Handles());
                final Document document;
                try (projection;
                     var rs = stmt.executeQuery("SELECT 'a', " + i)) {
                    assertTrue(rs.next());
                    document = (i == 3 ? lent : owned).apply(rs, labels);
                }
                if (i < 5) {
                    pending.capture(projection, List.of(document));
                }
                if (i == 4) {
                    delivered = document;
                }
            }
            pending.deliver(List.of(delivered));
        }
        verify(discarded).free();
        verify(shared, never()).free();
        verify(borrowed, never()).free();
        verify(unrelated, never()).free();
    }

    @Test
    void handlesDeliverRetainsMovedHandlesInCloseableStreamAndHolderContainers() throws SQLException, IOException {
        final BeanInfo info = ParserUtil.getBeanInfo(MovedHandlesBean.class);
        final PropInfo idProp = info.getPropInfo("id");
        final PropInfo originalProp = info.getPropInfo("original");

        final Reader retainedReader = mock(Reader.class);
        final InputStream retainedStream = mock(InputStream.class);
        final Closeable retainedCloseable = mock(Closeable.class);
        final Blob retainedOptionalBlob = mock(Blob.class);
        final Blob discardedBlob = mock(Blob.class);

        final MovedHandlesBean kept = new MovedHandlesBean();
        kept.id = 1L;
        kept.closeable = retainedCloseable;
        kept.readers = List.of(retainedReader);
        kept.streams = new InputStream[] { retainedStream };
        kept.optionalBlobs = List.of(Optional.of(retainedOptionalBlob));

        final MovedHandlesBean dropped = new MovedHandlesBean();
        dropped.id = 2L;
        dropped.original = discardedBlob;

        final BatchProjection.Handles handles = new BatchProjection.Handles();
        try (BatchProjection scope = new BatchProjection(dao, info, new PropInfo[] { idProp }, new BatchProjection.Handles())) {
            final PropInfo[] layout = { idProp, originalProp };
            final BatchProjection.Row r1 = BatchProjection.beginRow(info, layout, null);
            assertNotNull(r1);
            r1.read(0, 1L);
            r1.handle(originalProp, retainedCloseable, true, false);
            r1.handle(originalProp, retainedReader, true, false);
            r1.handle(originalProp, retainedStream, true, false);
            r1.handle(originalProp, retainedOptionalBlob, true, false);
            r1.finish(kept);

            final BatchProjection.Row r2 = BatchProjection.beginRow(info, layout, null);
            assertNotNull(r2);
            r2.read(0, 2L);
            r2.read(1, discardedBlob);
            r2.finish(dropped);

            handles.capture(scope, List.of(kept, dropped));
        }

        handles.deliver(List.of(kept));

        verify(retainedCloseable, never()).close();
        verify(retainedReader, never()).close();
        verify(retainedStream, never()).close();
        verify(retainedOptionalBlob, never()).free();
        verify(discardedBlob, times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void deliveryReleasesALocatorOnlyWhenItCanVerifyThatTheRowDroppedIt(final boolean readable) throws SQLException {
        final Blob locator = mock(Blob.class);
        final LongDocument doc = new LongDocument(1L, locator);
        final List<LongDocument> delivered = new AbstractList<>() {
            @Override
            public LongDocument get(final int index) {
                if (!readable) {
                    throw new IllegalStateException("delivery view unavailable");
                }
                return new LongDocument(doc.id(), null);
            }

            @Override
            public int size() {
                return 1;
            }
        };
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.handle(longDocContent, locator, true, false);
            row.finish(doc);
            handles.capture(scope, List.of(doc));
            handles.deliver(delivered, true);
        }
        verify(locator, readable ? times(1) : never()).free();
    }

    @Test
    void failureReleasesPendingHandlesWithoutTakingOwnershipOfReplacementValues() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final PropInfo[] fields = { info.getPropInfo("id"), info.getPropInfo("content") };
        final Blob replacement = mock(Blob.class);
        final Blob retained = mock(Blob.class);
        final Blob discarded = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final SQLException failure = new SQLException("free failed");
        doThrow(failure).when(discarded).free();
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { fields[0] }, new BatchProjection.Handles());
             var pending = new BatchProjection.Handles()) {
            for (final Blob locator : List.of(retained, discarded, borrowed)) {
                final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
                final Document document = new Document("a", locator);
                row.read(0, document.id());
                row.read(1, locator, locator == borrowed ? (rs, i) -> borrowed : null);
                row.finish(document);
                pending.capture(scope, List.of(document));
            }
            // A failure to free the duplicate prevents delivery of both replacement records.
            assertSame(failure, assertThrows(SQLException.class, () -> pending.deliver(List.of(new Document("a", retained), new Document("b", replacement)))));
        }
        verify(retained).free();
        verify(discarded).free();
        verify(replacement, never()).free();
        verify(borrowed, never()).free();
    }

    @Test
    void abandoningABatchReleasesCompletedRowsOnce() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(Document.class);
        final PropInfo[] fields = { info.getPropInfo("id"), info.getPropInfo("content") };
        final Document document = new Document("a", mock(Blob.class));
        try (var scope = new BatchProjection(dao, info, new PropInfo[] { fields[0] }, new BatchProjection.Handles());
             var pending = new BatchProjection.Handles()) {
            final BatchProjection.Row row = BatchProjection.beginRow(info, fields, null);
            row.read(0, document.id());
            row.read(1, document.content());
            row.finish(document);
            pending.capture(scope, List.of(document, document));
            // A later list call failed, so no rows are delivered.
        }
        verify(document.content()).free();
    }

    // ---- close ----

    @Test
    void repeatedOutOfOrderAndCrossThreadCloseCannotDisplaceAnotherScope() {
        final ItemDao other = mock(ItemDao.class);
        try (var outer = new BatchProjection(dao, bean, ids, new BatchProjection.Handles())) {
            final BatchProjection inner = new BatchProjection(other, bean, ids, new BatchProjection.Handles());
            try (inner) {
                assertThrows(IllegalStateException.class, outer::close);
                CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class, inner::close)).join();
                assertTrue(BatchProjection.isReading(other));
                assertTrue(BatchProjection.isReading(dao));
            }
            try (var next = new BatchProjection(other, bean, ids, new BatchProjection.Handles())) {
                inner.close();
                assertTrue(BatchProjection.isReading(other));
            }
            assertFalse(BatchProjection.isReading(other));
        }
        assertFalse(BatchProjection.isReading(dao));
    }

    @Test
    void failureRestoresTheOuterScopeAndDoesNotAffectOtherThreads() {
        final ItemDao other = mock(ItemDao.class);
        try (var outer = new BatchProjection(dao, bean, ids, new BatchProjection.Handles())) {
            assertThrows(SQLException.class, () -> {
                try (var inner = new BatchProjection(other, bean, ids, new BatchProjection.Handles())) {
                    assertTrue(BatchProjection.isReading(dao));
                    assertTrue(BatchProjection.isReading(other));
                    assertFalse(CompletableFuture.supplyAsync(() -> BatchProjection.isReading(dao)).join());
                    throw new SQLException("failed mapping");
                }
            });
            assertFalse(BatchProjection.isReading(other));
            assertTrue(BatchProjection.isReading(dao));
        }
        assertFalse(BatchProjection.isReading(dao));
    }

    // ---- beginRow, ReadScope & Row ----

    @Test
    void idLessProjectionStillTracksAndFreesHandles() throws SQLException {
        final BeanInfo docBean = ParserUtil.getBeanInfo(Document.class);
        final PropInfo idProp = docBean.getPropInfo("id");
        final PropInfo contentProp = docBean.getPropInfo("content");
        final Blob blob = mock(Blob.class);
        final Document doc = new Document(null, blob);

        final BatchProjection scope = new BatchProjection(dao, docBean, new PropInfo[] { idProp }, new BatchProjection.Handles());
        try (BatchProjection.Handles handles = new BatchProjection.Handles()) {
            try (scope) {
                final BatchProjection.Row row = BatchProjection.beginRow(docBean, new PropInfo[] { contentProp }, null);
                assertNotNull(row);
                assertSame(blob, row.read(0, blob));
                row.finish(doc);
                handles.capture(scope, List.of(doc));
            }
            assertNull(scope.idOf(doc));
        }

        verify(blob, times(1)).free();
    }

    @Test
    void nestedCollectionFailureReleasesOnlyItsOwnRowsAndRestoresTheParentCursor() throws SQLException {
        final ResultSet parent = mock(ResultSet.class);
        final ResultSet child = mock(ResultSet.class);
        final Blob discarded = mock(Blob.class);
        final Blob delivered = mock(Blob.class);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.ReadScope outer = BatchProjection.beginRead(parent);
            assertNull(BatchProjection.beginCollection(parent));
            final BatchProjection.ReadScope inner = BatchProjection.beginCollection(child);
            assertNotNull(inner);
            final BatchProjection.Row incomplete = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            incomplete.read(0, discarded);
            incomplete.abort(null);
            inner.finish(new SQLException("failed to read the next column"));
            inner.finish(null);
            assertNull(BatchProjection.beginCollection(parent));

            final BatchProjection.Row valid = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            final LongDocument result = new LongDocument(5L, (Blob) valid.read(0, delivered));
            valid.finish(result);
            outer.finish(null);
            handles.capture(scope, List.of(result));
            handles.deliver(List.of(result));
        }

        verify(discarded).free();
        verify(delivered, never()).free();
        assertNull(BatchProjection.beginCollection(parent));
    }

    @Test
    void abortedDirectMapperReleasesOnlyHandlesStillOwnedByTheRow() throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final Blob transferred = mock(Blob.class);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.handle(longDocContent, owned, true, false);
            row.handle(longDocContent, borrowed, false, true);
            row.handle(longDocContent, transferred, true, false);
            row.untrack(transferred);
            row.abort(null);
            row.abort(null);
            verify(owned, never()).free();
        }

        verify(owned).free();
        verify(borrowed, never()).free();
        verify(transferred, never()).free();
    }

    // ---- Refresh, batchRefresh, batchGet & nested ReadScope handle ownership ----

    @Table(name = "bp_blob_entity")
    public static class RefreshBlobEntity {
        @Id
        public long id;
        public String name;
        public Blob payload;
    }

    public interface RefreshBlobDao extends CrudDao<RefreshBlobEntity, Long, RefreshBlobDao> {
    }

    private static final List<String> DIRECT_LABELS = List.of("id", "payload", "name");

    private static DataSource mockRefreshBlobDataSource(final Blob blob1, final boolean failOnSecondNext, final boolean failMidRow, final boolean duplicateRow)
            throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);

        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("H2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(3);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("payload");
        when(rsmd.getColumnLabel(3)).thenReturn("name");
        when(rs.getLong(1)).thenReturn(1L);
        when(rs.getBlob(2)).thenReturn(blob1);
        if (failMidRow) {
            when(rs.getString(3)).thenThrow(new SQLException("mid-row column boom"));
        } else {
            when(rs.getString(3)).thenReturn("updated");
        }

        if (failOnSecondNext) {
            when(rs.next()).thenReturn(true).thenThrow(new SQLException("second next boom"));
        } else if (duplicateRow) {
            when(rs.next()).thenReturn(true, true, false);
        } else {
            when(rs.next()).thenReturn(true, false);
        }
        return ds;
    }

    private static RefreshBlobDao directRefreshDao() {
        final RefreshBlobDao dao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    private static RefreshBlobEntity refreshBlobTarget() {
        final RefreshBlobEntity target = new RefreshBlobEntity();
        target.id = 1L;
        return target;
    }

    private static ResultSet directRefreshRows(final Blob blob, final boolean fail) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn(1L);
        when(rs.getBlob(2)).thenReturn(blob);
        if (fail) {
            when(rs.getString(3)).thenThrow(new SQLException("partial row"));
        }
        return rs;
    }

    @Test
    @SuppressWarnings("deprecation")
    void refreshAndBatchRefreshFreeUnrequestedHandlesFetchedByOverride() throws SQLException {
        final Blob extraSingleBlob = mock(Blob.class);
        final DataSource ds1 = mockRefreshBlobDataSource(extraSingleBlob, false, false, false);
        final RefreshBlobDao realDao1 = JdbcUtil.createDao(RefreshBlobDao.class, ds1);
        final RefreshBlobDao spyDao1 = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(spyDao1).targetEntityClass();
        doReturn(ds1).when(spyDao1).dataSource();
        doAnswer(inv -> realDao1.getOrNull(inv.getArgument(0), List.of("id", "payload", "name"))).when(spyDao1).getOrNull(any(Long.class), anyCollection());

        final RefreshBlobEntity target1 = new RefreshBlobEntity();
        target1.id = 1L;
        target1.name = "old";
        assertTrue(spyDao1.refresh(target1, List.of("name")));
        assertEquals("updated", target1.name);
        assertNull(target1.payload);
        verify(extraSingleBlob, times(1)).free();

        final Blob extraBatchBlob = mock(Blob.class);
        final DataSource ds2 = mockRefreshBlobDataSource(extraBatchBlob, false, false, false);
        final RefreshBlobDao realDao2 = JdbcUtil.createDao(RefreshBlobDao.class, ds2);
        final RefreshBlobDao spyDao2 = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(spyDao2).targetEntityClass();
        doReturn(ds2).when(spyDao2).dataSource();
        doAnswer(inv -> realDao2.list(List.of("id", "payload", "name"), inv.getArgument(1))).when(spyDao2)
                .list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity target2 = new RefreshBlobEntity();
        target2.id = 1L;
        target2.name = "old";
        assertEquals(1, spyDao2.batchRefresh(List.of(target2), List.of("name"), 10));
        assertEquals("updated", target2.name);
        assertNull(target2.payload);
        verify(extraBatchBlob, times(1)).free();
    }

    @Test
    void batchGetRefreshAndBatchRefreshFreeHandlesOnMidCursorAndMidRowFailure() throws SQLException {
        final Blob batchRefreshBlob = mock(Blob.class);
        final RefreshBlobDao dao1 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(batchRefreshBlob, true, false, false));
        final RefreshBlobEntity e1 = new RefreshBlobEntity();
        e1.id = 1L;
        final RefreshBlobEntity e2 = new RefreshBlobEntity();
        e2.id = 2L;
        assertThrows(SQLException.class, () -> dao1.batchRefresh(List.of(e1, e2), List.of("name", "payload"), 10));
        verify(batchRefreshBlob, times(1)).free();

        final Blob batchGetBlob = mock(Blob.class);
        final RefreshBlobDao dao2 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(batchGetBlob, true, false, false));
        assertThrows(SQLException.class, () -> dao2.batchGet(List.of(1L, 2L), List.of("id", "name", "payload"), 10));
        verify(batchGetBlob, times(1)).free();

        final Blob refreshDupBlob = mock(Blob.class);
        final RefreshBlobDao dao3 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(refreshDupBlob, false, false, true));
        final RefreshBlobEntity e3 = new RefreshBlobEntity();
        e3.id = 1L;
        assertThrows(DuplicateResultException.class, () -> dao3.refresh(e3, List.of("name", "payload")));
        verify(refreshDupBlob, times(1)).free();

        final Blob midRowBlob = mock(Blob.class);
        final RefreshBlobDao dao4 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(midRowBlob, false, true, false));
        final RefreshBlobEntity e4 = new RefreshBlobEntity();
        e4.id = 1L;
        assertThrows(SQLException.class, () -> dao4.batchRefresh(List.of(e4), List.of("name", "payload"), 10));
        verify(midRowBlob, times(1)).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    void nestedRefreshSuccessDoesNotHaveDeliveredBlobFreedWhenEnclosingBatchRefreshFails() throws SQLException {
        final Blob innerBlob = mock(Blob.class);
        final Blob outerBlob = mock(Blob.class);
        final DataSource innerDs = mockRefreshBlobDataSource(innerBlob, false, false, false);
        final DataSource outerDs = mockRefreshBlobDataSource(outerBlob, true, false, false);
        final RefreshBlobDao innerDao = JdbcUtil.createDao(RefreshBlobDao.class, innerDs);
        final RefreshBlobDao outerRealDao = JdbcUtil.createDao(RefreshBlobDao.class, outerDs);

        final RefreshBlobEntity innerTarget = new RefreshBlobEntity();
        innerTarget.id = 1L;

        final RefreshBlobDao outerSpyDao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(outerSpyDao).targetEntityClass();
        doReturn(outerDs).when(outerSpyDao).dataSource();
        doAnswer(inv -> {
            assertTrue(innerDao.refresh(innerTarget, List.of("payload")));
            final Collection<String> sel = inv.getArgument(0);
            final Condition cond = inv.getArgument(1);
            return outerRealDao.list(sel, cond);
        }).when(outerSpyDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity outerTarget = new RefreshBlobEntity();
        outerTarget.id = 1L;
        assertThrows(SQLException.class, () -> outerSpyDao.batchRefresh(List.of(outerTarget), List.of("name", "payload"), 10));

        assertSame(innerBlob, innerTarget.payload);
        verify(innerBlob, never()).free();
        verify(outerBlob, times(1)).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    void simultaneousNestedAndEnclosingBatchFailuresFreeBlobOnlyOnce() throws SQLException {
        final Blob innerBlob = mock(Blob.class);
        final DataSource innerDs = mockRefreshBlobDataSource(innerBlob, false, false, true);
        final RefreshBlobDao innerDao = JdbcUtil.createDao(RefreshBlobDao.class, innerDs);

        final RefreshBlobDao outerSpyDao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(outerSpyDao).targetEntityClass();
        doReturn(innerDs).when(outerSpyDao).dataSource();
        doAnswer(inv -> {
            final RefreshBlobEntity nestedTarget = new RefreshBlobEntity();
            nestedTarget.id = 1L;
            innerDao.refresh(nestedTarget, List.of("name", "payload"));
            return List.of();
        }).when(outerSpyDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity outerTarget = new RefreshBlobEntity();
        outerTarget.id = 1L;
        assertThrows(DuplicateResultException.class, () -> outerSpyDao.batchRefresh(List.of(outerTarget), List.of("name", "payload"), 10));

        verify(innerBlob, times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "partial", "refresh", "batchRefresh", "batchGet", "nested" })
    @SuppressWarnings("deprecation")
    void directMapperFailureReleasesOwnedHandlesOnce(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rs = directRefreshRows(blob, "partial".equals(mode));
        final RefreshBlobDao dao = directRefreshDao();
        final RefreshBlobEntity target = refreshBlobTarget();
        final BiRowMapper<RefreshBlobEntity> mapper = BiRowMapper.to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            mapper.apply(rs, DIRECT_LABELS);
            throw new SQLException("override failed");
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());
        doAnswer(inv -> {
            if ("nested".equals(mode)) {
                dao.refresh(target, DIRECT_LABELS);
            } else {
                mapper.apply(rs, DIRECT_LABELS);
            }
            throw new SQLException("override failed");
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final SQLException failure = assertThrows(SQLException.class, () -> {
            switch (mode) {
                case "partial", "refresh" -> dao.refresh(target, DIRECT_LABELS);
                case "batchGet" -> dao.batchGet(List.of(1L), DIRECT_LABELS, 1);
                default -> dao.batchRefresh(List.of(target), DIRECT_LABELS, 1);
            }
        });
        assertEquals("partial".equals(mode) ? "partial row" : "override failed", failure.getMessage());
        verify(blob).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    @SuppressWarnings("deprecation")
    void independentCollectorInsideBatchQuery(final boolean nestedFailure) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet nestedRows = directRefreshRows(blob, nestedFailure);
        final Blob outerBlob = mock(Blob.class);
        final DataSource ds = mockRefreshBlobDataSource(outerBlob, false, false, false);
        final RefreshBlobDao outer = directRefreshDao();
        final RefreshBlobDao inner = directRefreshDao();
        final RefreshBlobEntity target = refreshBlobTarget();
        final AtomicReference<RefreshBlobEntity> delivered = new AtomicReference<>();
        final BiResultExtractor<List<RefreshBlobEntity>> extractor = BiResultExtractor.toList(RefreshBlobEntity.class);
        doAnswer(inv -> extractor.apply(nestedRows, DIRECT_LABELS).getFirst()).when(inner).getOrNull(ArgumentMatchers.anyLong(), anyCollection());
        doAnswer(inv -> JdbcUtil.prepareQuery(ds, "SELECT id FROM bp_blob_entity").query((ResultExtractor<List<RefreshBlobEntity>>) rs -> {
            if (nestedFailure) {
                inner.refresh(target, DIRECT_LABELS);
            } else {
                delivered.set(extractor.apply(nestedRows, DIRECT_LABELS).getFirst());
            }
            assertTrue(rs.next());
            BiRowMapper.to(RefreshBlobEntity.class).apply(rs, DIRECT_LABELS);
            throw new SQLException("outer read");
        })).when(outer).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final SQLException failure = assertThrows(SQLException.class, () -> outer.batchRefresh(List.of(target), DIRECT_LABELS, 1));
        if (nestedFailure) {
            assertEquals("partial row", failure.getMessage());
            verify(blob).free();
        } else {
            assertEquals("outer read", failure.getMessage());
            assertSame(blob, delivered.get().payload);
            verify(blob, never()).free();
            verify(outerBlob).free();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void failedOverrideDoesNotReclaimStreamRowsOrBorrowedHandles() throws SQLException {
        final Blob streamed = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final ResultSet streamRows = directRefreshRows(streamed, false);
        final ResultSet direct = directRefreshRows(borrowed, false);
        final RefreshBlobDao dao = directRefreshDao();
        final AtomicReference<RefreshBlobEntity> delivered = new AtomicReference<>();
        final BiRowMapper<RefreshBlobEntity> ownedMapper = BiRowMapper.to(RefreshBlobEntity.class);
        final BiRowMapper<RefreshBlobEntity> borrowingMapper = BiRowMapper.builder().get("payload", (rs, i) -> borrowed).to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            try (Stream<RefreshBlobEntity> rows = JdbcUtil.stream(streamRows, rs -> ownedMapper.apply(rs, DIRECT_LABELS))) {
                delivered.set(Stream.iteratorWithoutCloseWarning(rows).next());
            }
            assertSame(borrowed, borrowingMapper.apply(direct, DIRECT_LABELS).payload);
            throw new SQLException("override failed");
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());

        assertEquals("override failed", assertThrows(SQLException.class, () -> dao.refresh(refreshBlobTarget(), DIRECT_LABELS)).getMessage());
        assertSame(streamed, delivered.get().payload);
        verify(streamed, never()).free();
        verify(borrowed, never()).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    void retriedDirectMappingRetainsSharedLocator() throws SQLException {
        final Blob shared = mock(Blob.class);
        final RefreshBlobDao dao = directRefreshDao();
        final RefreshBlobEntity target = refreshBlobTarget();
        final BiRowMapper<RefreshBlobEntity> mapper = BiRowMapper.to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            assertThrows(SQLException.class, () -> mapper.apply(directRefreshRows(shared, true), DIRECT_LABELS));
            return mapper.apply(directRefreshRows(shared, false), DIRECT_LABELS);
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());

        assertTrue(dao.refresh(target, DIRECT_LABELS));
        assertSame(shared, target.payload);
        verify(shared, never()).free();
    }

    // ---- Additional coverage for containsRows, handle ownership, pendingDelivery, deliverBatch, resolve, rawJson & Row edges ----

    public static final class RowSetHolderBean {
        @Id
        public Long id;
        public RowSet rowSet;
    }

    public static final class NonHandleCollectionWithBlobDbTypeBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public List<String> names;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public String[] tags;
    }

    public static final class OptionalBlobBean {
        @Id
        public Long id;
        public Optional<Blob> optionalBlob;
    }

    public static final class NonRawJsonXmlIdBean {
        @Id
        @JsonXmlField(isJsonRawValue = false)
        public String id;
    }

    public static final class MethodOnlyIdBean {
        private String backing;

        public String getVirtualId() {
            return backing;
        }

        public void setVirtualId(final String virtualId) {
            backing = virtualId;
        }
    }

    public record TwoObjectIds(@Id Object first, @Id Object second) {
    }

    public static final class StringContainerAndBlobBean {
        @Id
        public Long id;
        public Blob blob;
        public List<String> labels;
        public String[] tags;
    }

    @Test
    void containsRowsInspectsTripleLeftMiddleAndRightComponents() {
        final LongDocument doc = new LongDocument(1L, null);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            assertTrue(BatchProjection.containsRows(Triple.of(doc, "middle", "right")));
            assertTrue(BatchProjection.containsRows(Triple.of("left", doc, "right")));
            assertTrue(BatchProjection.containsRows(Triple.of("left", "middle", doc)));
            assertFalse(BatchProjection.containsRows(Triple.of("left", "middle", "right")));
        }
    }

    @Test
    void mayReadHandlesAndOwnsHandleCoverRowSetSubtypeNonHandleCollectionsAndBoundInputs() {
        // ResultSet.class.isAssignableFrom(RowSet.class) is true while RowSet.class.isAssignableFrom(ResultSet.class) is false.
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(RowSetHolderBean.class)));

        // Collection/array properties with Blob dbType but String element type cannot hold handles or streams.
        final BeanInfo nonHandleColl = ParserUtil.getBeanInfo(NonHandleCollectionWithBlobDbTypeBean.class);
        assertFalse(BatchProjection.mayReadHandles(nonHandleColl));
        assertFalse(BatchProjection.mayReadHandles(nonHandleColl, List.of("names", "tags")));

        // ownsHandle checks ownsHandles(property) when getter is null and rejects bound current inputs.
        final PropInfo idProp = longDocBean.getPropInfo("id");
        final Blob blob = mock(Blob.class);
        assertFalse(BatchProjection.ownsHandle(idProp, null, blob));
        assertTrue(BatchProjection.ownsHandle(longDocContent, null, blob));

        final Object previous = DaoImpl.BoundInputs.enter(new Object[0]);
        try {
            DaoImpl.BoundInputs.observe(blob);
            assertFalse(BatchProjection.ownsHandle(longDocContent, null, blob));
            assertFalse(BatchProjection.ownsHandle(longDocContent, Jdbc.ColumnGetter.GET_BLOB, blob));
        } finally {
            DaoImpl.BoundInputs.restore(previous);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void pendingDeliveryAndDeliverBatchHandleMixedListsSingleRowsEmptyResultsAndBorrowedHandles() throws Exception {
        final Blob ownedA = mock(Blob.class);
        final Blob ownedB = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final LongDocument docWithHandle = new LongDocument(1L, ownedA);
        final LongDocument docWithoutHandle = new LongDocument(2L, null);

        // 1. pendingDelivery with active scope: mixed list (with and without handle), single row with handle, and single row without handle.
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.read(0, ownedA);
            row.finish(docWithHandle);

            assertNull(BatchProjection.pendingDelivery(docWithoutHandle));
            assertNull(BatchProjection.pendingDelivery(List.of(docWithoutHandle)));
            assertNotNull(BatchProjection.pendingDelivery(docWithHandle));

            final Runnable mixedCleanup = BatchProjection.pendingDelivery(List.of(docWithoutHandle, docWithHandle));
            assertNotNull(mixedCleanup);
            mixedCleanup.run();
        }
        verify(ownedA, times(1)).free();

        // 2. deliverBatch when cleanup == null, when rows is empty, and when rows has owned or borrowed handles.
        try (var handles = new BatchProjection.Handles()) {
            final List<LongDocument> untouched = List.of(docWithoutHandle);
            assertSame(untouched, handles.deliverBatch(untouched));
        }

        final Blob discardedInEmptyDeliver = mock(Blob.class);
        final LongDocument dropped = new LongDocument(3L, discardedInEmptyDeliver);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.read(0, discardedInEmptyDeliver);
            row.finish(dropped);
            handles.capture(scope, List.of(dropped));
            final List<LongDocument> empty = List.of();
            assertSame(empty, handles.deliverBatch(empty));
        }
        verify(discardedInEmptyDeliver, times(1)).free();

        // 3. deliverBatch returning HandleRows with owned handles -> pendingDelivery releases them on failure.
        final List<LongDocument> deliveredOwned;
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.read(0, ownedB);
            row.finish(new LongDocument(4L, ownedB));
            handles.capture(scope, List.of(new LongDocument(4L, ownedB)));
            // Capture the exact mapped row identity so HandleRows records ownedB.
            final LongDocument mapped = new LongDocument(4L, ownedB);
            final BatchProjection.Row row2 = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row2.read(0, ownedB);
            row2.finish(mapped);
            handles.capture(scope, List.of(mapped));
            deliveredOwned = handles.deliverBatch(List.of(mapped));
        }
        final Runnable handleRowsCleanup = BatchProjection.pendingDelivery(deliveredOwned);
        assertNotNull(handleRowsCleanup);
        handleRowsCleanup.run();
        verify(ownedB, times(1)).free();

        // 4. deliverBatch with only borrowed handles produces HandleRows whose owned list is empty -> pendingDelivery returns null.
        final List<LongDocument> deliveredBorrowed;
        final LongDocument borrowedDoc = new LongDocument(5L, borrowed);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, longDocBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(longDocBean, new PropInfo[] { longDocContent }, null);
            row.handle(longDocContent, borrowed, false, true);
            row.finish(borrowedDoc);
            handles.capture(scope, List.of(borrowedDoc));
            deliveredBorrowed = handles.deliverBatch(List.of(borrowedDoc));
        }
        assertNull(BatchProjection.pendingDelivery(deliveredBorrowed));
        verify(borrowed, never()).free();

        // 5. Deserialized HandleRows has transient owned == null -> pendingDelivery safely returns null.
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(new BatchProjection.HandleRows<>(List.of("x")));
        }
        final Object deserialized;
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            deserialized = ois.readObject();
        }
        assertNull(BatchProjection.pendingDelivery(deserialized));
    }

    @Test
    void deliverHandlesNullRowAndNonHandleCollectionsOnBean() throws SQLException {
        final BeanInfo info = ParserUtil.getBeanInfo(StringContainerAndBlobBean.class);
        final PropInfo blobProp = info.getPropInfo("blob");
        final Blob discarded = mock(Blob.class);
        final StringContainerAndBlobBean row = new StringContainerAndBlobBean();
        row.id = 1L;
        row.blob = discarded;
        row.labels = List.of("a");
        row.tags = new String[] { "b" };

        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, info, new PropInfo[0], handles)) {
            final BatchProjection.Row r = BatchProjection.beginRow(info, new PropInfo[] { blobProp }, null);
            r.read(0, discarded);
            r.finish(row);
            handles.capture(scope, List.of(row));
            handles.deliver(Arrays.asList((StringContainerAndBlobBean) null), true);
        }
        verify(discarded, times(1)).free();
    }

    @Test
    void beginRowResolveAndRowFinishCoverNestedScopeMismatchNestedPathsStreamFallbackAndRowEdges() throws SQLException {
        final BeanInfo streamBean = ParserUtil.getBeanInfo(PlainStreamAndMaterializedClobBean.class);
        final PropInfo readerProp = streamBean.getPropInfo("reader");
        final BeanInfo optBlobBean = ParserUtil.getBeanInfo(OptionalBlobBean.class);
        final PropInfo optBlobProp = optBlobBean.getPropInfo("optionalBlob");
        final Blob blob1 = mock(Blob.class);
        final Blob blob2 = mock(Blob.class);

        try (var outerHandles = new BatchProjection.Handles();
             var innerHandles = new BatchProjection.Handles();
             var outer = new BatchProjection(dao, bean, ids, outerHandles);
             var outerDoc = new BatchProjection(null, longDocBean, new PropInfo[0], outerHandles);
             var innerStream = new BatchProjection(null, streamBean, new PropInfo[0], innerHandles)) {
            // beginRow skips scopes whose bean != target bean (innerStream & outerDoc -> outer).
            // nestedPaths != null with null entries matches top-level ID columns.
            final BatchProjection.Row idRow = BatchProjection.beginRow(bean, new PropInfo[] { key, line }, new String[] { null, null });
            assertNotNull(idRow);

            // Fallback resolve with null property, nested path skipping handle property, non-null nestedPaths with null slot, and Reader stream fallback.
            assertNull(BatchProjection.beginRow(streamBean, new PropInfo[] { null, readerProp }, new String[] { null, "child.reader" }));
            assertNotNull(BatchProjection.beginRow(streamBean, new PropInfo[] { null, readerProp }, new String[] { null, null }));

            // Row.finish when handles != null, activeRead == null, and scope != CURRENT.get() (outerDoc != innerStream).
            final BatchProjection.Row docRow = BatchProjection.beginRow(longDocBean, new PropInfo[] { null, longDocContent }, null);
            assertNotNull(docRow);
            docRow.untrack(blob1); // handles == null
            assertSame(blob1, docRow.read(0, blob1)); // mapped == null
            assertSame(blob1, docRow.read(1, blob1));
            docRow.untrack(blob2); // handles != null && handles.value != value
            docRow.finish(new LongDocument(1L, blob1));
            // Since outerDoc != CURRENT.get(), directRows is not populated on outerDoc, so captureFailure does not free blob1.
            outerDoc.captureFailure();
            verify(blob1, never()).free();
        }

        // Row.read with Optional<Blob> holder property and with a Blob passed to a non-Blob String property.
        try (var handles = new BatchProjection.Handles();
             var optScope = new BatchProjection(null, optBlobBean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(optBlobBean, new PropInfo[] { optBlobBean.getPropInfo("id"), optBlobProp }, null);
            assertNotNull(row);
            // Blob passed to Long id property: isResultHandle(blob) && mapped != null && !Long.class.isInstance(blob).
            assertSame(blob2, row.read(0, blob2));
            // Optional<Blob> holder property: Jdbc.isHolderClass(Optional.class) is true -> unwraps and tracks handle.
            final Optional<Blob> wrapped = Optional.of(blob2);
            assertSame(wrapped, row.read(1, wrapped));
            row.abort(null);
        }
        verify(blob2, times(1)).free();
    }

    @Test
    void rawJsonChecksMethodOnlyPropertyAndFalseJsonXmlFieldFlagAndCyclicMapKeyAndSecondId() {
        // 1. Method-only property (property.field == null) returns false in isRawJsonField.
        final BeanInfo methodBean = ParserUtil.getBeanInfo(MethodOnlyIdBean.class);
        final PropInfo virtualId = methodBean.getPropInfo("virtualId");
        assertNull(virtualId.field);
        try (var scope = new BatchProjection(dao, methodBean, new PropInfo[] { virtualId }, new BatchProjection.Handles())) {
            final BatchProjection.Row row = BatchProjection.beginRow(methodBean, new PropInfo[] { virtualId }, null);
            final MethodOnlyIdBean entity = new MethodOnlyIdBean();
            final Object converted = row.read(0, Month.MAY);
            entity.setVirtualId((String) converted);
            row.finish(entity);
            assertEquals("MAY", converted);
            assertArrayEquals(new Object[] { "MAY" }, scope.idOf(entity));
        }

        // 2. @JsonXmlField(isJsonRawValue = false) returns false in isRawJsonField.
        final BeanInfo nonRawBean = ParserUtil.getBeanInfo(NonRawJsonXmlIdBean.class);
        final PropInfo nonRawId = nonRawBean.getPropInfo("id");
        try (var scope = new BatchProjection(dao, nonRawBean, new PropInfo[] { nonRawId }, new BatchProjection.Handles())) {
            final BatchProjection.Row row = BatchProjection.beginRow(nonRawBean, new PropInfo[] { nonRawId }, null);
            final NonRawJsonXmlIdBean entity = new NonRawJsonXmlIdBean();
            final Object converted = row.read(0, Month.MAY);
            entity.id = (String) converted;
            row.finish(entity);
            assertEquals("MAY", converted);
            assertArrayEquals(new Object[] { "MAY" }, scope.idOf(entity));
        }

        // 3. Cyclic map KEY (key == CYCLIC) and subsequent ID read when values became null.
        final BeanInfo twoIdsBean = ParserUtil.getBeanInfo(TwoObjectIds.class);
        final PropInfo[] twoIdProps = { twoIdsBean.getPropInfo("first"), twoIdsBean.getPropInfo("second") };
        final Map<Object, Object> cyclicKeyMap = new IdentityHashMap<>();
        cyclicKeyMap.put(cyclicKeyMap, "value");
        try (var scope = new BatchProjection(dao, twoIdsBean, twoIdProps, new BatchProjection.Handles())) {
            final BatchProjection.Row row = BatchProjection.beginRow(twoIdsBean, twoIdProps, null);
            final Object firstVal = row.read(0, cyclicKeyMap);
            final Object secondVal = row.read(1, "second");
            final TwoObjectIds record = new TwoObjectIds(firstVal, secondVal);
            row.finish(record);
            assertSame(cyclicKeyMap, record.first());
            assertEquals("second", record.second());
            assertNull(scope.idOf(record));
        }
    }

    // ---- UncheckedDaoBase public root visibility ----

    @Test
    @SuppressWarnings("deprecation")
    void uncheckedDaoBaseIsPublicRoot() {
        final UncheckedPlainDao plain = mock(UncheckedPlainDao.class);
        final UncheckedRoDao ro = mock(UncheckedRoDao.class);
        final UncheckedAppendDao append = mock(UncheckedAppendDao.class);

        final UncheckedDaoBase<Document, UncheckedPlainDao> r1 = plain;
        final UncheckedDaoBase<Document, UncheckedRoDao> r2 = ro;
        final UncheckedDaoBase<Document, UncheckedAppendDao> r3 = append;
        assertNull(acceptUncheckedRoot(r1));
        assertNull(acceptUncheckedRoot(r2));
        assertNull(acceptUncheckedRoot(r3));
        assertSame(plain, r1);
        assertSame(ro, r2);
        assertSame(append, r3);
    }
}
