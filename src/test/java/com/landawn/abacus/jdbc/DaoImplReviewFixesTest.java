package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.Serializable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import javax.sql.DataSource;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.AccessFieldByMethod;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.FetchColumnByEntityClass;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Immutable;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Pair;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u;

/**
 * Unit and integration tests covering all verified Stage 2 fixes, validations, optimizations, and edge cases in
 * {@link DaoImpl}.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class DaoImplReviewFixesTest extends TestBase {

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;

    @BeforeAll
    void initDb() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_impl_review_fixes_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        keeper = dataSource.getConnection();

        try (Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE rf_item (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64), code VARCHAR(64), note VARCHAR(64))");
            st.execute("CREATE TABLE rf_child (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, item_id BIGINT, label VARCHAR(64))");
            st.execute("CREATE TABLE rf_composite (part_a BIGINT, part_b BIGINT, val VARCHAR(64), PRIMARY KEY (part_a, part_b))");
            st.execute("CREATE TABLE rf_no_id (val VARCHAR(64))");
            st.execute("CREATE TABLE rf_param_test (ts_col TIMESTAMP, bool_col BOOLEAN, json_col VARCHAR(512))");
            st.execute("CREATE TABLE rf_quoted_cols (id BIGINT PRIMARY KEY, \"Val\" VARCHAR(64), \"val\" VARCHAR(64), note VARCHAR(64))");
            st.execute("CREATE TABLE rf_vm_err (id BIGINT PRIMARY KEY, name VARCHAR(64) NOT NULL)");
            st.execute("CREATE TABLE rf_enum_item (id BIGINT PRIMARY KEY, status VARCHAR(16))");
        }
    }

    @AfterAll
    void closeDb() throws SQLException {
        if (keeper != null) {
            try (Statement st = keeper.createStatement()) {
                st.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }
    }

    @BeforeEach
    void resetRows() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("DELETE FROM rf_child");
            st.execute("DELETE FROM rf_item");
            st.execute("DELETE FROM rf_composite");
            st.execute("DELETE FROM rf_no_id");
            st.execute("DELETE FROM rf_param_test");
            st.execute("DELETE FROM rf_quoted_cols");
            st.execute("DELETE FROM rf_vm_err");
            st.execute("DELETE FROM rf_enum_item");
        }
    }

    private static DataSource mockMetaDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2");
        return ds;
    }

    private static Item item(final Long id, final String name, final String code) {
        final Item item = new Item();
        item.setId(id);
        item.setName(name);
        item.setCode(code);
        return item;
    }

    // =========================================================================
    // [BUG-HIGH 1] Overridden super-interface methods & synthetic bridges
    // =========================================================================

    @Test
    void overrideDeduplicationAndBridgeAliasing_avoidsDoubleInterceptionAndSupportsParentTemplates() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'alpha', 'A1')");
        }

        BRIDGE_HANDLER_BEFORE.set(0);
        BRIDGE_HANDLER_AFTER.set(0);

        final ChildTemplateDao childDao = JdbcUtil.createDao(ChildTemplateDao.class, dataSource);
        final ParentTemplateDao<Item> parentRef = childDao;

        final Item fromChild = childDao.findByIdTemplate(1L);
        assertNotNull(fromChild);
        assertEquals("alpha", fromChild.getName());
        assertEquals(1, BRIDGE_HANDLER_BEFORE.get());
        assertEquals(1, BRIDGE_HANDLER_AFTER.get());

        // Invoking via super-interface reference must route directly to the winning override once (no bridge double-interception).
        final Item fromParent = parentRef.findByIdTemplate(1L);
        assertNotNull(fromParent);
        assertEquals("alpha", fromParent.getName());
        assertEquals(2, BRIDGE_HANDLER_BEFORE.get());
        assertEquals(2, BRIDGE_HANDLER_AFTER.get());
    }

    @Test
    void overrideDeduplication_abstractReDeclarationOfBuiltInGetWithCacheResultWorks() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (10, 'original', 'C1')");
        }

        final OverriddenBuiltInGetDao dao = JdbcUtil.createDao(OverriddenBuiltInGetDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        assertEquals("original", dao.get(10L).get().getName());

        try (Statement st = keeper.createStatement()) {
            st.execute("UPDATE rf_item SET name = 'updated' WHERE id = 10");
        }

        // Cached via the abstract @Override @CacheResult(enabled = true) on get(Long).
        assertEquals("original", dao.get(10L).get().getName());
    }

    // =========================================================================
    // [BUG-HIGH 2] Type-level @RefreshCache skips custom read-only @Query
    // =========================================================================

    @Test
    void typeLevelRefreshCache_skipsCustomReadOnlySelectQuery() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'v1', 'A')");
        }

        final TypeRefreshReadQueryDao dao = JdbcUtil.createDao(TypeRefreshReadQueryDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        assertEquals("v1", dao.findName(1L));

        try (Statement st = keeper.createStatement()) {
            st.execute("UPDATE rf_item SET name = 'v2' WHERE id = 1");
        }

        // Calling a custom read-only SELECT named "batchFindAll" / "saveReport" must NOT invalidate cache.
        assertEquals(1, dao.batchFindAll().size());
        assertEquals(1L, dao.saveReport());
        assertEquals("v1", dao.findName(1L), "Read-only custom @Query must not inherit type-level @RefreshCache");

        // Explicit method-level @RefreshCache(enabled = true) on a read query still invalidates when explicitly declared.
        assertEquals(1L, dao.explicitRefreshRead());
        assertEquals("v2", dao.findName(1L));
    }

    // =========================================================================
    // [BUG-HIGH 3] CrudReadOps.refresh & batchRefresh bypass both caches
    // =========================================================================

    @Test
    void refreshAndBatchRefresh_bypassDaoCacheAndLocalThreadCache() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'v1', 'C1'), (2, 'v1', 'C2')");
        }

        final BroadCacheRefreshDao dao = JdbcUtil.createDao(BroadCacheRefreshDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        // Populate DAO result cache.
        final Item first = dao.get(1L).get();
        final Item second = dao.get(2L).get();
        assertEquals("v1", first.getName());
        assertEquals("v1", second.getName());

        try (Statement st = keeper.createStatement()) {
            st.execute("UPDATE rf_item SET name = 'v2' WHERE id IN (1, 2)");
        }

        // Regular get() still sees the cached row.
        assertEquals("v1", dao.get(1L).get().getName());

        // Built-in refresh() and batchRefresh() must bypass DAO cache and read fresh DB values.
        assertTrue(dao.refresh(first));
        assertEquals("v2", first.getName());

        assertEquals(1, dao.batchRefresh(List.of(second)));
        assertEquals("v2", second.getName());

        // Also verify bypass inside localThreadCache_TL (openDaoCacheScope).
        try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope()) {
            assertEquals("v2", dao.get(1L).get().getName());

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE rf_item SET name = 'v3' WHERE id IN (1, 2)");
            }

            assertEquals("v2", dao.get(1L).get().getName());
            assertTrue(dao.refresh(first));
            assertEquals("v3", first.getName());
            assertEquals(1, dao.batchRefresh(List.of(second)));
            assertEquals("v3", second.getName());
        }
    }

    @Test
    void explicitCacheResultOnRefreshOrBatchRefresh_rejectedAtCreation() throws SQLException {
        final DataSource ds = mockMetaDataSource();
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedRefreshDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedBatchRefreshDao.class, ds));
    }

    // =========================================================================
    // [BUG-HIGH 4] @MappedByKey, @MergedById, @PrefixFieldMapping, @FetchColumnByEntityClass
    // =========================================================================

    @Test
    void resultMappingAnnotations_rejectedOnDefaultMethodsBuiltInReDeclarationsAndNonQueryStatements() throws SQLException {
        final DataSource ds = mockMetaDataSource();

        // Rejected on default methods
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultMergedByIdDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultPrefixMappingDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(EmptyDefaultPrefixDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(EmptyBuiltInPrefixDao.class, ds));
        assertTrue(JdbcUtil.createDao(EmptyQueryPrefixDao.class, dataSource).read().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(DefaultFetchColumnDao.class, ds));

        // Rejected on abstract re-declarations of built-in DAO methods (both abstract and default built-ins)
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInMergedByIdDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractBuiltInPrefixMappingDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(AbstractReDeclaredDefaultBuiltInPrefixDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(FetchColumnBuiltInExtractorDao.class, ds));

        // @FetchColumnByEntityClass IS honored on abstract re-declarations of built-in query(Condition) / query(Collection, Condition)
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_enum_item (id, status) VALUES (1, 'A')");
        }
        final FetchColumnReDeclaredCheckedDao checkedDao = JdbcUtil.createDao(FetchColumnReDeclaredCheckedDao.class, dataSource);
        final Dataset checkedAll = checkedDao.query(Filters.alwaysTrue());
        assertTrue("status".equalsIgnoreCase(checkedAll.getColumnName(1)), checkedAll.getColumnName(1));
        assertInstanceOf(String.class, checkedAll.get(0, 1));
        assertEquals("A", checkedAll.get(0, 1));
        final Dataset checkedSelected = checkedDao.query(List.of("id", "status"), Filters.alwaysTrue());
        assertEquals(PlainEnum.A, checkedSelected.get(0, 1));

        final FetchColumnReDeclaredUncheckedDao uncheckedDao = JdbcUtil.createDao(FetchColumnReDeclaredUncheckedDao.class, dataSource);
        final Dataset uncheckedAll = uncheckedDao.query(Filters.alwaysTrue());
        assertEquals(PlainEnum.A, uncheckedAll.get(0, 1));
        final Dataset uncheckedSelected = uncheckedDao.query(List.of("id", "status"), Filters.alwaysTrue());
        assertInstanceOf(String.class, uncheckedSelected.get(0, 1));
        assertEquals("A", uncheckedSelected.get(0, 1));

        // Rejected on non-query (INSERT/UPDATE/DELETE) abstract @Query methods
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WriteMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WriteMergedByIdDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WritePrefixMappingDao.class, ds));
    }

    @Test
    void prefixFieldMapping_returnTypeValidationAndMappedByKeyPublicConstructorChecks() throws SQLException {
        final DataSource ds = mockMetaDataSource();

        // Invalid @PrefixFieldMapping return types (including non-list Collection methods)
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixNullableDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixMapWithoutMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixQueryForSingleOptionalDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixQueryForUniqueOptionalDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixAbstractSupertypeDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixSinglePrefixListDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrefixFindFirstListDao.class, ds));

        // Valid @PrefixFieldMapping return types: concrete entity subtype, concrete bean supertype,
        // non-List Collection (Set<Item>), and explicit op = QueryOperation.list overriding a single-query prefix
        assertDoesNotThrow(() -> JdbcUtil.createDao(PrefixSubtypeAndConcreteSupertypeDao.class, ds));
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'alpha', 'A1')");
        }
        final PrefixValidCollectionAndExplicitListDao validCollectionDao = JdbcUtil.createDao(PrefixValidCollectionAndExplicitListDao.class, dataSource);
        final Set<Item> itemSet = validCollectionDao.readSet();
        assertEquals(1, itemSet.size());
        final Item setItem = itemSet.iterator().next();
        assertEquals("alpha", setItem.getName());
        assertEquals("A1", setItem.getCode());

        final List<Item> itemList = validCollectionDao.getItems();
        assertEquals(1, itemList.size());
        assertEquals("alpha", itemList.get(0).getName());
        assertEquals("A1", itemList.get(0).getCode());

        // @MappedByKey(mapClass) requires public concrete class with public no-arg constructor
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PackagePrivateMapMappedByKeyDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(PrivateCtorMapMappedByKeyDao.class, ds));
    }

    // =========================================================================
    // [BUG-HIGH 5] Primitive return type on custom @Query entity INSERT returning null
    // =========================================================================

    @Test
    void customEntityInsertReturningPrimitiveLong_whenNoRowInsertedAndEntityIdNull_returnsZeroWithoutNpe() throws SQLException {
        final PrimitiveInsertDao dao = JdbcUtil.createDao(PrimitiveInsertDao.class, dataSource);
        final Item entity = item(null, "ghost", "G0");
        assertEquals(0L, dao.insertNoOp(entity));
        assertNull(entity.getId());
    }

    // =========================================================================
    // [BUG-HIGH 6] CacheKeyBindings.safeJsonBeanKeys
    // =========================================================================

    @Test
    void cacheKeyBindings_jsonModeRejectsNonBeansAndUnsafeEnumFields() throws Exception {
        final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
        final Constructor<?> ctor = bindingsClass.getDeclaredConstructor(boolean.class);
        ctor.setAccessible(true);
        final Method collect = bindingsClass.getDeclaredMethod("collect", Object.class, int.class);
        collect.setAccessible(true);

        // Non-bean objects must be rejected in JSON mode.
        for (final Object nonBean : List.of(Pair.of("a", "b"), Tuple.of("a", 1), Holder.of("x"), new AtomicReference<>("y"), new PlainNonBean("z"))) {
            final Object bindings = ctor.newInstance(true);
            assertFalse((boolean) collect.invoke(bindings, nonBean, 0), "Non-bean must be rejected in JSON key mode: " + nonBean.getClass().getName());
        }

        // Polymorphic Enum.class, @JsonXmlConfig enum, and custom toString() enum fields must be rejected in JSON mode.
        assertFalse((boolean) collect.invoke(ctor.newInstance(true), new PolymorphicEnumBean(PlainEnum.A), 0));
        assertFalse((boolean) collect.invoke(ctor.newInstance(true), new JsonConfiguredEnumBean(JsonConfiguredEnum.A), 0));
        assertFalse((boolean) collect.invoke(ctor.newInstance(true), new CustomToStringEnumBean(CollidingEnum.FIRST), 0));
        assertFalse((boolean) collect.invoke(ctor.newInstance(true), new ConstantBodyEnumBean(BodyToStringEnum.X), 0));

        // Bean with a plain concrete enum (default Enum.toString()) remains cacheable in JSON mode.
        assertTrue((boolean) collect.invoke(ctor.newInstance(true), new SafeEnumBean(PlainEnum.A), 0));
    }

    // =========================================================================
    // [BUG-HIGH 7] isImmutableCacheValue explicit allowlist
    // =========================================================================

    @Test
    void isImmutableCacheValue_explicitAllowlistRejectsMutableImmutableImplementations() throws Exception {
        final Method isImmutable = DaoImpl.class.getDeclaredMethod("isImmutableCacheValue", Object.class);
        isImmutable.setAccessible(true);

        // Truly immutable values
        assertTrue((boolean) isImmutable.invoke(null, new Object[] { null }));
        assertTrue((boolean) isImmutable.invoke(null, "abc"));
        assertTrue((boolean) isImmutable.invoke(null, 42L));
        assertTrue((boolean) isImmutable.invoke(null, BigInteger.TEN));
        assertTrue((boolean) isImmutable.invoke(null, BigDecimal.ONE));
        assertTrue((boolean) isImmutable.invoke(null, UUID.randomUUID()));
        assertTrue((boolean) isImmutable.invoke(null, PlainEnum.A));
        assertTrue((boolean) isImmutable.invoke(null, u.Optional.empty()));
        assertTrue((boolean) isImmutable.invoke(null, u.Nullable.empty()));
        assertTrue((boolean) isImmutable.invoke(null, u.Nullable.of(null)));
        assertTrue((boolean) isImmutable.invoke(null, java.util.Optional.empty()));
        assertTrue((boolean) isImmutable.invoke(null, u.OptionalInt.of(7)));
        assertTrue((boolean) isImmutable.invoke(null, u.OptionalLong.of(9L)));
        assertTrue((boolean) isImmutable.invoke(null, java.util.OptionalInt.of(3)));

        // Non-immutable / mutable-holding values (including Immutable implementations & BigDecimal subclass)
        assertFalse((boolean) isImmutable.invoke(null, u.Optional.of(new ArrayList<>(List.of("a")))));
        assertFalse((boolean) isImmutable.invoke(null, u.Nullable.of("x")));
        assertFalse((boolean) isImmutable.invoke(null, new MutableImmutable(new ArrayList<>(List.of("x")))));
        assertFalse((boolean) isImmutable.invoke(null, new CustomBigDecimal("1.0")));
    }

    // =========================================================================
    // [BUG-MED 8] @CacheResult(enabled = true) on write methods
    // =========================================================================

    @Test
    void typeLevelCacheResultWildcard_skipsWritesWithoutPoisoningHasCacheResult() throws SQLException {
        // Broad type-level @CacheResult(filter = ".*") on NonUpdateCrudDao must skip void save(T) and Long insert(T).
        final BroadCacheRefreshDao dao = JdbcUtil.createDao(BroadCacheRefreshDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        final Long id1 = dao.insert(item(null, "n1", "c1"));
        final Long id2 = dao.insert(item(null, "n2", "c2"));
        assertNotEquals(id1, id2);
        dao.save(item(null, "n3", "c3"));
        assertEquals(3, dao.count(Filters.alwaysTrue()));

        // Type-level @CacheResult matching ONLY write methods leaves hasCacheResult == false, so @RefreshCache fails.
        final DataSource ds = mockMetaDataSource();
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(WriteOnlyCacheFilterWithRefreshDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedWriteMethodDao.class, ds));
    }

    // =========================================================================
    // [BUG-MED 9] @OutParameter validation & scale()/typeName()
    // =========================================================================

    @Test
    void outParameter_validationAndScaleTypeNameRegistration() throws SQLException {
        final DataSource metaDs = mockMetaDataSource();

        // Negative position alongside name (position = -2)
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NegativePositionWithNameOutDao.class, metaDs));
        // Mixing named and positional @OutParameter
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(MixedStyleOutDao.class, metaDs));
        // Invalid scale < -1
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidScaleOutDao.class, metaDs));
        // Blank typeName
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankTypeNameOutDao.class, metaDs));
        // Both scale and typeName set (including scale = 0)
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BothScaleAndTypeNameOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ZeroScaleAndTypeNameOutDao.class, metaDs));

        // Verify scale() (including scale = 0) and typeName() forward to the matching CallableStatement.registerOutParameter overloads.
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement cs = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(cs);
        when(cs.getConnection()).thenReturn(conn);
        when(cs.getUpdateCount()).thenReturn(-1);

        final ScaleAndTypeNameOutDao dao = JdbcUtil.createDao(ScaleAndTypeNameOutDao.class, ds);
        dao.positionalOut();
        verify(cs).registerOutParameter(1, Types.DECIMAL, 2);
        verify(cs).registerOutParameter(2, Types.STRUCT, "SCHEMA.ADDR");

        dao.namedOut();
        verify(cs).registerOutParameter("amount", Types.NUMERIC, 4);
        verify(cs).registerOutParameter("payload", Types.ARRAY, "SCHEMA.IDS");

        dao.positionalZeroScaleOut();
        verify(cs).registerOutParameter(1, Types.DECIMAL, 0);

        dao.namedZeroScaleOut();
        verify(cs).registerOutParameter("whole", Types.NUMERIC, 0);
    }

    // =========================================================================
    // [BUG-MED 10] collectionAsSingleParameter=true & single Calendar/AtomicBoolean
    // =========================================================================

    @Test
    void positionalSingleParam_acceptsCollectionAsSingleParameterAndScalarWithAccessors() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_param_test (ts_col, bool_col, json_col) VALUES (NULL, FALSE, NULL)");
        }

        final PositionalSingleParamDao dao = JdbcUtil.createDao(PositionalSingleParamDao.class, dataSource);

        final Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(1_700_000_000_000L);
        assertEquals(1, dao.updateCalendar(cal));
        assertEquals(1, dao.updateAtomicBoolean(new AtomicBoolean(true)));
        assertEquals(1, dao.updateBeanAsSingleParam(item(7L, "alpha", "C7")));

        try (Statement st = keeper.createStatement();
             ResultSet rs = st.executeQuery("SELECT ts_col, bool_col, json_col FROM rf_param_test")) {
            assertTrue(rs.next());
            assertEquals(new Timestamp(cal.getTimeInMillis()), rs.getTimestamp(1));
            assertTrue(rs.getBoolean(2));
            assertTrue(rs.getString(3).contains("alpha"), rs.getString(3));
        }

        assertEquals(1, dao.updateMapAsSingleParam(Map.of("k", "v1")));
        try (Statement st = keeper.createStatement();
             ResultSet rs = st.executeQuery("SELECT json_col FROM rf_param_test")) {
            assertTrue(rs.next());
            assertTrue(rs.getString(1).contains("v1"), rs.getString(1));
        }
    }

    // =========================================================================
    // [BUG-MED 11] scanRowClauses, stripTrailingRowClauses, handleLimit
    // =========================================================================

    @Test
    void rowClauses_handlesPostgresCastMysqlDashH2SlashAndPreScannedLimit() throws Exception {
        final Method strip = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", SqlExpression.class);
        strip.setAccessible(true);

        final Class<?> rowSyntaxClass = Class.forName(DaoImpl.class.getName() + "$RowSyntax");
        final Object standardSyntax = rowSyntaxClass.getDeclaredField("STANDARD").get(null);
        final Method scan = DaoImpl.class.getDeclaredMethod("scanRowClauses", String.class, rowSyntaxClass,
                Class.forName("com.landawn.abacus.jdbc.dao.DaoBase"));
        scan.setAccessible(true);
        final Class<?> rowClausesClass = Class.forName(DaoImpl.class.getName() + "$RowClauses");
        final Method isLimited = rowClausesClass.getDeclaredMethod("limited");
        isLimited.setAccessible(true);
        final Method isOrdered = rowClausesClass.getDeclaredMethod("ordered");
        isOrdered.setAccessible(true);

        // PostgreSQL :: cast to types named offset/limit/fetch must NOT set limited = true.
        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::offset + 1 > 0", standardSyntax, null)));
        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::limit + 1 > 0", standardSyntax, null)));
        assertFalse((boolean) isLimited.invoke(scan.invoke(null, "x::fetch FIRST", standardSyntax, null)));

        // PostgreSQL :: cast must not turn ":text" into a named parameter, while named params before LIMIT still limit.
        final Object pgScanned = scan.invoke(null, "id::text = '1' ORDER BY id LIMIT 5", standardSyntax, null);
        assertTrue((boolean) isOrdered.invoke(pgScanned));
        assertTrue((boolean) isLimited.invoke(pgScanned));
        assertTrue((boolean) isLimited.invoke(scan.invoke(null, "id = :param LIMIT 5", standardSyntax, null)));

        final SqlExpression pgExpr = Filters.expr("id::text = '1' ORDER BY id LIMIT 5");
        final SqlExpression pgStripped = (SqlExpression) strip.invoke(null, pgExpr);
        assertEquals("id::text = '1'", pgStripped.literal());

        // MySQL "--x" (no space after --) makes comment boundary dialect-dependent -> preserved rather than wrongly stripped.
        final SqlExpression mysqlAmbiguous = Filters.expr("id > 0 --comment\n ORDER BY id");
        assertEquals(mysqlAmbiguous, strip.invoke(null, mysqlAmbiguous));

        // H2 "//" line comment makes comment boundary dialect-dependent -> preserved rather than wrongly stripped.
        final SqlExpression h2Ambiguous = Filters.expr("id > 0 // ORDER BY id");
        assertEquals(h2Ambiguous, strip.invoke(null, h2Ambiguous));

        // handleLimit with a pre-scanned RowClauses(limited=true) on a Criteria without literal WHERE must not append a second LIMIT.
        final Constructor<?> rowClausesCtor = rowClausesClass.getDeclaredConstructor(int.class, int.class, boolean.class, int.class, String.class);
        rowClausesCtor.setAccessible(true);
        final Object preScannedLimited = rowClausesCtor.newInstance(10, 18, true, 10, null);
        final Method handleLimit = DaoImpl.class.getDeclaredMethod("handleLimit", Condition.class, int.class, boolean.class, rowClausesClass);
        handleLimit.setAccessible(true);

        final Criteria criteriaWithHaving = Criteria.builder().where(Filters.eq("code", "A")).groupBy("id").having("COUNT(*) > 0 ORDER BY id LIMIT 3").build();
        final Condition result = (Condition) handleLimit.invoke(null, criteriaWithHaving, 10, false, preScannedLimited);
        assertEquals(criteriaWithHaving, result);
        assertNull(((Criteria) result).limit());
    }

    // =========================================================================
    // [BUG-MED 12] Void.class return type support
    // =========================================================================

    @Test
    void voidWrapperReturnType_supportedForCustomInsertBatchInsertUpdateAndProcedure() throws SQLException {
        final VoidReturnDao dao = JdbcUtil.createDao(VoidReturnDao.class, dataSource);

        assertNull(dao.insertOne(item(1L, "a", "A")));
        assertNull(dao.insertBatch(List.of(item(2L, "b", "B"), item(3L, "c", "C"))));
        assertNull(dao.insertBatch(List.of()));
        assertNull(dao.updateName("a2", 1L));
        assertEquals("a2", dao.get(1L).get().getName());
        assertEquals(3, dao.count(Filters.alwaysTrue()));

        // No-ID entity INSERT returning Void executes cleanly and returns null.
        final NoIdVoidInsertDao noIdDao = JdbcUtil.createDao(NoIdVoidInsertDao.class, dataSource);
        final NoIdEntity noIdEntity = new NoIdEntity();
        noIdEntity.setVal("saved-no-id");
        assertNull(noIdDao.insertNoId(noIdEntity));
        try (Statement st = keeper.createStatement();
             ResultSet rs = st.executeQuery("SELECT val FROM rf_no_id")) {
            assertTrue(rs.next());
            assertEquals("saved-no-id", rs.getString(1));
        }

        // Procedure returning Void actually executes as an update (CallableStatement.executeUpdate()) and returns null.
        final DataSource mockDs = mock(DataSource.class);
        final Connection mockConn = mock(Connection.class);
        final CallableStatement mockCs = mock(CallableStatement.class);
        when(mockDs.getConnection()).thenReturn(mockConn);
        when(mockConn.prepareCall(anyString())).thenReturn(mockCs);
        when(mockCs.getConnection()).thenReturn(mockConn);
        when(mockCs.executeUpdate()).thenReturn(1);
        final VoidReturnDao procDao = JdbcUtil.createDao(VoidReturnDao.class, mockDs);
        assertNull(procDao.runProcedure());
        verify(mockCs).executeUpdate();
    }

    // =========================================================================
    // [BUG-MED 13] CacheKeyBindings.collectCondition handles Limit
    // =========================================================================

    @Test
    void jsonCacheBypassesContainerOperandsWithoutChangingTheirBindingOrder() throws SQLException {
        class NumberSet extends AbstractSet<Number> {
            private final boolean alternate;
            private int iterations;

            NumberSet(final boolean alternate) {
                this.alternate = alternate;
            }

            @Override
            public Iterator<Number> iterator() {
                iterations++;
                return (alternate ? (iterations % 2 == 1 ? List.<Number> of(1, 2L) : List.<Number> of(2L, 1)) : List.<Number> of(2, 1L)).iterator();
            }

            @Override
            public int size() {
                return 2;
            }
        }

        try (MockedStatic<ParserFactory> parserFactory = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS);
             Statement st = keeper.createStatement()) {
            parserFactory.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            st.execute("INSERT INTO rf_item (id, code) VALUES (1, '[1, 2]'), (2, '[2, 1]')");
            final JsonLimitCacheDao dao = JdbcUtil.createDao(JsonLimitCacheDao.class, dataSource,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final NumberSet changing = new NumberSet(true);
            final NumberSet fixed = new NumberSet(false);
            assertEquals(1L, dao.list(Filters.eq("code", changing)).getFirst().getId());
            assertEquals(2L, dao.list(Filters.eq("code", fixed)).getFirst().getId());
            assertEquals(1, changing.iterations);
            assertEquals(1, fixed.iterations);
        }
    }

    @Test
    void cacheKeyBindings_jsonModeAcceptsCriteriaWithLimitAndKeepsDistinctCacheKeys() throws Exception {
        final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
        final Constructor<?> ctor = bindingsClass.getDeclaredConstructor(boolean.class);
        ctor.setAccessible(true);
        final Method collect = bindingsClass.getDeclaredMethod("collect", Object.class, int.class);
        collect.setAccessible(true);

        final Criteria c10 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(10).build();
        final Criteria c20 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(20).build();

        assertTrue((boolean) collect.invoke(ctor.newInstance(true), c10, 0));
        assertTrue((boolean) collect.invoke(ctor.newInstance(true), c20, 0));
        try (MockedStatic<ParserFactory> parserFactory = Mockito.mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
            parserFactory.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            final String jsonKey10 = JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { c10 }, JdbcUtil.logger);
            final String jsonKey20 = JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { c20 }, JdbcUtil.logger);
            assertNotNull(jsonKey10);
            assertNotNull(jsonKey20);
            assertNotEquals(jsonKey10, jsonKey20, "Criteria with different Limit counts must produce distinct JSON cache keys");

            final Criteria cB10 = Criteria.builder().where(Filters.eq("code", "B")).orderBy("id").limit(10).build();
            assertNotEquals(jsonKey10, JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { cB10 }, JdbcUtil.logger),
                    "Criteria with different WHERE values must produce distinct JSON cache keys");

            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.and(Filters.eq("code", "A")) }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.and(Filters.eq("code", "B")) }, JdbcUtil.logger),
                    "And conditions with different predicates must produce distinct JSON cache keys");
            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.in("code", List.of("A")) }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.in("code", List.of("B")) }, JdbcUtil.logger),
                    "In conditions with different values must produce distinct JSON cache keys");
            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { List.of(c10) }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { List.of(c20) }, JdbcUtil.logger),
                    "Lists containing distinct Criteria must produce distinct JSON cache keys");
            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Map.of("k", c10) }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { Map.of("k", c20) }, JdbcUtil.logger),
                    "Maps containing distinct Criteria must produce distinct JSON cache keys");
            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { java.util.Optional.of(c10) }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { java.util.Optional.of(c20) }, JdbcUtil.logger),
                    "Optionals containing distinct Criteria must produce distinct JSON cache keys");
            assertNotEquals(
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { new Object[] { c10 } }, JdbcUtil.logger),
                    JdbcUtil.createCacheKey("rf_item", "JsonLimitCacheDao.list", "1", new Object[] { new Object[] { c20 } }, JdbcUtil.logger),
                    "Object arrays containing distinct Criteria must produce distinct JSON cache keys");

            // End-to-end JSON-cached DAO read with different Limit values must not collide when Kryo is unavailable.
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'n1', 'A'), (2, 'n2', 'A'), (3, 'n3', 'A')");
            }
            final JsonLimitCacheDao jsonKeyDao = JdbcUtil.createDao(JsonLimitCacheDao.class, dataSource,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final Criteria limit1 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(1).build();
            final Criteria limit2 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(2).build();

            assertEquals(1, jsonKeyDao.list(limit1).size());
            assertEquals(2, jsonKeyDao.list(limit2).size());

            try (Statement st = keeper.createStatement()) {
                st.execute("DELETE FROM rf_item");
            }
            assertEquals(1, jsonKeyDao.list(limit1).size(), "limit(1) result must remain cached independently in JSON cache-key mode");
            assertEquals(2, jsonKeyDao.list(limit2).size(), "limit(2) result must remain cached independently in JSON cache-key mode");
        }

        // End-to-end JSON-cached DAO read with different Limit values must also work with default (Kryo) cache keys.
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'n1', 'A'), (2, 'n2', 'A'), (3, 'n3', 'A')");
        }
        final JsonLimitCacheDao dao = JdbcUtil.createDao(JsonLimitCacheDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        final Criteria limit1 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(1).build();
        final Criteria limit2 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(2).build();

        assertEquals(1, dao.list(limit1).size());
        assertEquals(2, dao.list(limit2).size());

        try (Statement st = keeper.createStatement()) {
            st.execute("DELETE FROM rf_item");
        }
        assertEquals(1, dao.list(limit1).size(), "limit(1) result must remain cached independently");
        assertEquals(2, dao.list(limit2).size(), "limit(2) result must remain cached independently");
    }

    // =========================================================================
    // [BUG-MED 14] createQueryFunctionByMethod procedure branch
    // =========================================================================

    @Test
    void procedureDispatch_defaultOutParamResultCollectionReturnsAndInvertedDatasetChecks() throws SQLException {
        final DataSource metaDs = mockMetaDataSource();

        // Valid: op = DEFAULT with OutParamResult, Collection returns for listAll/queryAll, and RowDataset/Cloneable/Object supertypes
        // (the old inverted Dataset.class.isAssignableFrom(type) check wrongly rejected Object/Cloneable supertypes)
        assertDoesNotThrow(() -> JdbcUtil.createDao(ValidProcedureEnhancementsDao.class, metaDs));

        // Invalid: non-Dataset element types where RowDataset is not assignable to the declared type
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetQueryAllTupleDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetStreamAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetTupleDao.class, metaDs));

        // Invalid: cross-operation Tuple2 mismatches
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleListWithDatasetDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleQueryWithListDao.class, metaDs));

        // Invalid: incompatible Collection return types that cannot accept ArrayList for listAll / queryAll
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSetListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidQueueListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSetQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidQueueQueryAllDao.class, metaDs));

        // Verify op = DEFAULT with Jdbc.OutParamResult actually calls executeAndGetOutParameters().
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement cs = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(cs);
        when(cs.getConnection()).thenReturn(conn);
        when(cs.getUpdateCount()).thenReturn(-1);
        when(cs.getInt(1)).thenReturn(99);

        final ValidProcedureEnhancementsDao dao = JdbcUtil.createDao(ValidProcedureEnhancementsDao.class, ds);
        final Jdbc.OutParamResult out = dao.defaultOutParamResult();
        assertEquals(99, (Integer) out.getOutParamValue(1));
    }

    // =========================================================================
    // [BUG-MED 15] JSON cache copy preserves Dataset column types in containers/holders
    // =========================================================================

    @Test
    void jsonCacheCopy_preservesDatasetColumnTypesInsideContainersAndHolders() throws SQLException {
        final JsonDatasetCacheDao dao = JdbcUtil.createDao(JsonDatasetCacheDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        // First call caches (counter == 1); second call must hit cache (counter stays 1) and return JSON copy.
        JSON_DATASET_CALLS.set(0);
        final List<Dataset> listFirst = dao.listDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final List<Dataset> listCached = dao.listDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second listDatasets() call must be a genuine cache hit");
        assertNotSame(listFirst.get(0), listCached.get(0));
        assertInstanceOf(Long.class, listCached.get(0).getColumn(0).get(0));
        assertEquals(42L, listCached.get(0).getColumn(0).get(0));

        JSON_DATASET_CALLS.set(0);
        final Map<String, Dataset> mapFirst = dao.mapDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final Map<String, Dataset> mapCached = dao.mapDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second mapDatasets() call must be a genuine cache hit");
        assertNotSame(mapFirst.get("k"), mapCached.get("k"));
        assertInstanceOf(Long.class, mapCached.get("k").getColumn(0).get(0));
        assertEquals(42L, mapCached.get("k").getColumn(0).get(0));

        JSON_DATASET_CALLS.set(0);
        final Map<Dataset, String> mapKeyFirst = dao.mapKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final Map<Dataset, String> mapKeyCached = dao.mapKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second mapKeyDatasets() call must be a genuine cache hit");
        final Dataset origKey = mapKeyFirst.keySet().iterator().next();
        final Dataset cachedKey = mapKeyCached.keySet().iterator().next();
        assertNotSame(origKey, cachedKey);
        assertInstanceOf(Long.class, cachedKey.getColumn(0).get(0));
        assertEquals(42L, cachedKey.getColumn(0).get(0));
        assertEquals("v", mapKeyCached.get(cachedKey));
        assertEquals("v", mapKeyCached.get(origKey));

        JSON_DATASET_CALLS.set(0);
        final Map<Object, Object> mapObjKeyFirst = dao.mapObjectKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final Map<Object, Object> mapObjKeyCached = dao.mapObjectKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second mapObjectKeyDatasets() call must be a genuine cache hit");
        final Object origObjKey = mapObjKeyFirst.keySet().iterator().next();
        final Object cachedObjKey = mapObjKeyCached.keySet().iterator().next();
        assertInstanceOf(Dataset.class, cachedObjKey);
        assertNotSame(origObjKey, cachedObjKey);
        assertInstanceOf(Long.class, ((Dataset) cachedObjKey).getColumn(0).get(0));
        assertEquals(42L, ((Dataset) cachedObjKey).getColumn(0).get(0));
        assertEquals("v", mapObjKeyCached.get(cachedObjKey));
        assertEquals("v", mapObjKeyCached.get(origObjKey));

        JSON_DATASET_CALLS.set(0);
        final Map<List<Dataset>, String> mapListKeyFirst = dao.mapListKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final Map<List<Dataset>, String> mapListKeyCached = dao.mapListKeyDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second mapListKeyDatasets() call must be a genuine cache hit");
        final List<Dataset> origListKey = mapListKeyFirst.keySet().iterator().next();
        final List<Dataset> cachedListKey = mapListKeyCached.keySet().iterator().next();
        assertNotSame(origListKey, cachedListKey);
        assertNotSame(origListKey.get(0), cachedListKey.get(0));
        assertInstanceOf(Long.class, cachedListKey.get(0).getColumn(0).get(0));
        assertEquals(42L, cachedListKey.get(0).getColumn(0).get(0));
        assertEquals("v", mapListKeyCached.get(cachedListKey));
        assertEquals("v", mapListKeyCached.get(origListKey));

        JSON_DATASET_CALLS.set(0);
        final Dataset[] arrFirst = dao.arrayDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final Dataset[] arrCached = dao.arrayDatasets();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second arrayDatasets() call must be a genuine cache hit");
        assertNotSame(arrFirst[0], arrCached[0]);
        assertInstanceOf(Long.class, arrCached[0].getColumn(0).get(0));
        assertEquals(42L, arrCached[0].getColumn(0).get(0));

        JSON_DATASET_CALLS.set(0);
        final u.Optional<Dataset> optFirst = dao.optionalDataset();
        assertEquals(1, JSON_DATASET_CALLS.get());
        final u.Optional<Dataset> optCached = dao.optionalDataset();
        assertEquals(1, JSON_DATASET_CALLS.get(), "Second optionalDataset() call must be a genuine cache hit");
        assertNotSame(optFirst.get(), optCached.get());
        assertInstanceOf(Long.class, optCached.get().getColumn(0).get(0));
        assertEquals(42L, optCached.get().getColumn(0).get(0));

        JSON_DATASET_CALLS.set(0);
        final Dataset nullable = dao.nullableDataset().get();
        final Dataset nullableCopy = dao.nullableDataset().get();
        assertNotSame(nullable, nullableCopy);
        assertEquals(42L, nullableCopy.getColumn(0).get(0));
        final Dataset optional = dao.jdkOptionalDataset().orElseThrow();
        final Dataset optionalCopy = dao.jdkOptionalDataset().orElseThrow();
        assertNotSame(optional, optionalCopy);
        assertEquals(42L, optionalCopy.getColumn(0).get(0));
        assertEquals(2, JSON_DATASET_CALLS.get());
    }

    // =========================================================================
    // [BUG-MED 16] Join-entity DAO dataSource() pinned across chunks/calls
    // =========================================================================

    @Test
    void joinLoadAndDelete_pinRoutedJoinDaoDataSourceAcrossAllChunks() throws SQLException {
        final JdbcDataSource secondDs = new JdbcDataSource();
        secondDs.setURL("jdbc:h2:mem:dao_impl_rf_second_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection secondKeeper = secondDs.getConnection();
             Statement st1 = keeper.createStatement();
             Statement st2 = secondKeeper.createStatement()) {
            st2.execute("CREATE TABLE rf_item (id BIGINT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64), note VARCHAR(64))");
            st2.execute("CREATE TABLE rf_child (id BIGINT PRIMARY KEY, item_id BIGINT, label VARCHAR(64))");

            final int count = JdbcUtil.DEFAULT_BATCH_SIZE + 1;
            st1.execute("INSERT INTO rf_child (id, item_id, label) VALUES (1, 1, 'first'), (2, " + count + ", 'last')");

            ROUTED_CHILD_DS_FIRST.set(dataSource);
            ROUTED_CHILD_DS_SECOND.set(secondDs);
            ROUTED_CHILD_DS_CALLS.set(0);
            ROUTED_CHILD_SWITCH.set(false);

            try {
                // Register routed child DAO matching dataSource on initial lookup.
                JdbcUtil.createDao(RoutedChildDao.class, dataSource);
                final ParentJoinDao parentDao = JdbcUtil.createDao(ParentJoinDao.class, dataSource);

                final List<Item> owners = new ArrayList<>(count);
                for (int i = 1; i <= count; i++) {
                    owners.add(item((long) i, "o" + i, "c" + i));
                }

                // Switch after lookup: pinning must keep EVERY batch chunk on dataSource (not secondDs).
                ROUTED_CHILD_SWITCH.set(true);
                parentDao.loadJoinEntities(owners, "children", null);

                assertEquals(1, owners.get(0).getChildren().size());
                assertEquals("first", owners.get(0).getChildren().get(0).getLabel());
                assertEquals(1, owners.get(count - 1).getChildren().size());
                assertEquals("last", owners.get(count - 1).getChildren().get(0).getLabel());

                // Single delete also stays pinned to dataSource.
                ROUTED_CHILD_DS_CALLS.set(0);
                assertEquals(1, parentDao.deleteJoinEntities(owners.get(0), "children"));
            } finally {
                ROUTED_CHILD_SWITCH.set(false);
                ROUTED_CHILD_DS_FIRST.remove();
                ROUTED_CHILD_DS_SECOND.remove();
                st2.execute("SHUTDOWN");
            }
        }
    }

    // =========================================================================
    // [BUG-MED 17] default @Query + String... sqls does not mutate shared args
    // =========================================================================

    @Test
    void defaultMethodMultiSql_doesNotMutateSharedArgsArray() throws SQLException {
        OBSERVED_AFTER_SQLS.set(null);
        final MultiSqlObservedDao dao = JdbcUtil.createDao(MultiSqlObservedDao.class, dataSource);

        final String[] callerVarargs = new String[0];
        assertEquals("SELECT 1|SELECT 2", dao.joinSqls(callerVarargs));

        // Handler's afterInvoke receives the original args array — its last element must still be callerVarargs (unchanged).
        assertEquals(0, OBSERVED_AFTER_SQLS.get().length);
    }

    // =========================================================================
    // [BUG-MED 18] CacheRefresh with writeLeavesTransaction (REQUIRES_NEW)
    // =========================================================================

    @Test
    void refreshCacheWithRequiresNewInsideOuterTransaction_invalidatesOnceNotTwice() throws SQLException {
        final AtomicInteger updateCount = new AtomicInteger();
        final Jdbc.DaoCache countingCache = new Jdbc.DaoCache() {
            private final Jdbc.DaoCache delegate = Jdbc.DaoCache.createByMap();

            @Override
            public Object get(final String k, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return delegate.get(k, p, a, s);
            }

            @Override
            public boolean put(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return delegate.put(k, r, p, a, s);
            }

            @Override
            public boolean put(final String k, final Object r, final long l, final long i, final Object p, final Object[] a,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return delegate.put(k, r, l, i, p, a, s);
            }

            @Override
            public void update(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                updateCount.incrementAndGet();
                delegate.update(k, r, p, a, s);
            }
        };

        final RequiresNewRefreshDao dao = JdbcUtil.createDao(RequiresNewRefreshDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(countingCache).build());

        try (SqlTransaction outer = JdbcUtil.beginTransaction(dataSource)) {
            dao.insertInNewTx(item(null, "rn", "RN"));
            assertEquals(1, updateCount.get(), "REQUIRES_NEW write invalidates immediately");
            outer.commit();
        }

        assertEquals(1, updateCount.get(), "Outer transaction commit must not trigger a spurious second invalidation");
    }

    // =========================================================================
    // [BUG-MED 19] batchInsert does not eagerly invoke idExtractor() on empty input
    // =========================================================================

    @Test
    void batchInsertOnEmptyInput_doesNotInvokeIdExtractor() throws SQLException {
        final FailingIdExtractorDao dao = JdbcUtil.createDao(FailingIdExtractorDao.class, dataSource);

        assertEquals(List.of(), dao.batchInsert(List.of(), 10));
        assertEquals(List.of(), dao.batchInsert(List.of(), List.of("name"), 10));
        assertEquals(List.of(), dao.batchInsert("INSERT INTO rf_item (name) VALUES (:name)", List.of(), 10));
    }

    // =========================================================================
    // [BUG-MED 20 & LOW 21] writeTarget rejects @Transient/@JoinedBy; case-insensitive raw duplicate & '=' check
    // =========================================================================

    @Test
    void writeTarget_rejectsTransientAndJoinedByAndAllowsMappedReadOnly() throws SQLException {
        final ItemCrudDao dao = JdbcUtil.createDao(ItemCrudDao.class, dataSource);
        final Item target = item(1L, "a", "A");

        assertThrows(IllegalArgumentException.class, () -> dao.insert(target, List.of("transientNote")));
        assertThrows(IllegalArgumentException.class, () -> dao.save(target, List.of("children")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), List.of("transientNote")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchSave(List.of(), List.of("children")));
        assertThrows(IllegalArgumentException.class, () -> dao.update(target, List.of("transientNote")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("children")));

        // Mapped @ReadOnly column remains writable when explicitly requested by property name.
        final Item withNote = item(null, "a", "A");
        withNote.setNote("explicit");
        final Long id = dao.insert(withNote, List.of("name", "note"));
        assertEquals("explicit", dao.get(id).get().getNote());

        // Case-insensitive duplicate unquoted raw SET column detection.
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("code = 'x'", "CODE = 'y'")));

        // Quoted case-sensitive columns ("Val" vs "val") remain distinct in checkPropNamesToUpdate while same-case duplicates are rejected.
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_quoted_cols (id, \"Val\", \"val\", note) VALUES (1, 'U1', 'L1', 'init')");
        }
        final QuotedCaseDao quotedDao = JdbcUtil.createDao(QuotedCaseDao.class, dataSource);
        final QuotedCaseEntity qEntity = new QuotedCaseEntity();
        qEntity.setId(1L);
        qEntity.setValUpper("U2");
        qEntity.setValLower("L2");
        assertEquals(1, quotedDao.update(qEntity, List.of("valUpper", "valLower", "note = 'ok'")));
        try (Statement st = keeper.createStatement();
             ResultSet rs = st.executeQuery("SELECT \"Val\", \"val\", note FROM rf_quoted_cols WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals("U2", rs.getString(1));
            assertEquals("L2", rs.getString(2));
            assertEquals("ok", rs.getString(3));
        }
        assertThrows(IllegalArgumentException.class, () -> quotedDao.update(qEntity, List.of("valUpper", "valUpper = 'dup'")));

        // Degenerate '=' expressions with blank LHS or RHS are not raw SET expressions.
        for (final String degenerate : List.of("=", " = ", "= 1", "a =", "   =   ")) {
            assertFalse(DaoImpl.isRawSetExpression(degenerate), degenerate);
        }
    }

    // =========================================================================
    // [LOW 22, 24, 25, 26, 28, 29, 30, 32, 35] Miscellaneous consistency & safety fixes
    // =========================================================================

    @Test
    void readOpsCountCondition_throwsArithmeticExceptionOnIntOverflow() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.getConnection()).thenReturn(conn);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn((long) Integer.MAX_VALUE + 1L);

        final ItemCrudDao dao = JdbcUtil.createDao(ItemCrudDao.class, ds);
        assertThrows(ArithmeticException.class, () -> dao.count(Filters.alwaysTrue()));
    }

    @Test
    void validateIdClass_acceptsSeidForCompositeIdEntity() throws SQLException {
        final CompositeSeidDao dao = JdbcUtil.createDao(CompositeSeidDao.class, dataSource);

        final CompositeEntity entity = new CompositeEntity();
        entity.setPartA(1L);
        entity.setPartB(2L);
        entity.setVal("v1");
        final Seid insertedId = dao.insert(entity);
        assertEquals(1L, insertedId.<Long> get("partA"));
        assertEquals(2L, insertedId.<Long> get("partB"));

        final Seid lookupId = Seid.of("rf_composite").set("partA", 1L).set("partB", 2L);
        final u.Optional<CompositeEntity> fetched = dao.get(lookupId);
        assertTrue(fetched.isPresent());
        assertEquals("v1", fetched.get().getVal());

        entity.setVal("v2");
        assertEquals(1, dao.update(entity));
        assertEquals("v2", dao.get(lookupId).get().getVal());

        assertEquals(1, dao.deleteById(lookupId));
        assertFalse(dao.get(lookupId).isPresent());
    }

    @Test
    void batchInsert_virtualMachineErrorDuringRestoreGeneratedIdsPropagatesAndRollsBack() throws SQLException {
        VM_ERROR_NEXT_ID.set(100L);
        final VmErrorBatchInsertDao dao = JdbcUtil.createDao(VmErrorBatchInsertDao.class, dataSource);

        final VmErrorRestoreEntity first = new VmErrorRestoreEntity();
        first.setName("ok");

        final VmErrorRestoreEntity second = new VmErrorRestoreEntity();
        second.setName(null); // violates NOT NULL constraint on rf_vm_err.name

        VmErrorRestoreEntity.THROW_ON_NULL_RESTORE.set(true);
        try {
            final StackOverflowError vmError = assertThrows(StackOverflowError.class, () -> dao.batchInsert(List.of(first, second), 10));
            assertEquals("restore-vm-error", vmError.getMessage());
            assertTrue(java.util.Arrays.stream(vmError.getSuppressed()).anyMatch(SQLException.class::isInstance),
                    "Original SQLException must be attached as suppressed on VirtualMachineError");
        } finally {
            VmErrorRestoreEntity.THROW_ON_NULL_RESTORE.set(false);
        }

        // Transaction rollback in finally must leave zero rows committed.
        try (Statement st = keeper.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM rf_vm_err")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1));
        }
    }

    @Test
    void enclosingIdSnapshotGenerate_invokesIdGetterOnceBeforeGeneratorAndRestoresOnRollback() throws Exception {
        final Class<?> snapshotClass = Class.forName(DaoImpl.class.getName() + "$EnclosingIdSnapshot");
        final Constructor<?> ctor = snapshotClass.getDeclaredConstructor(DataSource.class, Collection.class, List.class, BeanInfo.class);
        ctor.setAccessible(true);
        final Method generate = snapshotClass.getDeclaredMethod("generate", Throwables.Runnable.class);
        generate.setAccessible(true);

        final BeanInfo beanInfo = ParserUtil.getBeanInfo(CountingIdEntity.class);
        final CountingIdEntity entity = new CountingIdEntity();
        entity.idGetterCalls.set(0);

        final AtomicInteger callsInsideGenerator = new AtomicInteger(-1);
        try (SqlTransaction tx = JdbcUtil.beginTransaction(dataSource)) {
            final Object snapshot = ctor.newInstance(dataSource, List.of(entity), List.of("id"), beanInfo);
            final Throwables.Runnable<SQLException> generator = () -> {
                callsInsideGenerator.set(entity.idGetterCalls.get());
                entity.setId(99L);
            };
            generate.invoke(snapshot, generator);
            assertEquals(1, callsInsideGenerator.get(), "EnclosingIdSnapshot.generate must capture initial IDs with a single getter pass");
            assertEquals(2, entity.idGetterCalls.get(), "afterWrite records written value in one additional getter pass");
            assertEquals(99L, entity.id);
            tx.rollback();
        }
        assertNull(entity.id, "Rolling back enclosing transaction must restore initial null ID via copyInitialValues()");
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void bareBindWithDashParametersAndBlankBindAndIncompatibleHandlerValidation(@TempDir final Path tempDir) throws Exception {
        // 1. Blank @Bind("  ") rejected on plain named SQL and procedure SQL.
        final DataSource metaDs = mockMetaDataSource();
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankBindNamedSqlDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankBindProcedureSqlDao.class, metaDs));

        // 2. Widened @Handler(impl = IncompatibleStringHandler.class) rejected at DAO init with IllegalArgumentException.
        final IllegalArgumentException handlerEx = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createDao(IncompatibleHandlerDao.class, metaDs));
        assertTrue(handlerEx.getMessage().contains("java.lang.String"), handlerEx.getMessage());

        // 3. Bare @Bind compiled with -parameters works for named queries & stored procedures, and rejects @Bind String now
        //    when injectCurrentTimeParameters = true.
        final Path pkgDir = tempDir.resolve("com/landawn/abacus/jdbc");
        Files.createDirectories(pkgDir);
        final Path successSrc = pkgDir.resolve("BareBindSuccessDao.java");
        Files.writeString(successSrc, """
                package com.landawn.abacus.jdbc;
                import java.sql.SQLException;
                import com.landawn.abacus.jdbc.annotation.Bind;
                import com.landawn.abacus.jdbc.annotation.Query;
                import com.landawn.abacus.jdbc.dao.CrudDao;
                public interface BareBindSuccessDao extends CrudDao<DaoImplReviewFixesTest.Item, Long, BareBindSuccessDao> {
                    @Query("SELECT name FROM rf_item WHERE id = :itemId AND code = :itemCode")
                    String findNameByBareBind(@Bind long itemId, @Bind String itemCode) throws SQLException;

                    @Query(value = "{call sp_named(?)}", procedure = true)
                    int callProcByBareBind(@Bind String paramLabel) throws SQLException;
                }
                """);
        final Path reservedSrc = pkgDir.resolve("BareBindReservedNowDao.java");
        Files.writeString(reservedSrc, """
                package com.landawn.abacus.jdbc;
                import java.sql.SQLException;
                import com.landawn.abacus.jdbc.annotation.Bind;
                import com.landawn.abacus.jdbc.annotation.Query;
                import com.landawn.abacus.jdbc.dao.CrudDao;
                public interface BareBindReservedNowDao extends CrudDao<DaoImplReviewFixesTest.Item, Long, BareBindReservedNowDao> {
                    @Query(value = "SELECT name FROM rf_item WHERE code = :now", injectCurrentTimeParameters = true)
                    String badReservedNow(@Bind String now) throws SQLException;
                }
                """);

        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler required for -parameters test");
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, null)) {
            final List<String> options = List.of("-parameters", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", tempDir.toString());
            final boolean compiled = compiler
                    .getTask(null, fm, diagnostics, options, null, fm.getJavaFileObjects(successSrc.toFile(), reservedSrc.toFile()))
                    .call();
            assertTrue(compiled, () -> diagnostics.getDiagnostics().stream().map(Object::toString).collect(Collectors.joining("\n")));
        }

        try (URLClassLoader loader = new URLClassLoader(new URL[] { tempDir.toUri().toURL() }, DaoImplReviewFixesTest.class.getClassLoader())) {
            final Class successDaoClass = loader.loadClass("com.landawn.abacus.jdbc.BareBindSuccessDao");
            final Method findMethod = successDaoClass.getMethod("findNameByBareBind", long.class, String.class);
            assertTrue(findMethod.getParameters()[0].isNamePresent(), "Compiled class must preserve -parameters metadata");

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'bare-ok', 'B1')");
            }
            final Object h2Dao = JdbcUtil.createDao(successDaoClass, dataSource);
            assertEquals("bare-ok", findMethod.invoke(h2Dao, 1L, "B1"));

            final DataSource procDs = mock(DataSource.class);
            final Connection procConn = mock(Connection.class);
            final CallableStatement procCs = mock(CallableStatement.class);
            when(procDs.getConnection()).thenReturn(procConn);
            when(procConn.prepareCall(anyString())).thenReturn(procCs);
            when(procCs.getConnection()).thenReturn(procConn);
            when(procCs.executeUpdate()).thenReturn(1);

            final Object procDao = JdbcUtil.createDao(successDaoClass, procDs);
            final Method procMethod = successDaoClass.getMethod("callProcByBareBind", String.class);
            assertEquals(1, procMethod.invoke(procDao, "hello"));
            verify(procCs).setString("paramLabel", "hello");
            verify(procCs).executeUpdate();

            final Class reservedDaoClass = loader.loadClass("com.landawn.abacus.jdbc.BareBindReservedNowDao");
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(reservedDaoClass, metaDs));
        }
    }

    @Test
    void nonDBOperation_rejectsDirectlyDeclaredDbAnnotations() throws SQLException {
        final DataSource ds = mockMetaDataSource();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithCacheResultDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithRefreshCacheDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithHandlerDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithSqlLogDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonDbWithPerfLogDao.class, ds));

        // Disabled @CacheResult/@RefreshCache and type-level filters remain accepted on @NonDBOperation methods.
        assertDoesNotThrow(() -> JdbcUtil.createDao(NonDbWithTypeFiltersAndDisabledCacheDao.class, ds));
    }

    @Test
    void transactionalIsolationNone_rejectedForScopedPropagationsAndAllowedForNonScoped() throws SQLException {
        final DataSource ds = mockMetaDataSource();

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneRequiredDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneMandatoryDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(TxNoneRequiresNewDao.class, ds));

        assertDoesNotThrow(() -> JdbcUtil.createDao(TxNoneIgnoredPropagationsDao.class, ds));
    }

    @Test
    void emptyBatchSaveAndBatchInsertWithPositionalNamedSql_rejectedUpfront() throws SQLException {
        final ItemCrudDao dao = JdbcUtil.createDao(ItemCrudDao.class, dataSource);

        assertThrows(IllegalArgumentException.class, () -> dao.batchSave("INSERT INTO rf_item (name) VALUES (?)", List.of(), 10));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert("INSERT INTO rf_item (name) VALUES (?)", List.of(), 10));
    }

    @Test
    void classOf_resolvesMultiplyBoundedTypeVariableToFirstBound() throws Exception {
        final Method m = MultiplyBoundedHolder.class.getDeclaredMethod("accept", List.class);
        final Type elemType = ((java.lang.reflect.ParameterizedType) m.getGenericParameterTypes()[0]).getActualTypeArguments()[0];

        final Method classOf = DaoImpl.class.getDeclaredMethod("classOf", Type.class, Map.class);
        classOf.setAccessible(true);
        assertEquals(Item.class, classOf.invoke(null, elemType, Map.of()));
    }

    @Test
    void queryInfo_fragmentsContainNamedParametersWithPositionalSql_mentionsPositionalParameters() {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new DaoImpl.QueryInfo("SELECT * FROM rf_item WHERE id = ?", null,
                -1, -1, false, 0, QueryOperation.DEFAULT, false, false, true, false, false, true));
        assertTrue(ex.getMessage().contains("uses positional parameters"), ex.getMessage());
    }

    @Test
    void daoCachePutReturningFalse_doesNotTriggerInvalidationOnConcurrentBump() throws SQLException {
        final AtomicInteger updateCalls = new AtomicInteger();
        final Jdbc.DaoCache rejectingCache = new Jdbc.DaoCache() {
            @Override
            public Object get(final String k, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                return null;
            }

            @Override
            public boolean put(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                DaoImpl.CacheGenerations.invalidating("rf_item");
                return false;
            }

            @Override
            public boolean put(final String k, final Object r, final long l, final long i, final Object p, final Object[] a,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                DaoImpl.CacheGenerations.invalidating("rf_item");
                return false;
            }

            @Override
            public void update(final String k, final Object r, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                updateCalls.incrementAndGet();
            }
        };

        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'v1', 'A')");
        }

        final TypeRefreshReadQueryDao dao = JdbcUtil.createDao(TypeRefreshReadQueryDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(rejectingCache).build());
        assertEquals("v1", dao.findName(1L));
        assertEquals(0, updateCalls.get(), "When DaoCache.put returns false, invalidateStoredResult must not call update");
    }

    @Test
    void annotationFiltersWithRegexEndAnchorDollarSignMatchProperly() throws SQLException {
        try (Statement st = keeper.createStatement()) {
            st.execute("INSERT INTO rf_item (id, name, code) VALUES (1, 'v1', 'A')");
        }

        BRIDGE_HANDLER_BEFORE.set(0);
        final DollarAnchorFilterDao dao = JdbcUtil.createDao(DollarAnchorFilterDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

        // ^findName$ must match findName (cached & handled) and NOT match findNameExtra.
        assertEquals("v1", dao.findName(1L));
        assertEquals(1, BRIDGE_HANDLER_BEFORE.get());

        try (Statement st = keeper.createStatement()) {
            st.execute("UPDATE rf_item SET name = 'v2' WHERE id = 1");
        }

        // Cached hit on findName (still returns v1; handler runs on invocation).
        assertEquals("v1", dao.findName(1L));
        assertEquals(2, BRIDGE_HANDLER_BEFORE.get());

        // findNameExtra does NOT match ^findName$: uncached (sees v2) and unhandled (count stays 2).
        assertEquals("v2", dao.findNameExtra(1L));
        assertEquals(2, BRIDGE_HANDLER_BEFORE.get());

        // save$ must match save(...) and invalidate the cache so findName sees v2.
        dao.save(item(null, "other", "B"));
        assertEquals("v2", dao.findName(1L));
    }

    @Test
    void recordCopySerializer_rethrowsErrorCauseUnwrapped() throws Exception {
        final Class<?> serializerClass = Class.forName(DaoImpl.class.getName() + "$RecordCopySerializer");
        final Constructor<?> ctor = serializerClass.getDeclaredConstructor(Class.class);
        ctor.setAccessible(true);
        final Object serializer = ctor.newInstance(ExplodingRecord.class);
        final Method copy = serializerClass.getDeclaredMethod("copy", com.esotericsoftware.kryo.Kryo.class, Object.class);
        copy.setAccessible(true);

        final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
        final ExplodingRecord input = new ExplodingRecord("boom");

        final java.lang.reflect.InvocationTargetException ite = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> copy.invoke(serializer, kryo, input));
        assertInstanceOf(AssertionError.class, ite.getCause());
        assertEquals("fatal accessor error", ite.getCause().getMessage());
    }

    @Test
    void invocationHandler_doesNotDebugLogObjectMethods() {
        final ItemCrudDao dao = JdbcUtil.createDao(ItemCrudDao.class, dataSource);
        final List<String> logged = new ArrayList<>();
        final org.apache.logging.log4j.core.appender.AbstractAppender appender = new org.apache.logging.log4j.core.appender.AbstractAppender(
                "dao-object-method-log-capture", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
            @Override
            public void append(final org.apache.logging.log4j.core.LogEvent event) {
                final String msg = event.getMessage().getFormattedMessage();
                if (msg.contains("Invoking Dao method")) {
                    logged.add(msg);
                }
            }
        };
        final org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                .getLogger(ItemCrudDao.class);
        final org.apache.logging.log4j.Level prevLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(org.apache.logging.log4j.Level.DEBUG);

        try {
            assertNotNull(dao.toString());
            assertTrue(dao.hashCode() != 0 || dao.hashCode() == 0);
            assertTrue(dao.equals(dao));
            assertEquals(List.of(), logged, "Object.class methods (toString/hashCode/equals) must not emit DAO invocation debug logs");
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(prevLevel);
            appender.stop();
        }
    }

    // =========================================================================
    // Test Entities, Helpers & DAO Interfaces
    // =========================================================================

    public static class BaseItem {
        @Id
        private Long id;
        private String name;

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

    public abstract static class AbstractBaseItem {
        @Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    @Table("rf_item")
    public static class Item extends BaseItem {
        private String code;
        @ReadOnly
        private String note;
        @Transient
        private String transientNote;
        @JoinedBy("id=itemId")
        private List<ChildItem> children;

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }

        public String getTransientNote() {
            return transientNote;
        }

        public void setTransientNote(final String transientNote) {
            this.transientNote = transientNote;
        }

        public List<ChildItem> getChildren() {
            return children;
        }

        public void setChildren(final List<ChildItem> children) {
            this.children = children;
        }
    }

    public static class SubItem extends Item {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    @Table("rf_child")
    public static class ChildItem {
        @Id
        private Long id;
        private Long itemId;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("rf_composite")
    public static class CompositeEntity {
        @Id
        private Long partA;
        @Id
        private Long partB;
        private String val;

        public Long getPartA() {
            return partA;
        }

        public void setPartA(final Long partA) {
            this.partA = partA;
        }

        public Long getPartB() {
            return partB;
        }

        public void setPartB(final Long partB) {
            this.partB = partB;
        }

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    public interface ItemCrudDao extends CrudDao<Item, Long, ItemCrudDao> {
    }

    public interface CompositeSeidDao extends CrudDao<CompositeEntity, Seid, CompositeSeidDao> {
    }

    // --- Item 1 ---
    static final AtomicInteger BRIDGE_HANDLER_BEFORE = new AtomicInteger();
    static final AtomicInteger BRIDGE_HANDLER_AFTER = new AtomicInteger();

    public static final class BridgeCountingHandler implements Jdbc.Handler<Object> {
        @Override
        public void beforeInvoke(final Object proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            BRIDGE_HANDLER_BEFORE.incrementAndGet();
        }

        @Override
        public void afterInvoke(final Object result, final Object proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            BRIDGE_HANDLER_AFTER.incrementAndGet();
        }
    }

    public interface ParentTemplateDao<E> {
        // Abstract template method without @Query: overridden with @Query in ChildTemplateDao.
        E findByIdTemplate(long id) throws SQLException;
    }

    public interface ChildTemplateDao extends CrudDao<Item, Long, ChildTemplateDao>, ParentTemplateDao<Item> {
        @Override
        @Handler(impl = BridgeCountingHandler.class, externalCallsOnly = true)
        @Query("SELECT id, name, code FROM rf_item WHERE id = ?")
        Item findByIdTemplate(long id) throws SQLException;
    }

    public interface OverriddenBuiltInGetDao extends NonUpdateCrudDao<Item, Long, OverriddenBuiltInGetDao> {
        @Override
        @CacheResult(enabled = true)
        u.Optional<Item> get(Long id) throws SQLException;
    }

    // --- Item 2 ---
    @CacheResult(enabled = true, filter = { "findName" })
    @RefreshCache(enabled = true, filter = { "batch", "save", "insert" })
    public interface TypeRefreshReadQueryDao extends NonUpdateCrudDao<Item, Long, TypeRefreshReadQueryDao> {
        @Query("SELECT name FROM rf_item WHERE id = ?")
        String findName(long id) throws SQLException;

        @Query("SELECT id, name, code FROM rf_item ORDER BY id")
        List<Item> batchFindAll() throws SQLException;

        @Query("SELECT COUNT(*) FROM rf_item")
        long saveReport() throws SQLException;

        @RefreshCache(enabled = true)
        @Query("SELECT COUNT(*) FROM rf_item")
        long explicitRefreshRead() throws SQLException;
    }

    // --- Item 3 & 8 ---
    @CacheResult(enabled = true, filter = { "get", "refresh", "batchRefresh", "insert", "save", "count" })
    public interface BroadCacheRefreshDao extends NonUpdateCrudDao<Item, Long, BroadCacheRefreshDao> {
    }

    public interface ExplicitCachedRefreshDao extends NonUpdateCrudDao<Item, Long, ExplicitCachedRefreshDao> {
        @Override
        @CacheResult(enabled = true)
        default boolean refresh(final Item entity) throws SQLException {
            return NonUpdateCrudDao.super.refresh(entity);
        }
    }

    public interface ExplicitCachedBatchRefreshDao extends NonUpdateCrudDao<Item, Long, ExplicitCachedBatchRefreshDao> {
        @Override
        @CacheResult(enabled = true)
        default int batchRefresh(final Collection<? extends Item> entities) throws SQLException {
            return NonUpdateCrudDao.super.batchRefresh(entities);
        }
    }

    @CacheResult(enabled = true, filter = { "insert" })
    @RefreshCache(enabled = true, filter = { "insert" })
    public interface WriteOnlyCacheFilterWithRefreshDao extends NonUpdateCrudDao<Item, Long, WriteOnlyCacheFilterWithRefreshDao> {
    }

    public interface ExplicitCachedWriteMethodDao extends NonUpdateCrudDao<Item, Long, ExplicitCachedWriteMethodDao> {
        @CacheResult(enabled = true)
        @Query("INSERT INTO rf_item (name) VALUES (:name)")
        Long addOne(@Bind("name") String name) throws SQLException;
    }

    // --- Item 4 ---
    public interface DefaultMappedByKeyDao extends CrudDao<Item, Long, DefaultMappedByKeyDao> {
        @MappedByKey("id")
        default Map<Long, Item> read() {
            return Map.of();
        }
    }

    public interface DefaultMergedByIdDao extends CrudDao<Item, Long, DefaultMergedByIdDao> {
        @MergedById("id")
        default List<Item> read() {
            return List.of();
        }
    }

    public interface EmptyDefaultPrefixDao extends CrudDao<Item, Long, EmptyDefaultPrefixDao> {
        @PrefixFieldMapping("")
        default List<Item> read() {
            return List.of();
        }
    }

    public interface EmptyBuiltInPrefixDao extends CrudDao<Item, Long, EmptyBuiltInPrefixDao> {
        @Override
        @PrefixFieldMapping("")
        List<Item> list(Condition cond) throws SQLException;
    }

    public interface EmptyQueryPrefixDao extends CrudDao<Item, Long, EmptyQueryPrefixDao> {
        @Query("SELECT id, name, code FROM rf_item WHERE 1 = 0")
        @PrefixFieldMapping("")
        List<Item> read() throws SQLException;
    }

    public interface DefaultPrefixMappingDao extends CrudDao<Item, Long, DefaultPrefixMappingDao> {
        @PrefixFieldMapping("c=code")
        default List<Item> read() {
            return List.of();
        }
    }

    public interface DefaultFetchColumnDao extends CrudDao<Item, Long, DefaultFetchColumnDao> {
        @FetchColumnByEntityClass
        default Dataset read() {
            return null;
        }
    }

    @Table("rf_enum_item")
    public static class EnumStatusItem {
        @Id
        private Long id;
        private PlainEnum status;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public PlainEnum getStatus() {
            return status;
        }

        public void setStatus(final PlainEnum status) {
            this.status = status;
        }
    }

    public interface AbstractBuiltInMappedByKeyDao extends CrudDao<Item, Long, AbstractBuiltInMappedByKeyDao> {
        @Override
        @MappedByKey("id")
        List<Item> list(Condition cond) throws SQLException;
    }

    public interface AbstractBuiltInMergedByIdDao extends CrudDao<Item, Long, AbstractBuiltInMergedByIdDao> {
        @Override
        @MergedById("id")
        List<Item> list(Condition cond) throws SQLException;
    }

    public interface AbstractBuiltInPrefixMappingDao extends CrudDao<Item, Long, AbstractBuiltInPrefixMappingDao> {
        @Override
        @PrefixFieldMapping("c=code")
        List<Item> list(Condition cond) throws SQLException;
    }

    public interface AbstractReDeclaredDefaultBuiltInPrefixDao extends CrudDao<Item, Long, AbstractReDeclaredDefaultBuiltInPrefixDao> {
        @Override
        @PrefixFieldMapping("c=code")
        u.Optional<Item> get(Long id) throws SQLException;
    }

    public interface FetchColumnBuiltInExtractorDao extends CrudDao<EnumStatusItem, Long, FetchColumnBuiltInExtractorDao> {
        @SuppressWarnings("rawtypes")
        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Condition cond, Jdbc.ResultExtractor resultExtractor) throws SQLException;
    }

    public interface FetchColumnReDeclaredCheckedDao extends CrudDao<EnumStatusItem, Long, FetchColumnReDeclaredCheckedDao> {
        @Override
        @FetchColumnByEntityClass(false)
        Dataset query(Condition cond) throws SQLException;

        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    @DaoConfig(fetchColumnByEntityClassForDatasetQuery = false)
    public interface FetchColumnReDeclaredUncheckedDao extends UncheckedCrudDao<EnumStatusItem, Long, FetchColumnReDeclaredUncheckedDao> {
        @Override
        @FetchColumnByEntityClass(true)
        Dataset query(Condition cond);

        @Override
        @FetchColumnByEntityClass(false)
        Dataset query(Collection<String> selectPropNames, Condition cond);
    }

    public interface PrefixSinglePrefixListDao extends CrudDao<Item, Long, PrefixSinglePrefixListDao> {
        @Query("SELECT id, name, code FROM rf_item")
        @PrefixFieldMapping("c=code")
        List<Item> getItems() throws SQLException;
    }

    public interface PrefixFindFirstListDao extends CrudDao<Item, Long, PrefixFindFirstListDao> {
        @Query(value = "SELECT id, name, code FROM rf_item", op = QueryOperation.findFirst)
        @PrefixFieldMapping("c=code")
        List<Item> fetchItems() throws SQLException;
    }

    public interface WriteMappedByKeyDao extends CrudDao<Item, Long, WriteMappedByKeyDao> {
        @Query("UPDATE rf_item SET name = :name WHERE id = :id")
        @MappedByKey("id")
        int modify(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface WriteMergedByIdDao extends CrudDao<Item, Long, WriteMergedByIdDao> {
        @Query("UPDATE rf_item SET name = :name WHERE id = :id")
        @MergedById("id")
        int modify(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface WritePrefixMappingDao extends CrudDao<Item, Long, WritePrefixMappingDao> {
        @Query("INSERT INTO rf_item (name) VALUES (:name)")
        @PrefixFieldMapping("c=code")
        Item add(@Bind("name") String name) throws SQLException;
    }

    public interface PrefixNullableDao extends CrudDao<Item, Long, PrefixNullableDao> {
        @Query("SELECT id, name FROM rf_item")
        @PrefixFieldMapping("c=code")
        u.Nullable<Item> read() throws SQLException;
    }

    public interface PrefixMapWithoutMappedByKeyDao extends CrudDao<Item, Long, PrefixMapWithoutMappedByKeyDao> {
        @Query("SELECT id, name FROM rf_item")
        @PrefixFieldMapping("c=code")
        Map<Item, String> read() throws SQLException;
    }

    public interface PrefixQueryForSingleOptionalDao extends CrudDao<Item, Long, PrefixQueryForSingleOptionalDao> {
        @Query("SELECT id, name FROM rf_item")
        @PrefixFieldMapping("c=code")
        u.Optional<Item> queryForSingleItem() throws SQLException;
    }

    public interface PrefixQueryForUniqueOptionalDao extends CrudDao<Item, Long, PrefixQueryForUniqueOptionalDao> {
        @Query("SELECT id, name FROM rf_item")
        @PrefixFieldMapping("c=code")
        u.Optional<Item> queryForUniqueItem() throws SQLException;
    }

    public interface PrefixAbstractSupertypeDao extends CrudDao<AbstractChildItem, Long, PrefixAbstractSupertypeDao> {
        @Query("SELECT id FROM rf_item")
        @PrefixFieldMapping("i=id")
        List<AbstractBaseItem> read() throws SQLException;
    }

    @Table("rf_item")
    public static class AbstractChildItem extends AbstractBaseItem {
    }

    public interface PrefixSubtypeAndConcreteSupertypeDao extends CrudDao<Item, Long, PrefixSubtypeAndConcreteSupertypeDao> {
        @Query("SELECT id, name, code FROM rf_item")
        @PrefixFieldMapping("e=extra")
        List<SubItem> readSubtypes() throws SQLException;

        @Query("SELECT id, name FROM rf_item")
        @PrefixFieldMapping("n=name")
        List<BaseItem> readSupertypes() throws SQLException;
    }

    public interface PrefixValidCollectionAndExplicitListDao extends CrudDao<Item, Long, PrefixValidCollectionAndExplicitListDao> {
        @Query("SELECT id, name, code FROM rf_item")
        @PrefixFieldMapping("c=code")
        Set<Item> readSet() throws SQLException;

        @Query(value = "SELECT id, name, code FROM rf_item", op = QueryOperation.list)
        @PrefixFieldMapping("c=code")
        List<Item> getItems() throws SQLException;
    }

    static final class PackagePrivateMap<K, V> extends HashMap<K, V> {
        private static final long serialVersionUID = 1L;
    }

    public static final class PrivateCtorMap<K, V> extends HashMap<K, V> {
        private static final long serialVersionUID = 1L;

        private PrivateCtorMap() {
        }
    }

    public interface PackagePrivateMapMappedByKeyDao extends CrudDao<Item, Long, PackagePrivateMapMappedByKeyDao> {
        @Query("SELECT id, name FROM rf_item")
        @MappedByKey(value = "id", mapClass = PackagePrivateMap.class)
        Map<Long, Item> read() throws SQLException;
    }

    public interface PrivateCtorMapMappedByKeyDao extends CrudDao<Item, Long, PrivateCtorMapMappedByKeyDao> {
        @Query("SELECT id, name FROM rf_item")
        @MappedByKey(value = "id", mapClass = PrivateCtorMap.class)
        Map<Long, Item> read() throws SQLException;
    }

    // --- Item 5 ---
    public interface PrimitiveInsertDao extends CrudDao<Item, Long, PrimitiveInsertDao> {
        @Query("INSERT INTO rf_item (name, code) SELECT :name, :code FROM rf_item WHERE 1 = 0")
        long insertNoOp(Item entity) throws SQLException;
    }

    // --- Item 6 & 7 ---
    public enum PlainEnum {
        A, B
    }

    @JsonXmlConfig
    public enum JsonConfiguredEnum {
        A, B
    }

    public static final class JsonConfiguredEnumBean {
        private JsonConfiguredEnum value;

        public JsonConfiguredEnumBean() {
        }

        public JsonConfiguredEnumBean(final JsonConfiguredEnum value) {
            this.value = value;
        }

        public JsonConfiguredEnum getValue() {
            return value;
        }

        public void setValue(final JsonConfiguredEnum value) {
            this.value = value;
        }
    }

    public enum CollidingEnum {
        FIRST, SECOND;

        @Override
        public String toString() {
            return "same";
        }
    }

    public enum BodyToStringEnum {
        X {
            @Override
            public String toString() {
                return "same";
            }
        },
        Y {
            @Override
            public String toString() {
                return "same";
            }
        }
    }

    public static final class PlainNonBean {
        final String v;

        PlainNonBean(final String v) {
            this.v = v;
        }
    }

    @SuppressWarnings("rawtypes")
    public static final class PolymorphicEnumBean {
        private Enum value;

        public PolymorphicEnumBean() {
        }

        public PolymorphicEnumBean(final Enum value) {
            this.value = value;
        }

        public Enum getValue() {
            return value;
        }

        public void setValue(final Enum value) {
            this.value = value;
        }
    }

    public static final class CustomToStringEnumBean {
        private CollidingEnum value;

        public CustomToStringEnumBean() {
        }

        public CustomToStringEnumBean(final CollidingEnum value) {
            this.value = value;
        }

        public CollidingEnum getValue() {
            return value;
        }

        public void setValue(final CollidingEnum value) {
            this.value = value;
        }
    }

    public static final class ConstantBodyEnumBean {
        private BodyToStringEnum value;

        public ConstantBodyEnumBean() {
        }

        public ConstantBodyEnumBean(final BodyToStringEnum value) {
            this.value = value;
        }

        public BodyToStringEnum getValue() {
            return value;
        }

        public void setValue(final BodyToStringEnum value) {
            this.value = value;
        }
    }

    public static final class SafeEnumBean {
        private PlainEnum value;

        public SafeEnumBean() {
        }

        public SafeEnumBean(final PlainEnum value) {
            this.value = value;
        }

        public PlainEnum getValue() {
            return value;
        }

        public void setValue(final PlainEnum value) {
            this.value = value;
        }
    }

    public static final class MutableImmutable implements Immutable {
        final List<String> items;

        MutableImmutable(final List<String> items) {
            this.items = items;
        }
    }

    public static final class CustomBigDecimal extends BigDecimal {
        private static final long serialVersionUID = 1L;

        CustomBigDecimal(final String val) {
            super(val);
        }
    }

    // --- Item 9 ---
    public interface NegativePositionWithNameOutDao extends Dao<Item, NegativePositionWithNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "x", position = -2, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface MixedStyleOutDao extends Dao<Item, MixedStyleOutDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(name = "msg", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface InvalidScaleOutDao extends Dao<Item, InvalidScaleOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = -2)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface BlankTypeNameOutDao extends Dao<Item, BlankTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.STRUCT, typeName = "  ")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface BothScaleAndTypeNameOutDao extends Dao<Item, BothScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 2, typeName = "MY_TYPE")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface ZeroScaleAndTypeNameOutDao extends Dao<Item, ZeroScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 0, typeName = "MY_TYPE")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface ScaleAndTypeNameOutDao extends Dao<Item, ScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 2)
        @OutParameter(position = 2, sqlType = Types.STRUCT, typeName = "SCHEMA.ADDR")
        Jdbc.OutParamResult positionalOut() throws SQLException;

        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "amount", sqlType = Types.NUMERIC, scale = 4)
        @OutParameter(name = "payload", sqlType = Types.ARRAY, typeName = "SCHEMA.IDS")
        Jdbc.OutParamResult namedOut() throws SQLException;

        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 0)
        Jdbc.OutParamResult positionalZeroScaleOut() throws SQLException;

        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "whole", sqlType = Types.NUMERIC, scale = 0)
        Jdbc.OutParamResult namedZeroScaleOut() throws SQLException;
    }

    // --- Item 10 ---
    public interface PositionalSingleParamDao extends CrudDao<Item, Long, PositionalSingleParamDao> {
        @Query("UPDATE rf_param_test SET ts_col = ?")
        int updateCalendar(Calendar cal) throws SQLException;

        @Query("UPDATE rf_param_test SET bool_col = ?")
        int updateAtomicBoolean(AtomicBoolean flag) throws SQLException;

        @Query(value = "UPDATE rf_param_test SET json_col = ?", collectionAsSingleParameter = true)
        int updateBeanAsSingleParam(Item item) throws SQLException;

        @Query(value = "UPDATE rf_param_test SET json_col = ?", collectionAsSingleParameter = true)
        int updateMapAsSingleParam(Map<String, Object> payload) throws SQLException;
    }

    // --- Item 12 ---
    @Table("rf_no_id")
    public static class NoIdEntity {
        private String val;

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    public interface NoIdVoidInsertDao extends Dao<NoIdEntity, NoIdVoidInsertDao> {
        @Query("INSERT INTO rf_no_id (val) VALUES (:val)")
        Void insertNoId(NoIdEntity entity) throws SQLException;
    }

    @CacheResult(enabled = true, serialization = CacheSerialization.JSON, filter = { "list" })
    public interface JsonLimitCacheDao extends ReadOnlyCrudDao<Item, Long, JsonLimitCacheDao> {
    }
    public interface GenericVoidBase<R> {
        @Query("UPDATE rf_item SET name = :name WHERE id = :id")
        R updateName(@Bind("name") String name, @Bind("id") long id) throws SQLException;
    }

    public interface VoidReturnDao extends CrudDao<Item, Long, VoidReturnDao>, GenericVoidBase<Void> {
        @Query("INSERT INTO rf_item (id, name, code) VALUES (:id, :name, :code)")
        Void insertOne(Item entity) throws SQLException;

        @Query(value = "INSERT INTO rf_item (id, name, code) VALUES (:id, :name, :code)", batch = true)
        Void insertBatch(List<Item> entities) throws SQLException;

        @Query(value = "{call do_work()}", procedure = true)
        Void runProcedure() throws SQLException;
    }

    // --- Item 14 ---
    public interface ValidProcedureEnhancementsDao extends Dao<Item, ValidProcedureEnhancementsDao> {
        @Query(value = "{call p(?)}", procedure = true)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Jdbc.OutParamResult defaultOutParamResult() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Collection<List<String>> listAllAsCollection() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Collection<Dataset> queryAllAsCollection() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<RowDataset> queryAllAsRowDataset() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<Object> queryAllAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<List<Object>, Jdbc.OutParamResult> queryAllTupleAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.streamAll)
        Stream<Object> streamAllAsObject();

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<Object, Jdbc.OutParamResult> queryTupleAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<Cloneable, Jdbc.OutParamResult> queryTupleAsCloneable() throws SQLException;
    }

    public interface InvalidNonDatasetQueryAllDao extends Dao<Item, InvalidNonDatasetQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<String> bad() throws SQLException;
    }

    public interface InvalidNonDatasetQueryAllTupleDao extends Dao<Item, InvalidNonDatasetQueryAllTupleDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<List<String>, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidNonDatasetStreamAllDao extends Dao<Item, InvalidNonDatasetStreamAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.streamAll)
        Stream<String> bad();
    }

    public interface InvalidNonDatasetTupleDao extends Dao<Item, InvalidNonDatasetTupleDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<String, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidTupleListWithDatasetDao extends Dao<Item, InvalidTupleListWithDatasetDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.list)
        Tuple2<Dataset, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidTupleQueryWithListDao extends Dao<Item, InvalidTupleQueryWithListDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<List<String>, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidSetListAllDao extends Dao<Item, InvalidSetListAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Set<List<String>> bad() throws SQLException;
    }

    public interface InvalidQueueListAllDao extends Dao<Item, InvalidQueueListAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Queue<List<String>> bad() throws SQLException;
    }

    public interface InvalidSetQueryAllDao extends Dao<Item, InvalidSetQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Set<Dataset> bad() throws SQLException;
    }

    public interface InvalidQueueQueryAllDao extends Dao<Item, InvalidQueueQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Queue<Dataset> bad() throws SQLException;
    }

    // --- Item 15 ---
    static final AtomicInteger JSON_DATASET_CALLS = new AtomicInteger();

    public interface JsonDatasetCacheDao extends ReadOnlyCrudDao<Item, Long, JsonDatasetCacheDao> {
        private static Dataset sampleDataset() {
            return new RowDataset(ImmutableList.of("id"), ImmutableList.of(ImmutableList.of(42L)));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Dataset> listDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            return new ArrayList<>(List.of(sampleDataset()));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Dataset> mapDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            final Map<String, Dataset> m = new LinkedHashMap<>();
            m.put("k", sampleDataset());
            return m;
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Dataset, String> mapKeyDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            final Map<Dataset, String> m = new LinkedHashMap<>();
            m.put(sampleDataset(), "v");
            return m;
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Object, Object> mapObjectKeyDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            final Map<Object, Object> m = new LinkedHashMap<>();
            m.put(sampleDataset(), "v");
            return m;
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<List<Dataset>, String> mapListKeyDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            final Map<List<Dataset>, String> m = new LinkedHashMap<>();
            m.put(new ArrayList<>(List.of(sampleDataset())), "v");
            return m;
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Dataset[] arrayDatasets() {
            JSON_DATASET_CALLS.incrementAndGet();
            return new Dataset[] { sampleDataset() };
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Dataset> optionalDataset() {
            JSON_DATASET_CALLS.incrementAndGet();
            return u.Optional.of(sampleDataset());
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<Dataset> nullableDataset() {
            JSON_DATASET_CALLS.incrementAndGet();
            return u.Nullable.of(sampleDataset());
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<Dataset> jdkOptionalDataset() {
            JSON_DATASET_CALLS.incrementAndGet();
            return java.util.Optional.of(sampleDataset());
        }
    }

    // --- Item 16 ---
    static final ThreadLocal<DataSource> ROUTED_CHILD_DS_FIRST = new ThreadLocal<>();
    static final ThreadLocal<DataSource> ROUTED_CHILD_DS_SECOND = new ThreadLocal<>();
    static final AtomicBoolean ROUTED_CHILD_SWITCH = new AtomicBoolean();
    static final AtomicInteger ROUTED_CHILD_DS_CALLS = new AtomicInteger();

    public interface RoutedChildDao extends Dao<ChildItem, RoutedChildDao> {
        @Override
        default DataSource dataSource() {
            if (!ROUTED_CHILD_SWITCH.get() || ROUTED_CHILD_DS_CALLS.incrementAndGet() == 1) {
                return ROUTED_CHILD_DS_FIRST.get();
            }
            return ROUTED_CHILD_DS_SECOND.get();
        }
    }

    public interface ParentJoinDao extends Dao<Item, ParentJoinDao>, JoinEntityHelper<Item, ParentJoinDao> {
    }

    // --- Item 17 ---
    static final AtomicReference<String[]> OBSERVED_AFTER_SQLS = new AtomicReference<>();

    public static final class ArgsObservingHandler implements Jdbc.Handler<Object> {
        @Override
        public void afterInvoke(final Object result, final Object proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            OBSERVED_AFTER_SQLS.set((String[]) args[0]);
        }
    }

    public interface MultiSqlObservedDao extends CrudDao<Item, Long, MultiSqlObservedDao> {
        @Handler(impl = ArgsObservingHandler.class)
        @Query({ "SELECT 1", "SELECT 2" })
        default String joinSqls(final String... sqls) {
            return sqls[0] + "|" + sqls[1];
        }
    }

    // --- Item 18 ---
    @CacheResult(enabled = true, filter = { "get" })
    public interface RequiresNewRefreshDao extends NonUpdateCrudDao<Item, Long, RequiresNewRefreshDao> {
        @RefreshCache(enabled = true)
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("INSERT INTO rf_item (name, code) VALUES (:name, :code)")
        Long insertInNewTx(Item entity) throws SQLException;
    }

    // --- Item 19 ---
    public interface FailingIdExtractorDao extends CrudDao<Item, Long, FailingIdExtractorDao> {
        @Override
        default Jdbc.BiRowMapper<Long> idExtractor() {
            throw new AssertionError("idExtractor() must not be called for empty batchInsert");
        }
    }

    // --- Item 28 ---
    public interface NonDbWithCacheResultDao extends ReadOnlyCrudDao<Item, Long, NonDbWithCacheResultDao> {
        @NonDBOperation
        @CacheResult(enabled = true)
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithRefreshCacheDao extends NonUpdateCrudDao<Item, Long, NonDbWithRefreshCacheDao> {
        @NonDBOperation
        @RefreshCache(enabled = true)
        default void touch() {
        }
    }

    public interface NonDbWithHandlerDao extends CrudDao<Item, Long, NonDbWithHandlerDao> {
        @NonDBOperation
        @Handler(impl = BridgeCountingHandler.class)
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithSqlLogDao extends CrudDao<Item, Long, NonDbWithSqlLogDao> {
        @NonDBOperation
        @SqlLogEnabled
        default String label() {
            return "x";
        }
    }

    public interface NonDbWithPerfLogDao extends CrudDao<Item, Long, NonDbWithPerfLogDao> {
        @NonDBOperation
        @PerfLog
        default String label() {
            return "x";
        }
    }

    @CacheResult(enabled = true, filter = { "get", "label" })
    @SqlLogEnabled(filter = ".*")
    @PerfLog(filter = ".*")
    @Handler(impl = BridgeCountingHandler.class, filter = ".*")
    public interface NonDbWithTypeFiltersAndDisabledCacheDao extends ReadOnlyCrudDao<Item, Long, NonDbWithTypeFiltersAndDisabledCacheDao> {
        @NonDBOperation
        @CacheResult(enabled = false)
        default String label() {
            return "x";
        }
    }

    // --- Item 29 ---
    public interface TxNoneRequiredDao extends CrudDao<Item, Long, TxNoneRequiredDao> {
        @Transactional(propagation = Propagation.REQUIRED, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneMandatoryDao extends CrudDao<Item, Long, TxNoneMandatoryDao> {
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneRequiresNewDao extends CrudDao<Item, Long, TxNoneRequiresNewDao> {
        @Transactional(propagation = Propagation.REQUIRES_NEW, isolationLevel = IsolationLevel.NONE)
        default void run() {
        }
    }

    public interface TxNoneIgnoredPropagationsDao extends CrudDao<Item, Long, TxNoneIgnoredPropagationsDao> {
        @Transactional(propagation = Propagation.SUPPORTS, isolationLevel = IsolationLevel.NONE)
        default void runSupports() {
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED, isolationLevel = IsolationLevel.NONE)
        default void runNotSupported() {
        }

        @Transactional(propagation = Propagation.NEVER, isolationLevel = IsolationLevel.NONE)
        default void runNever() {
        }
    }

    // --- Item 32 ---
    interface MultiplyBoundedHolder {
        <T extends Item & Serializable> void accept(List<T> items);
    }

    // --- Item 24 ---
    public record ExplodingRecord(String value) {
        @Override
        public String value() {
            throw new AssertionError("fatal accessor error");
        }
    }

    @CacheResult(enabled = true, filter = { "^findName$" })
    @RefreshCache(enabled = true, filter = { "save$" })
    @Handler(impl = BridgeCountingHandler.class, filter = { "^findName$" })
    public interface DollarAnchorFilterDao extends NonUpdateCrudDao<Item, Long, DollarAnchorFilterDao> {
        @Query("SELECT name FROM rf_item WHERE id = ?")
        String findName(long id) throws SQLException;

        @Query("SELECT name FROM rf_item WHERE id = ?")
        String findNameExtra(long id) throws SQLException;
    }

    @Table("rf_quoted_cols")
    public static class QuotedCaseEntity {
        @Id
        private Long id;
        @Column("\"Val\"")
        private String valUpper;
        @Column("\"val\"")
        private String valLower;
        private String note;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getValUpper() {
            return valUpper;
        }

        public void setValUpper(final String valUpper) {
            this.valUpper = valUpper;
        }

        public String getValLower() {
            return valLower;
        }

        public void setValLower(final String valLower) {
            this.valLower = valLower;
        }

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }
    }

    public interface QuotedCaseDao extends CrudDao<QuotedCaseEntity, Long, QuotedCaseDao> {
    }

    @Table("rf_vm_err")
    @AccessFieldByMethod
    public static class VmErrorRestoreEntity {
        static final AtomicBoolean THROW_ON_NULL_RESTORE = new AtomicBoolean();

        @Id
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            if (id == null && THROW_ON_NULL_RESTORE.compareAndSet(true, false)) {
                throw new StackOverflowError("restore-vm-error");
            }
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    static final AtomicLong VM_ERROR_NEXT_ID = new AtomicLong(100L);

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    public interface VmErrorBatchInsertDao extends CrudDao<VmErrorRestoreEntity, Long, VmErrorBatchInsertDao> {
        @Override
        default Long generateId() {
            return VM_ERROR_NEXT_ID.getAndIncrement();
        }
    }

    @AccessFieldByMethod
    public static class CountingIdEntity {
        @Id
        Long id;
        @Transient
        final transient AtomicInteger idGetterCalls = new AtomicInteger();

        public Long getId() {
            idGetterCalls.incrementAndGet();
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    public interface BlankBindNamedSqlDao extends CrudDao<Item, Long, BlankBindNamedSqlDao> {
        @Query("SELECT name FROM rf_item WHERE code = :code")
        String find(@Bind("  ") String code) throws SQLException;
    }

    public interface BlankBindProcedureSqlDao extends CrudDao<Item, Long, BlankBindProcedureSqlDao> {
        @Query(value = "{call sp_named(?)}", procedure = true)
        int run(@Bind("  ") String label) throws SQLException;
    }

    public static final class IncompatibleStringHandler implements Jdbc.Handler<String> {
    }

    public interface IncompatibleHandlerDao extends CrudDao<Item, Long, IncompatibleHandlerDao> {
        @Handler(impl = IncompatibleStringHandler.class)
        @Query("SELECT COUNT(*) FROM rf_item")
        long countAll() throws SQLException;
    }
}
