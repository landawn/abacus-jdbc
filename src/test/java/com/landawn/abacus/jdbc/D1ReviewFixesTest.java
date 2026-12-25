package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.Serializer;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.FieldSerializer;
import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.Cache;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ListMultimap;
import com.landawn.abacus.util.Pair;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple.Tuple3;

/**
 * Unit tests covering behavioral fixes across {@code D1_annotations_and_dao_impl}.
 */
public class D1ReviewFixesTest extends TestBase {

    private static DataSource mockMetaDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.prepareStatement(anyString(), anyInt())).thenReturn(ps);
        when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(ps);
        return ds;
    }

    private static JdbcDataSource newH2DataSource(final String name) {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }

    // ---- Test domain types ----

    public static class Address {
        private String city;

        public String getCity() {
            return city;
        }

        public void setCity(final String city) {
            this.city = city;
        }
    }

    @Table("d1_item")
    public static class Item {
        @Id
        private Long id;
        private String name;
        private String label;
        private Address address;
        private Address billing;
        private ArrayList<Long> tags;

        public Item() {
        }

        public Item(final Long id, final String name) {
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

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public Address getAddress() {
            return address;
        }

        public void setAddress(final Address address) {
            this.address = address;
        }

        public Address getBilling() {
            return billing;
        }

        public void setBilling(final Address billing) {
            this.billing = billing;
        }

        public ArrayList<Long> getTags() {
            return tags;
        }

        public void setTags(final ArrayList<Long> tags) {
            this.tags = tags;
        }
    }

    @Table("d1_other")
    public static class Other {
        @Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    @Table("d1_comp")
    public static class CompositeEntity {
        @Id
        private Long tenantId;
        @Id
        private Long itemId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }
    }

    // ---- F001: @PrefixFieldMapping validation ----

    interface BlankPrefixIntDao extends Dao<Item, BlankPrefixIntDao> {
        @PrefixFieldMapping(" ")
        @Query("SELECT COUNT(*) FROM d1_item")
        int countAll() throws SQLException;
    }

    interface CommaOnlyPrefixDao extends Dao<Item, CommaOnlyPrefixDao> {
        @PrefixFieldMapping(",,,")
        @Query("SELECT * FROM d1_item")
        List<Item> listAll() throws SQLException;
    }

    interface EmptyPrefixKeyDao extends Dao<Item, EmptyPrefixKeyDao> {
        @PrefixFieldMapping("=address")
        @Query("SELECT * FROM d1_item")
        List<Item> listAll() throws SQLException;
    }

    interface DottedPrefixKeyDao extends Dao<Item, DottedPrefixKeyDao> {
        @PrefixFieldMapping("a.b=address")
        @Query("SELECT * FROM d1_item")
        List<Item> listAll() throws SQLException;
    }

    interface DuplicatePrefixKeyDao extends Dao<Item, DuplicatePrefixKeyDao> {
        @PrefixFieldMapping("a=address, a=billing")
        @Query("SELECT * FROM d1_item")
        List<Item> listAll() throws SQLException;
    }

    interface DuplicateOverwrittenBadPrefixDao extends Dao<Item, DuplicateOverwrittenBadPrefixDao> {
        @PrefixFieldMapping("a=nonExistent, a=address")
        @Query("SELECT * FROM d1_item")
        List<Item> listAll() throws SQLException;
    }

    interface EmptyStringPrefixDao extends Dao<Item, EmptyStringPrefixDao> {
        @PrefixFieldMapping("")
        @Query("SELECT COUNT(*) FROM d1_item")
        int countAll() throws SQLException;
    }

    @Test
    void f001_prefixFieldMappingRejectsBlankCommaEmptyDottedAndDuplicatePrefixes() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(BlankPrefixIntDao.class, CommaOnlyPrefixDao.class, EmptyPrefixKeyDao.class,
                DottedPrefixKeyDao.class, DuplicatePrefixKeyDao.class, DuplicateOverwrittenBadPrefixDao.class)) {
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoType, ds), daoType.getSimpleName());
        }
        // Empty string "" remains a no-op and skips validation.
        JdbcUtil.createDao(EmptyStringPrefixDao.class, ds);
    }

    // ---- F002: Reject query-only QueryOperations on non-procedure INSERT ----

    interface InsertWithExistsOpDao extends Dao<Item, InsertWithExistsOpDao> {
        @Query(value = "INSERT INTO d1_item (name) VALUES (:name)", op = QueryOperation.exists)
        boolean add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithListOpDao extends Dao<Item, InsertWithListOpDao> {
        @Query(value = "INSERT INTO d1_item (name) VALUES (:name)", op = QueryOperation.list)
        List<Long> add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithFindFirstOpDao extends Dao<Item, InsertWithFindFirstOpDao> {
        @Query(value = "INSERT INTO d1_item (name) VALUES (:name)", op = QueryOperation.findFirst)
        Long add(@Bind("name") String name) throws SQLException;
    }

    interface InsertWithStreamOpDao extends Dao<Item, InsertWithStreamOpDao> {
        @Query(value = "INSERT INTO d1_item (name) VALUES (:name)", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<Long> add(@Bind("name") String name);
    }

    @Test
    void f002_insertRejectsQueryOnlyOperations() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(InsertWithExistsOpDao.class, InsertWithListOpDao.class, InsertWithFindFirstOpDao.class,
                InsertWithStreamOpDao.class)) {
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) daoType, ds), daoType.getSimpleName());
        }
    }

    // ---- F003 & F232: Multi-entry @Query multiplicity checked before filtering/id resolution ----

    interface DefaultMultiBlankQueryDao extends Dao<Item, DefaultMultiBlankQueryDao> {
        @Query(value = { "", "  " })
        default int noop() {
            return 1;
        }
    }

    interface DefaultMultiMissingIdsDao extends Dao<Item, DefaultMultiMissingIdsDao> {
        @Query(id = { "missing1", "missing2" })
        default int noop() {
            return 1;
        }
    }

    interface AbstractMultiBlankQueryDao extends Dao<Item, AbstractMultiBlankQueryDao> {
        @Query(value = { "", "" })
        int noop() throws SQLException;
    }

    interface AbstractMultiValueWithIdDao extends Dao<Item, AbstractMultiValueWithIdDao> {
        @Query(value = { "SELECT 1", "SELECT 2" }, id = "existingId")
        int noop() throws SQLException;
    }

    interface DefaultEmptyVarargsQueryDao extends Dao<Item, DefaultEmptyVarargsQueryDao> {
        @Query("")
        default String[] echo(final String... sqls) {
            return sqls;
        }
    }

    @Test
    void f003AndF232_queryMultiplicityCheckedBeforeBlankFilteringAndIdResolution() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        final SqlMapper mapper = new SqlMapper();
        mapper.add("existingId", "SELECT 1");

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(DefaultMultiBlankQueryDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(DefaultMultiMissingIdsDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(AbstractMultiBlankQueryDao.class, ds));
        assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(AbstractMultiValueWithIdDao.class, ds, JdbcUtil.DaoCreationOptions.builder().sqlMapper(mapper).build()));

        final DefaultEmptyVarargsQueryDao echoDao = JdbcUtil.createDao(DefaultEmptyVarargsQueryDao.class, ds);
        final String[] passed = echoDao.echo("SELECT 1");
        assertEquals(1, passed.length);
        assertEquals("SELECT 1", passed[0]);
    }

    // ---- F005 & F234: @Bind rejected uniformly on batch methods; non-blank error message ----

    interface BatchBlankBindProcedureDao extends Dao<Item, BatchBlankBindProcedureDao> {
        @Query(value = "{call p(?)}", procedure = true, batch = true, op = QueryOperation.update)
        int run(@Bind(" ") List<String> rows) throws SQLException;
    }

    interface BatchBlankBindFragmentDao extends Dao<Item, BatchBlankBindFragmentDao> {
        @Query(value = "UPDATE d1_item SET {setClause}", batch = true, fragmentsContainNamedParameters = true)
        int run(@SqlFragment("setClause") String setClause, @Bind(" ") List<Item> rows) throws SQLException;
    }

    interface BatchBindOnBatchSizeDao extends Dao<Item, BatchBindOnBatchSizeDao> {
        @Query(value = "UPDATE d1_item SET name = :name", batch = true)
        int run(List<Item> rows, @Bind("name") int batchSize) throws SQLException;
    }

    interface NonBatchBlankBindDao extends Dao<Item, NonBatchBlankBindDao> {
        @Query("SELECT COUNT(*) FROM d1_item WHERE name = :name")
        int countByName(@Bind("   ") String name) throws SQLException;
    }

    @Test
    void f005AndF234_bindRejectedOnBatchAndBlankBindReportsNonBlank() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(BatchBlankBindProcedureDao.class, BatchBlankBindFragmentDao.class,
                BatchBindOnBatchSizeDao.class)) {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao((Class) daoType, ds),
                    daoType.getSimpleName());
            assertTrue(ex.getMessage().contains("@Bind is not supported on batch method"), ex.getMessage());
        }

        final UnsupportedOperationException blankEx = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(NonBatchBlankBindDao.class, ds));
        assertTrue(blankEx.getMessage().contains("non-blank name"), blankEx.getMessage());
    }

    // ---- F009: CacheResult.enabled() defaults to true ----

    @CacheResult
    public interface DefaultEnabledCacheDao extends NonUpdateCrudDao<Item, Long, DefaultEnabledCacheDao> {
        AtomicInteger CALLS = new AtomicInteger();

        @CacheResult(maxLiveTimeMillis = 60_000)
        default String findWithTtlOverride(final String key) {
            return key + "#" + CALLS.incrementAndGet();
        }

        @CacheResult(enabled = false)
        default String findOptedOut(final String key) {
            return key + "#" + CALLS.incrementAndGet();
        }

        default String findInherited(final String key) {
            return key + "#" + CALLS.incrementAndGet();
        }
    }

    @Test
    void f009_cacheResultEnabledByDefaultAndOptOutWorks() throws SQLException {
        DefaultEnabledCacheDao.CALLS.set(0);
        final DefaultEnabledCacheDao dao = JdbcUtil.createDao(DefaultEnabledCacheDao.class, mockMetaDataSource(),
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        assertEquals("a#1", dao.findInherited("a"));
        assertEquals("a#1", dao.findInherited("a"));

        assertEquals("b#2", dao.findWithTtlOverride("b"));
        assertEquals("b#2", dao.findWithTtlOverride("b"));

        assertEquals("c#3", dao.findOptedOut("c"));
        assertEquals("c#4", dao.findOptedOut("c"));
    }

    // ---- F010: Cached @Transactional(NEVER) still rejects active tx ----

    public interface NeverCachedDao extends NonUpdateCrudDao<Item, Long, NeverCachedDao> {
        AtomicInteger CALLS = new AtomicInteger();

        @CacheResult
        @Transactional(propagation = Propagation.NEVER)
        default String getNeverValue(final String key) {
            return key + "#" + CALLS.incrementAndGet();
        }
    }

    @Test
    void f010_cachedNeverStillRejectsActiveTransaction() throws SQLException {
        NeverCachedDao.CALLS.set(0);
        final DataSource ds = newH2DataSource("d1_f010");
        final NeverCachedDao dao = JdbcUtil.createDao(NeverCachedDao.class, ds,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        assertEquals("k#1", dao.getNeverValue("k"));
        assertEquals("k#1", dao.getNeverValue("k"));

        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        try {
            assertThrows(IllegalStateException.class, () -> dao.getNeverValue("k"));
        } finally {
            tx.rollbackIfNotCommitted();
        }
    }

    // ---- F218: collectCachedRowTypes covers Tuple3..Tuple9, Pair, Triple, Map.Entry ----

    public interface CachedContainerRowDao extends NonUpdateCrudDao<Other, Long, CachedContainerRowDao> {
        @CacheResult
        default Tuple3<List<Item>, List<Other>, Integer> tuple3Result() {
            return null;
        }

        @CacheResult
        default Pair<Item, Other> pairResult() {
            return null;
        }

        @CacheResult
        default Triple<Other, Integer, Item> tripleResult() {
            return null;
        }

        @CacheResult
        default Map.Entry<Long, Item> entryResult() {
            return null;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void f218_collectCachedRowTypesRecursesIntoTupleTripleAndMapEntry() throws Exception {
        final Method cachedRowTypes = DaoImpl.class.getDeclaredMethod("cachedRowTypes", Method.class, Map.class);
        cachedRowTypes.setAccessible(true);

        for (final String name : List.of("tuple3Result", "pairResult", "tripleResult", "entryResult")) {
            final Method m = CachedContainerRowDao.class.getMethod(name);
            final Set<Class<?>> types = (Set<Class<?>>) cachedRowTypes.invoke(null, m, Map.of());
            assertTrue(types.contains(Item.class), name + " -> " + types);
            assertFalse(types.contains(Tuple3.class), name + " -> " + types);
            assertFalse(types.contains(Pair.class), name + " -> " + types);
            assertFalse(types.contains(Triple.class), name + " -> " + types);
            assertFalse(types.contains(Map.Entry.class), name + " -> " + types);
        }
    }

    // ---- F219: CacheKeyBindings.isSafeJsonEnumProperty rejects @JsonXmlValue ----

    public enum ValueAnnotatedEnum {
        FIRST, SECOND;

        @JsonXmlValue
        public String code() {
            return "SAME";
        }
    }

    public enum FieldValueAnnotatedEnum {
        FIRST, SECOND;

        @JsonXmlValue
        public final String code = "SAME";
    }

    public enum ConstantSubclassValueAnnotatedEnum {
        A {
            @JsonXmlValue
            public String code() {
                return "SAME";
            }
        },
        B
    }

    public static class BeanWithValueEnum {
        private ValueAnnotatedEnum kind;

        public ValueAnnotatedEnum getKind() {
            return kind;
        }

        public void setKind(final ValueAnnotatedEnum kind) {
            this.kind = kind;
        }
    }

    @Test
    void f219_isSafeJsonEnumPropertyRejectsJsonXmlValueEnums() throws Exception {
        final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
        final Method isSafe = bindingsClass.getDeclaredMethod("isSafeJsonEnumProperty", Class.class);
        isSafe.setAccessible(true);

        assertFalse((Boolean) isSafe.invoke(null, ValueAnnotatedEnum.class));
        assertFalse((Boolean) isSafe.invoke(null, FieldValueAnnotatedEnum.class));
        assertFalse((Boolean) isSafe.invoke(null, ConstantSubclassValueAnnotatedEnum.class));
    }

    // ---- F220: insertTargetTable handles INSERT top (a) EXEC/EXECUTE ----

    @Test
    void f220_insertTargetTableHandlesTopTableExecAndExecute() throws Exception {
        final Method insertTargetTable = DaoImpl.class.getDeclaredMethod("insertTargetTable", String.class);
        insertTargetTable.setAccessible(true);

        assertEquals("top", insertTargetTable.invoke(null, "INSERT top (a) EXEC dbo.p"));
        assertEquals("top", insertTargetTable.invoke(null, "INSERT top (a) EXECUTE dbo.p"));
        assertEquals("users", insertTargetTable.invoke(null, "INSERT TOP (10) users (a) EXEC dbo.p"));
    }

    // ---- F221: void SELECT with uniqueness stops after 2 rows ----

    interface VoidUniqueDao extends Dao<Item, VoidUniqueDao> {
        @Query("SELECT id FROM d1_item")
        void findOnlyOneItem() throws SQLException;
    }

    @Test
    void f221_voidUniqueSelectStopsAfterTwoRows() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.execute()).thenReturn(true);
        when(ps.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, true, false);

        final VoidUniqueDao dao = JdbcUtil.createDao(VoidUniqueDao.class, ds);
        assertThrows(DuplicateResultException.class, dao::findOnlyOneItem);
        verify(rs, times(2)).next();
    }

    // ---- F223: hasMethodPrefix camelCase boundary on isFindFirst/isFindOnlyOne/isQueryForUnique ----

    interface PrefixBoundaryMethods {
        Item findOnlyOne();

        Item findOnlyOneUser();

        Item findOnlyOneish();

        Item queryForUnique();

        Item queryForUniqueItem();

        Item queryForUniqueish();
    }

    @Test
    void f223_findFirstFindOnlyOneAndQueryForUniqueCheckCamelCaseBoundaries() throws Exception {
        final Method isFindFirst = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        final Method isFindOnlyOne = DaoImpl.class.getDeclaredMethod("isFindOnlyOne", Method.class, QueryOperation.class);
        final Method isQueryForUnique = DaoImpl.class.getDeclaredMethod("isQueryForUnique", Method.class, QueryOperation.class);
        isFindFirst.setAccessible(true);
        isFindOnlyOne.setAccessible(true);
        isQueryForUnique.setAccessible(true);

        assertTrue((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOne"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneUser"), QueryOperation.DEFAULT));
        assertFalse((Boolean) isFindOnlyOne.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneish"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindFirst.invoke(null, PrefixBoundaryMethods.class.getMethod("findOnlyOneish"), QueryOperation.DEFAULT));

        assertTrue((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUnique"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueItem"), QueryOperation.DEFAULT));
        assertFalse((Boolean) isQueryForUnique.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueish"), QueryOperation.DEFAULT));
        assertTrue((Boolean) isFindFirst.invoke(null, PrefixBoundaryMethods.class.getMethod("queryForUniqueish"), QueryOperation.DEFAULT));
    }

    // ---- F224: nested externalOnly @Handler path still snapshots and reports forwardedArgumentObserver ----

    public static class NoopHandler implements Jdbc.Handler<Object> {
    }

    @Handler(impl = NoopHandler.class, filter = { "batchGet" })
    public interface ExternalListHandlerDao extends CrudDao<Item, Long, ExternalListHandlerDao> {
        @Handler(impl = NoopHandler.class, externalCallsOnly = true)
        @Override
        List<Item> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    @Test
    void f224_nestedExternalOnlyHandlerStillSnapshotsForwardedSelection() throws SQLException {
        final DataSource ds = newH2DataSource("d1_f224");
        try (Connection conn = ds.getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d1_item (id BIGINT PRIMARY KEY, name VARCHAR(64), label VARCHAR(64))");
            stmt.execute("INSERT INTO d1_item (id, name, label) VALUES (1, 'a', 'x'), (2, 'b', 'y')");
        }

        final ExternalListHandlerDao dao = JdbcUtil.createDao(ExternalListHandlerDao.class, ds);
        // A collection whose contains("id") lies (returns true) even though iteration only yields "name".
        final Collection<String> lyingSelection = new AbstractCollection<>() {
            private final List<String> backing = List.of("name");

            @Override
            public Iterator<String> iterator() {
                return backing.iterator();
            }

            @Override
            public int size() {
                return backing.size();
            }

            @Override
            public boolean contains(final Object o) {
                return "id".equals(o) || backing.contains(o);
            }
        };

        // Multi-batch (batchSize = 1) forces BatchRead to use the reported snapshot to decide whether IDs were selected.
        final List<Item> rows = dao.batchGet(List.of(1L, 2L), lyingSelection, 1);
        assertEquals(2, rows.size());
        assertEquals(Set.of("a", "b"), Set.of(rows.get(0).getName(), rows.get(1).getName()));
    }

    // ---- F225: @BindList snapshot prevents mutation mismatch between expandSql and bind ----

    interface MutatingBindListDao extends Dao<Item, MutatingBindListDao> {
        @Query("SELECT id FROM d1_item WHERE id IN ({ids}) AND label = {tag}")
        List<Long> findByIdsAndTag(@BindList("ids") List<Long> ids, @SqlFragment("tag") Object tag) throws SQLException;
    }

    @Test
    void f225_bindListSnapshottedBeforeSqlExpansion() throws SQLException {
        final DataSource ds = newH2DataSource("d1_f225");
        try (Connection conn = ds.getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d1_item (id BIGINT PRIMARY KEY, name VARCHAR(64), label VARCHAR(64))");
            stmt.execute("INSERT INTO d1_item (id, name, label) VALUES (1, 'a', 'ok'), (2, 'b', 'ok'), (3, 'c', 'ok')");
        }

        final MutatingBindListDao dao = JdbcUtil.createDao(MutatingBindListDao.class, ds);
        final List<Long> ids = new ArrayList<>(List.of(1L, 2L));
        final Object mutatingTag = new Object() {
            @Override
            public String toString() {
                ids.add(3L);
                return "'ok'";
            }
        };

        final List<Long> result = dao.findByIdsAndTag(ids, mutatingTag);
        assertEquals(List.of(1L, 2L), result);
        assertEquals(List.of(1L, 2L, 3L), ids);
    }

    // ---- F226: Empty built-in batch write skips PendingCommits and CacheGenerations ----

    @Cache
    @CacheResult
    @RefreshCache
    public interface EmptyBatchCacheDao extends NonUpdateCrudDao<Item, Long, EmptyBatchCacheDao> {
    }

    @Test
    void f226_emptyBuiltInBatchWriteDoesNotBumpGenerationOrAddPendingCommit() throws Exception {
        final DataSource ds = newH2DataSource("d1_f226");
        final EmptyBatchCacheDao dao = JdbcUtil.createDao(EmptyBatchCacheDao.class, ds);

        final int slot = DaoImpl.CacheGenerations.slotOf("d1_item");
        final long genBefore = DaoImpl.CacheGenerations.current(slot);

        final Class<?> pendingCommitsClass = Class.forName(DaoImpl.class.getName() + "$PendingCommits");
        final Method isPending = pendingCommitsClass.getDeclaredMethod("isPending", int.class);
        isPending.setAccessible(true);

        final DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            try {
                assertEquals(List.of(), dao.batchInsert(List.of()));
                assertEquals(genBefore, DaoImpl.CacheGenerations.current(slot));
                assertFalse((Boolean) isPending.invoke(null, slot));
            } catch (final Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    // ---- F227: @OutParameter(position = -2) reports invalid position ----

    interface NegativeOutPositionDao extends Dao<Item, NegativeOutPositionDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = -2, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call() throws SQLException;
    }

    @Test
    void f227_negativeOutParameterPositionReportsGreaterThanZero() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NegativeOutPositionDao.class, ds));
        assertTrue(ex.getMessage().contains("must be greater than 0"), ex.getMessage());
    }

    // ---- F230: Custom EntityId subtypes rejected for composite IDs ----

    public static class NonBeanCustomEntityId implements EntityId {
        @Override
        public String entityName() {
            return "d1_comp";
        }

        @Override
        public <T> T get(final String propName) {
            return null;
        }

        @Override
        public int getInt(final String propName) {
            return 0;
        }

        @Override
        public long getLong(final String propName) {
            return 0;
        }

        @Override
        public <T> T get(final String propName, final Class<? extends T> targetType) {
            return null;
        }

        @Override
        public boolean containsKey(final String propName) {
            return false;
        }

        @Override
        public Set<String> keySet() {
            return Set.of();
        }

        @Override
        public Set<Map.Entry<String, Object>> entrySet() {
            return Set.of();
        }

        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean isEmpty() {
            return true;
        }
    }

    public static class BeanShapedCustomEntityId extends NonBeanCustomEntityId {
        private Long tenantId;
        private Long itemId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }
    }

    interface NonBeanCustomEntityIdDao extends CrudDao<CompositeEntity, NonBeanCustomEntityId, NonBeanCustomEntityIdDao> {
    }

    interface BeanShapedCustomEntityIdDao extends CrudDao<CompositeEntity, BeanShapedCustomEntityId, BeanShapedCustomEntityIdDao> {
    }

    @Test
    void f230_customEntityIdSubtypesRejectedForCompositeIds() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        for (final Class<? extends DaoBase<?, ?>> daoType : List.of(NonBeanCustomEntityIdDao.class, BeanShapedCustomEntityIdDao.class)) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) daoType, ds),
                    daoType.getSimpleName());
            assertTrue(ex.getMessage().contains("Custom EntityId subtype"), ex.getMessage());
        }
    }

    // ---- F231: jsonCacheReturnType preserves generic type arguments for @MappedByKey subtype key ----

    interface MappedSubtypeKeyDao extends NonUpdateCrudDao<Item, Long, MappedSubtypeKeyDao> {
        @CacheResult(serialization = CacheSerialization.JSON)
        @MappedByKey("tags")
        @Query("SELECT * FROM d1_item")
        Map<List<Long>, Item> mapByTags() throws SQLException;
    }

    @Test
    void f231_jsonCacheReturnTypePreservesMappedByKeyGenericArguments() throws Exception {
        final Method jsonCacheReturnType = DaoImpl.class.getDeclaredMethod("jsonCacheReturnType", Method.class, Map.class, BeanInfo.class, String.class);
        jsonCacheReturnType.setAccessible(true);

        final Method m = MappedSubtypeKeyDao.class.getMethod("mapByTags");
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(Item.class);
        final Type resolved = (Type) jsonCacheReturnType.invoke(null, m, Map.of(), entityInfo, "id");
        final ParameterizedType mapType = assertInstanceOf(ParameterizedType.class, resolved);
        final ParameterizedType keyType = assertInstanceOf(ParameterizedType.class, mapType.getActualTypeArguments()[0]);
        assertEquals(ArrayList.class, keyType.getRawType());
        assertEquals(Long.class, keyType.getActualTypeArguments()[0]);
        assertEquals(Item.class, mapType.getActualTypeArguments()[1]);
    }

    // ---- F233: DaoCacheKey normalizes null and "" table names ----

    @Test
    void f233_nullAndEmptyTableNamesReuseSameDaoProxy() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        final Dao<?, ?> d1 = JdbcUtil.createDao(EmptyStringPrefixDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName(null).build());
        final Dao<?, ?> d2 = JdbcUtil.createDao(EmptyStringPrefixDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("").build());
        assertSame(d1, d2);
    }

    // ---- F237: Cache-refresh sneaky SQLException translated to UncheckedSQLException ----

    public interface NonThrowingRefreshDao extends UncheckedNonUpdateCrudDao<Item, Long, NonThrowingRefreshDao> {
        @CacheResult
        default String cachedRead(final String k) {
            return "val:" + k;
        }

        @RefreshCache
        default void writeWithSneakyRefresh() {
        }
    }

    @Test
    void f237_sneakySqlExceptionFromRefreshCacheTranslatesToUncheckedSqlException() {
        final Jdbc.DaoCache failingCache = new Jdbc.DaoCache() {
            @Override
            public Object get(final String k, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return null;
            }

            @Override
            public boolean put(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return true;
            }

            @Override
            public boolean put(final String k, final Object r, final long l, final long i, final Object p, final Object[] a,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return true;
            }

            @Override
            public void update(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                sneakyThrow(new SQLException("boom"));
            }

            @Override
            public void clear() {
            }
        };

        final NonThrowingRefreshDao dao = JdbcUtil.createDao(NonThrowingRefreshDao.class, newH2DataSource("d1_f237"),
                JdbcUtil.DaoCreationOptions.builder().cache(failingCache).build());
        assertThrows(UncheckedSQLException.class, dao::writeWithSneakyRefresh);
    }

    // ---- F239: FactoryContainerCopySerializer preserves aliasing via KryoCacheCopy.copyPart ----

    static final class SharedNode {
        String name;

        SharedNode(final String name) {
            this.name = name;
        }
    }

    static final class WrapperNode {
        SharedNode child;

        WrapperNode(final SharedNode child) {
            this.child = child;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void f239_factoryContainerCopySerializerPreservesAliasing() throws Exception {
        final Class<?> factoryClass = Class.forName(DaoImpl.class.getName() + "$FactoryContainerCopySerializer");
        final Method install = factoryClass.getDeclaredMethod("install", Kryo.class);
        install.setAccessible(true);

        final Kryo kryo = new Kryo();
        kryo.setRegistrationRequired(false);
        install.invoke(null, kryo);
        kryo.register(SharedNode.class, new Serializer<SharedNode>() {
            @Override
            public void write(final Kryo k, final Output o, final SharedNode v) {
            }

            @Override
            public SharedNode read(final Kryo k, final Input i, final Class<? extends SharedNode> c) {
                return null;
            }

            @Override
            public SharedNode copy(final Kryo k, final SharedNode original) {
                return new SharedNode(original.name);
            }
        });
        kryo.register(WrapperNode.class, new Serializer<WrapperNode>() {
            @Override
            public void write(final Kryo k, final Output o, final WrapperNode v) {
            }

            @Override
            public WrapperNode read(final Kryo k, final Input i, final Class<? extends WrapperNode> c) {
                return null;
            }

            @Override
            public WrapperNode copy(final Kryo k, final WrapperNode original) {
                return new WrapperNode(k.copy(original.child));
            }
        });

        final SharedNode shared = new SharedNode("s");
        final WrapperNode wrapper = new WrapperNode(shared);
        final List<WrapperNode> copiedList = kryo.copy(List.of(wrapper, wrapper));
        assertSame(copiedList.get(0), copiedList.get(1));
        assertSame(copiedList.get(0).child, copiedList.get(1).child);

        final Map<String, WrapperNode> copiedMap = kryo.copy(Map.of("a", wrapper, "b", wrapper));
        assertSame(copiedMap.get("a"), copiedMap.get("b"));

        final List<Object> copiedSingleton = kryo.copy(List.of(Collections.singletonList(wrapper), wrapper));
        final List<WrapperNode> inner = (List<WrapperNode>) copiedSingleton.get(0);
        assertSame(inner.get(0), copiedSingleton.get(1));
    }

    // ---- F240: UncacheableKeySerializer.omitsBoundFields rejects custom Multimap subclasses ----

    @Test
    void f240_omitsBoundFieldsAllowsBuiltInMultimapOnlyInAbacusUtilPackage() throws Exception {
        final Class<?> serializerClass = Class.forName(DaoImpl.class.getName() + "$UncacheableKeySerializer");
        final Method omitsBoundFields = serializerClass.getDeclaredMethod("omitsBoundFields", FieldSerializer.class);
        omitsBoundFields.setAccessible(true);

        final Kryo kryo = new Kryo();
        kryo.setRegistrationRequired(false);
        final FieldSerializer<ListMultimap> builtInSerializer = new FieldSerializer<>(kryo, ListMultimap.class);
        assertFalse((Boolean) omitsBoundFields.invoke(null, builtInSerializer));

        // Simulate a non-abacus-util class with transient fields via FieldSerializer: verify package-scoped exemption.
        final class LocalTransientBean {
            private transient String hidden;

            @SuppressWarnings("unused")
            public String getHidden() {
                return hidden;
            }
        }
        assertTrue((Boolean) omitsBoundFields.invoke(null, new FieldSerializer<>(kryo, LocalTransientBean.class)));
    }

    // ---- F241: Type-level @RefreshCache skips built-in refresh/batchRefresh ----

    @Cache
    @RefreshCache(filter = { "batch" })
    public interface BatchRefreshFilterDao extends NonUpdateCrudDao<Item, Long, BatchRefreshFilterDao> {
        AtomicInteger READS = new AtomicInteger();

        @CacheResult
        default String cachedGet(final String key) {
            return key + "#" + READS.incrementAndGet();
        }
    }

    @Test
    void f241_typeLevelRefreshCacheSkipsBuiltInBatchRefresh() throws SQLException {
        BatchRefreshFilterDao.READS.set(0);
        final DataSource ds = newH2DataSource("d1_f241");
        try (Connection conn = ds.getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE d1_item (id BIGINT PRIMARY KEY, name VARCHAR(64), label VARCHAR(64), tags VARCHAR(64))");
            stmt.execute("INSERT INTO d1_item (id, name, label) VALUES (1, 'a', 'x')");
        }

        final BatchRefreshFilterDao dao = JdbcUtil.createDao(BatchRefreshFilterDao.class, ds,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        assertEquals("k#1", dao.cachedGet("k"));
        final Item item = new Item(1L, null);
        dao.batchRefresh(List.of(item));
        assertEquals("k#1", dao.cachedGet("k"));
    }

    // ---- F242: JSON container tree copy keeps null values without full round trip ----

    public interface JsonNullTreeDao extends NonUpdateCrudDao<Item, Long, JsonNullTreeDao> {
        Map<String, List<Map<String, Object>>> STORE = new HashMap<>();

        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Map<String, Object>> rowsWithNullAndTimestamp(final String key) {
            return STORE.get(key);
        }
    }

    @Test
    void f242_jsonContainerTreeCopyPreservesNullValuesAndIsolatesTimestamps() throws SQLException {
        final JsonNullTreeDao dao = JdbcUtil.createDao(JsonNullTreeDao.class, mockMetaDataSource(),
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        final Timestamp ts = Timestamp.valueOf("2026-01-02 03:04:05.123456789");
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("ts", ts);
        row.put("empty", null);
        final List<Map<String, Object>> source = new ArrayList<>();
        source.add(row);
        source.add(null);
        JsonNullTreeDao.STORE.put("rows", source);

        final List<Map<String, Object>> first = dao.rowsWithNullAndTimestamp("rows");
        assertSame(source, first);
        ts.setTime(0L);
        row.put("empty", "mutated");

        final List<Map<String, Object>> copy = dao.rowsWithNullAndTimestamp("rows");
        assertNotSame(source, copy);
        assertEquals(2, copy.size());
        assertNull(copy.get(1));
        assertNull(copy.get(0).get("empty"));
        final Timestamp copiedTs = assertInstanceOf(Timestamp.class, copy.get(0).get("ts"));
        assertEquals(123456789, copiedTs.getNanos());
        assertNotEquals(0L, copiedTs.getTime());
    }
}
