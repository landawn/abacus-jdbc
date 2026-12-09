package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collector;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;

class JdbcReviewFixTest extends JdbcTestSupport {

    public static class ParentWithChildEntity {
        private Long id;
        private TestEntity child;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public TestEntity getChild() {
            return child;
        }

        public void setChild(final TestEntity child) {
            this.child = child;
        }
    }

    @Test
    public void testResultExtractorGroupToDoesNotLeaveEmptyGroupWhenValueExtractorThrows() throws SQLException {
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("groupA");

        final Map<String, List<String>> capturedMap = new LinkedHashMap<>();

        final Jdbc.ResultExtractor<Map<String, List<String>>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> {
            throw new SQLException("value read failed");
        }, () -> capturedMap);

        assertThrows(SQLException.class, () -> extractor.apply(mockResultSet));
        assertTrue(capturedMap.isEmpty());
    }

    @Test
    public void testBiResultExtractorGroupToCollectorPreservesCaseInsensitiveMapAndHandlesThrowingExtractor() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("Alpha", "alpha");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        final Jdbc.BiResultExtractor<Map<String, Integer>> summingExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2), Collectors.summingInt(Integer::intValue), () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER));

        final Map<String, Integer> summed = summingExtractor.apply(mockResultSet, List.of("k", "v"));
        assertEquals(1, summed.size());
        assertEquals(30, summed.get("ALPHA"));

        final Map<String, List<Integer>> capturedMap = new LinkedHashMap<>();
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("k1");

        final Jdbc.BiResultExtractor<Map<String, List<Integer>>> failingExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> {
                    throw new SQLException("boom");
                }, Collectors.toList(), () -> capturedMap);

        assertThrows(SQLException.class, () -> failingExtractor.apply(mockResultSet, List.of("k", "v")));
        assertTrue(capturedMap.isEmpty());
    }

    // Rows ("a", 1), ("a", 2), ("b", 3).
    private static ResultSet threeGroupedRows() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getString(1)).thenReturn("a", "a", "b");
        when(rs.getInt(2)).thenReturn(1, 2, 3);
        return rs;
    }

    private static Integer valueFailingOnThirdRow(final ResultSet rs, final SQLException failure) throws SQLException {
        final int value = rs.getInt(2);

        if (value == 3) {
            throw failure;
        }

        return value;
    }

    // groupTo(keyExtractor, valueExtractor, supplier): a value extractor failing on a later row adds nothing for that row (no
    // empty "b" group), and the supplied map keeps the groups of the rows read before it.
    @Test
    public void testGroupToListKeepsEarlierGroupsInSuppliedMapWhenValueExtractorFailsOnLaterRow() throws SQLException {
        final SQLException failure = new SQLException("value read failed on row 3");

        final Map<String, List<Integer>> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, List<Integer>>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), () -> captured);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), captured);

        final Map<String, List<Integer>> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, List<Integer>>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> valueFailingOnThirdRow(rs, failure), () -> biCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), biCaptured);
    }

    // groupTo(keyExtractor, valueExtractor, downstream, supplier): the supplied map holds the collector's intermediate containers
    // until the last row is read. A value extractor failing on a later row adds no container for that row ("b"), and the
    // containers of the earlier rows stay in the map unfinished (here StringBuilders in a Map<String, String>), as documented;
    // a collector with IDENTITY_FINISH leaves its (final) containers.
    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public void testGroupToCollectorLeavesEarlierUnfinishedContainersInSuppliedMapWhenValueExtractorFailsOnLaterRow() throws SQLException {
        final SQLException failure = new SQLException("value read failed on row 3");
        final Collector<Integer, StringBuilder, String> joining = Collector.of(StringBuilder::new, (sb, v) -> sb.append(v), (l, r) -> l.append(r),
                StringBuilder::toString);

        final Map<String, String> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, String>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), joining, () -> captured);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(List.of("a"), new ArrayList<>(captured.keySet()));
        final Object unfinished = ((Map) captured).get("a");
        assertTrue(unfinished instanceof StringBuilder, String.valueOf(unfinished));
        assertEquals("12", unfinished.toString());

        final Map<String, String> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, String>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> valueFailingOnThirdRow(rs, failure), joining, () -> biCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(List.of("a"), new ArrayList<>(biCaptured.keySet()));
        final Object biUnfinished = ((Map) biCaptured).get("a");
        assertTrue(biUnfinished instanceof StringBuilder, String.valueOf(biUnfinished));
        assertEquals("12", biUnfinished.toString());

        // Without a failure the containers are finished.
        final Jdbc.ResultExtractor<Map<String, String>> finishingExtractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), joining,
                () -> new LinkedHashMap<>());
        assertEquals(Map.of("a", "12", "b", "3"), finishingExtractor.apply(threeGroupedRows()));

        final Map<String, List<Integer>> identityCaptured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, List<Integer>>> identityExtractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), Collectors.toList(), () -> identityCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> identityExtractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), identityCaptured);
    }

    // A collector over lists whose accumulator throws `failure` for `failingValue`.
    private static Collector<Integer, List<Integer>, String> listCollectorFailingOn(final int failingValue, final RuntimeException failure) {
        return Collector.of(ArrayList::new, (list, value) -> {
            if (value == failingValue) {
                throw failure;
            }

            list.add(value);
        }, (left, right) -> {
            left.addAll(right);
            return left;
        }, Object::toString);
    }

    // groupTo(keyExtractor, valueExtractor, downstream, supplier) puts a new group's container into the supplied map only after
    // the collector accumulated the row's value into it: an accumulator failing on the first row of a group ("b") adds no
    // (empty) container for it, as a failing extractor adds none. The container was put first, leaving {a=[1, 2], b=[]}.
    @Test
    public void testGroupToCollectorAddsNoContainerWhenAccumulatorFailsOnFirstRowOfNewGroup() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("accumulator failed");
        final Collector<Integer, List<Integer>, String> failingOnThree = listCollectorFailingOn(3, failure);

        final Map<String, String> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, String>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnThree,
                () -> captured);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), captured);

        final Map<String, String> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, String>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2), failingOnThree, () -> biCaptured);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), biCaptured);

        // A failure on the very first row leaves the supplied map empty.
        final Collector<Integer, List<Integer>, String> failingOnOne = listCollectorFailingOn(1, failure);
        final Map<String, String> firstRowCaptured = new LinkedHashMap<>();
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnOne, () -> firstRowCaptured).apply(threeGroupedRows())));
        assertTrue(firstRowCaptured.isEmpty(), firstRowCaptured.toString());

        final Map<String, String> biFirstRowCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2), failingOnOne, () -> biFirstRowCaptured)
                                .apply(threeGroupedRows(), List.of("k", "v"))));
        assertTrue(biFirstRowCaptured.isEmpty(), biFirstRowCaptured.toString());

        // A failure on a later row of an existing group keeps that group's container with the values accumulated before it.
        final Collector<Integer, List<Integer>, String> failingOnTwo = listCollectorFailingOn(2, failure);
        final Map<String, String> existingGroupCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnTwo, () -> existingGroupCaptured)
                                .apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1)), existingGroupCaptured);

        // A collector supplier failing for a new group adds no group either.
        final int[] supplierCalls = { 0 };
        final Collector<Integer, List<Integer>, String> supplierFailingOnSecondGroup = Collector.of(() -> {
            if (++supplierCalls[0] == 2) {
                throw failure;
            }

            return new ArrayList<>();
        }, List::add, (left, right) -> {
            left.addAll(right);
            return left;
        }, Object::toString);
        final Map<String, String> supplierCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.BiResultExtractor
                                .groupTo((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2), supplierFailingOnSecondGroup, () -> supplierCaptured)
                                .apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), supplierCaptured);
    }

    @Test
    public void testToMergedListRejectsNullOrEmptyIdPropertyElement() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toMergedList(TestEntity.class, Arrays.asList("id", null)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toMergedList(TestEntity.class, Arrays.asList("id", "")));
    }

    @Test
    public void testRowMapperBuilderAndBiRowMapperToRowMapperExposeUnmodifiableColumnLabels() throws SQLException {
        final Jdbc.RowMapper<Integer> builderMapper = Jdbc.RowMapper.builder().getLong(1).to((labels, row) -> {
            assertThrows(UnsupportedOperationException.class, () -> labels.set(0, "mutated"));
            return labels.size();
        });
        assertEquals(3, builderMapper.apply(mockResultSet));

        @SuppressWarnings("deprecation")
        final Jdbc.RowMapper<Integer> adaptedMapper = ((Jdbc.BiRowMapper<Integer>) (rs, labels) -> {
            assertThrows(UnsupportedOperationException.class, () -> labels.add("extra"));
            return labels.size();
        }).toRowMapper();
        assertEquals(3, adaptedMapper.apply(mockResultSet));
    }

    @Test
    public void testBiRowMapperBeanAtomicInitAndFilteredPrefixResolution() throws SQLException {
        final Jdbc.BiRowMapper<TestEntity> strictMapper = Jdbc.BiRowMapper.to(TestEntity.class, false);
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);

        assertThrows(IllegalArgumentException.class, () -> strictMapper.apply(rs1, List.of("id", "unknown_col")));

        when(rs2.getLong(1)).thenReturn(7L);
        when(rs2.getObject(1)).thenReturn(7L);
        when(rs2.getString(2)).thenReturn("Alice");
        final TestEntity entity = strictMapper.apply(rs2, List.of("id", "name"));
        assertEquals(7L, entity.getId());
        assertEquals("Alice", entity.getName());

        final Jdbc.BiRowMapper<ParentWithChildEntity> filteredNestedMapper = Jdbc.BiRowMapper.to(ParentWithChildEntity.class,
                col -> !col.startsWith("ignored."), col -> col, true);
        final ResultSet rsNested = mock(ResultSet.class);
        when(rsNested.getLong(2)).thenReturn(11L);
        when(rsNested.getObject(2)).thenReturn(11L);
        when(rsNested.getString(3)).thenReturn("NestedName");

        final ParentWithChildEntity parent = filteredNestedMapper.apply(rsNested, List.of("ignored.foo", "id", "child.name"));
        assertEquals(11L, parent.getId());
        assertNotNull(parent.getChild());
        assertEquals("NestedName", parent.getChild().getName());
    }

    @Test
    public void testBiRowMapperScalarChecksColumnCountAcrossSameResultSet() throws SQLException {
        final Jdbc.BiRowMapper<Integer> scalarMapper = Jdbc.BiRowMapper.to(Integer.class);
        when(mockResultSet.getInt(1)).thenReturn(42);
        when(mockResultSet.getObject(1)).thenReturn(42);

        assertEquals(42, scalarMapper.apply(mockResultSet, List.of("id")));
        assertThrows(IllegalArgumentException.class, () -> scalarMapper.apply(mockResultSet, List.of("id", "name")));
    }

    @Test
    public void testBiRowMapperToMapWithRowExtractorResizesBufferAcrossDifferentColumnLists() throws SQLException {
        final Jdbc.BiRowMapper<Map<String, Object>> mapper = Jdbc.BiRowMapper.toMap((rs, output) -> {
            for (int i = 0; i < output.length; i++) {
                output[i] = "v" + (i + 1);
            }
        });

        final Map<String, Object> first = mapper.apply(mockResultSet, List.of("a"));
        assertEquals(Map.of("a", "v1"), first);

        final Map<String, Object> second = mapper.apply(mockResultSet, List.of("a", "b", "c"));
        assertEquals(Map.of("a", "v1", "b", "v2", "c", "v3"), second);
    }

    @Test
    public void testBiRowMapperToDisposableObjArrayClearsBufferOnMidRowFailure() throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = Jdbc.BiRowMapper.toDisposableObjArray();
        final ResultSet rsFail = mock(ResultSet.class);
        when(rsFail.getObject(1)).thenReturn("secret");
        when(rsFail.getObject(2)).thenThrow(new SQLException("col 2 boom"));

        assertThrows(SQLException.class, () -> mapper.apply(rsFail, List.of("c1", "c2")));

        final ResultSet rsNext = mock(ResultSet.class);
        when(rsNext.getObject(1)).thenReturn(null);
        when(rsNext.getObject(2)).thenReturn("ok");
        final DisposableObjArray arr = mapper.apply(rsNext, List.of("c1", "c2"));
        assertNull(arr.get(0));
        assertEquals("ok", arr.get(1));
    }

    @Test
    @SuppressWarnings("rawtypes")
    public void testBiRowMapperBuilderCaseInsensitiveColumnGetterOverride() throws SQLException {
        final Jdbc.BiRowMapper<List> mapper = Jdbc.BiRowMapper.builder().get("id", (rs, idx) -> "first").get("ID", (rs, idx) -> "second").to(List.class);

        // "Id" matches neither configured name exactly, so the case-insensitive fallback applies: the getter configured last wins.
        final List<?> row = mapper.apply(mockResultSet, List.of("Id"));
        assertEquals(List.of("second"), row);
    }

    @Test
    public void testColumnOneSetTypeDelegatesThroughPreparedQuerySetObject() throws SQLException {
        final Type<String> stringType = Type.of(String.class);
        @SuppressWarnings("rawtypes")
        final Jdbc.BiParametersSetter<AbstractQuery, String> setter = Jdbc.Columns.ColumnOne.set(stringType);

        assertThrows(IllegalArgumentException.class, () -> setter.accept(null, "abc"));

        setter.accept(mockAbstractQuery, "abc");
        verify(mockAbstractQuery).setObject(1, "abc", stringType);
    }

    @Test
    public void testOutParamResultReturnsStableUnmodifiableViews() {
        final List<Jdbc.OutParam> sourceList = new ArrayList<>();
        sourceList.add(Jdbc.OutParam.of(1, Types.INTEGER));
        final Map<Object, Object> sourceMap = new LinkedHashMap<>();
        sourceMap.put(1, 99);

        final Jdbc.OutParamResult result = new Jdbc.OutParamResult(sourceList, sourceMap);
        sourceList.clear();
        sourceMap.clear();

        assertSame(result.getOutParams(), result.getOutParams());
        assertSame(result.getOutParamValues(), result.getOutParamValues());
        assertEquals(1, result.getOutParams().size());
        assertEquals(99, result.<Integer> getOutParamValue(1));
        assertThrows(UnsupportedOperationException.class, () -> result.getOutParams().clear());
        assertThrows(UnsupportedOperationException.class, () -> result.getOutParamValues().clear());
    }

    @Test
    public void testDaoCacheInvalidatesNamedSqlBatchInsertWithNullSqlAndNonEmptyEntities() throws Exception {
        final Method batchInsertWithNamedSql = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(batchInsertWithNamedSql, ImmutableList.of(String.class, Collection.class),
                List.class);

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            final String readKey = "UserDao.findById#users#dao1#[1]";
            defaultCache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
            assertEquals("cachedUser", defaultCache.get(readKey, null, null, sig));

            // Null namedInsertSql with an empty entity list ran no SQL and must not invalidate.
            defaultCache.update("UserDao.batchInsert#users#dao1#[]", Collections.emptyList(), null, new Object[] { null, Collections.emptyList() }, sig);
            assertEquals("cachedUser", defaultCache.get(readKey, null, null, sig));

            // Null namedInsertSql with a non-empty entity list must NOT mistake args[0] == null for an empty collection.
            defaultCache.update("UserDao.batchInsert#users#dao1#[]", List.of(1L), null, new Object[] { null, List.of(new TestEntity()) }, sig);
            assertNull(defaultCache.get(readKey, null, null, sig));
        }

        final Jdbc.DaoCache mapCache = Jdbc.DaoCache.createByMap();
        final String readKey = "UserDao.findById#users#dao1#[1]";
        mapCache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
        mapCache.update("UserDao.batchInsert#users#dao1#[]", List.of(1L), null, new Object[] { null, List.of(new TestEntity()) }, sig);
        assertNull(mapCache.get(readKey, null, null, sig));
    }

    // Applies a batch write to a cache holding one read of the same table, and reports whether the read was invalidated.
    private static boolean invalidatesCachedRead(final Jdbc.DaoCache cache, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig) {
        final String readKey = "UserDao.findById#users#dao1#[1]";
        cache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
        cache.update("UserDao.batchInsert#users#dao1#[]", Collections.emptyList(), null, args, sig);

        final boolean invalidated = cache.get(readKey, null, null, sig) == null;
        cache.clear();
        return invalidated;
    }

    // A method signature without parameter types (null or empty): the position of the entities argument is taken from the
    // method itself, so a named-SQL batch insert is still judged by its second argument, not by its (null) SQL.
    @Test
    public void testDaoCacheLocatesBatchCollectionFromMethodWhenSignatureHasNoParameterTypes() throws Exception {
        final Method namedSqlBatchInsert = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);
        final Method batchInsert = CrudDao.class.getMethod("batchInsert", Collection.class);
        final List<TestEntity> entities = List.of(new TestEntity());

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            for (final Jdbc.DaoCache cache : List.of(defaultCache, Jdbc.DaoCache.createByMap())) {
                for (final ImmutableList<Class<?>> noParamTypes : Arrays.<ImmutableList<Class<?>>> asList(null, ImmutableList.empty())) {
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> namedSqlSig = Tuple.of(namedSqlBatchInsert, noParamTypes, List.class);

                    assertFalse(invalidatesCachedRead(cache, new Object[] { null, Collections.emptyList() }, namedSqlSig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", null }, namedSqlSig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", Collections.emptyList() }, namedSqlSig));
                    // Judged by the first argument (the null SQL), this write of one entity would be skipped.
                    assertTrue(invalidatesCachedRead(cache, new Object[] { null, entities }, namedSqlSig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", entities }, namedSqlSig));

                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(batchInsert, noParamTypes, List.class);

                    assertFalse(invalidatesCachedRead(cache, new Object[] { Collections.emptyList() }, sig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { null }, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { entities }, sig));
                }
            }
        }
    }

    // Fewer arguments than the signature declares (the entities argument of a named-SQL batch method is missing): nothing shows
    // that the write ran no SQL, so it invalidates; it must not fail with ArrayIndexOutOfBoundsException.
    @Test
    public void testDaoCacheInvalidatesBatchWriteWhoseCollectionArgumentIsMissing() throws Exception {
        final Method namedSqlBatchInsert = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            for (final Jdbc.DaoCache cache : List.of(defaultCache, Jdbc.DaoCache.createByMap())) {
                for (final ImmutableList<Class<?>> paramTypes : Arrays.<ImmutableList<Class<?>>> asList(ImmutableList.of(String.class, Collection.class),
                        null)) {
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(namedSqlBatchInsert, paramTypes, List.class);

                    assertTrue(invalidatesCachedRead(cache, new Object[] { null }, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)" }, sig));
                    // No arguments at all (an invalidation standing for unknown writes) is never skipped either.
                    assertTrue(invalidatesCachedRead(cache, new Object[0], sig));
                    assertTrue(invalidatesCachedRead(cache, null, sig));
                }
            }
        }
    }

    @Test
    public void testEncodeCacheKeySegmentEscapesSeparatorAndPercent() throws Exception {
        assertEquals("users", JdbcUtil.encodeCacheKeySegment("users"));
        assertEquals("temp%23items", JdbcUtil.encodeCacheKeySegment("temp#items"));
        assertEquals("100%25%23tbl", JdbcUtil.encodeCacheKeySegment("100%#tbl"));

        final Method getMethod = CrudDao.class.getMethod("get", Object.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(getMethod, ImmutableList.of(Object.class), Object.class);
        final String keyWithHashTable = JdbcUtil.createCacheKey("temp#items", "Dao.get", "dao1", new Object[] { 1L },
                LoggerFactory.getLogger(JdbcReviewFixTest.class));
        final String keyOtherTable = JdbcUtil.createCacheKey("temp", "Dao.get", "dao1", new Object[] { 1L }, LoggerFactory.getLogger(JdbcReviewFixTest.class));

        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        cache.put(keyWithHashTable, "v1", null, new Object[] { 1L }, sig);
        cache.put(keyOtherTable, "v2", null, new Object[] { 1L }, sig);

        cache.update("#" + JdbcUtil.encodeCacheKeySegment("temp#items") + "#", null, null, null, sig);
        assertNull(cache.get(keyWithHashTable, null, null, sig));
        assertEquals("v2", cache.get(keyOtherTable, null, null, sig));
    }

    @Test
    public void testRowConsumerAndBiRowConsumerNullValidationAndNullLabels() throws SQLException {
        final AtomicReference<List<Object>> seen = new AtomicReference<>();
        final Jdbc.BiRowConsumer biConsumer = Jdbc.BiRowConsumer.forDisposableObjArray(TestEntity.class, (labels, arr) -> seen.set(arr.toList()));

        assertThrows(IllegalArgumentException.class, () -> biConsumer.accept(null, List.of("id")));
        assertThrows(IllegalArgumentException.class, () -> biConsumer.accept(mockResultSet, null));

        final ResultSet rsWithNullLabel = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rsWithNullLabel.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(2);
        when(rsWithNullLabel.getLong(1)).thenReturn(9L);
        when(rsWithNullLabel.getObject(1)).thenReturn(9L);
        when(rsWithNullLabel.getObject(2)).thenReturn("raw");

        biConsumer.accept(rsWithNullLabel, Arrays.asList("id", null));
        assertEquals(Arrays.asList(9L, "raw"), seen.get());

        // RowConsumer.forDisposableObjArray(Class, consumer) reads the labels from the metadata: a column reporting neither a label
        // nor a name is read with the default reader.
        final Jdbc.RowConsumer rowConsumer = Jdbc.RowConsumer.forDisposableObjArray(TestEntity.class, arr -> seen.set(arr.toList()));

        assertThrows(IllegalArgumentException.class, () -> rowConsumer.accept(null));

        final ResultSet rsWithoutLabel = mock(ResultSet.class);
        final ResultSetMetaData metaDataWithoutLabel = mock(ResultSetMetaData.class);
        when(rsWithoutLabel.getMetaData()).thenReturn(metaDataWithoutLabel);
        when(metaDataWithoutLabel.getColumnCount()).thenReturn(2);
        when(metaDataWithoutLabel.getColumnLabel(1)).thenReturn(null);
        when(metaDataWithoutLabel.getColumnName(1)).thenReturn(null);
        when(metaDataWithoutLabel.getColumnLabel(2)).thenReturn("id");
        when(rsWithoutLabel.getObject(1)).thenReturn("raw");
        when(rsWithoutLabel.getLong(2)).thenReturn(9L);
        when(rsWithoutLabel.getObject(2)).thenReturn(9L);

        rowConsumer.accept(rsWithoutLabel);
        assertEquals(Arrays.asList("raw", 9L), seen.get());
    }

    public static class PluralAccount {
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    public static class PluralAccountHolder {
        private PluralAccount accounts;

        public PluralAccount getAccounts() {
            return accounts;
        }

        public void setAccounts(final PluralAccount accounts) {
            this.accounts = accounts;
        }
    }

    // The bean BiRowMapper tolerates a null label with ignoreUnmatchedColumns=true, but handed the label list (with the null)
    // to JdbcUtil.checkPrefix, whose pluralized-prefix disambiguation dereferenced every label: NPE instead of mapping
    // "account.id" to the "accounts" bean property.
    @Test
    public void testBeanBiRowMapperWithNullLabelResolvesPluralizedPrefix() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("ignored");
        when(rs.getLong(2)).thenReturn(7L);
        when(rs.getObject(2)).thenReturn(7L);
        final List<String> labels = Arrays.asList(null, "account.id");

        final PluralAccountHolder viaPlain = Jdbc.BiRowMapper.to(PluralAccountHolder.class, true).apply(rs, labels);
        assertNotNull(viaPlain.getAccounts());
        assertEquals(Long.valueOf(7L), viaPlain.getAccounts().getId());

        final PluralAccountHolder viaPrefixMap = Jdbc.BiRowMapper.to(PluralAccountHolder.class, Map.of("other", "accounts"), true).apply(rs, labels);
        assertNotNull(viaPrefixMap.getAccounts());
        assertEquals(Long.valueOf(7L), viaPrefixMap.getAccounts().getId());
    }

    public static class NoIdAccount {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // "account" is no property, "accounts" is a bean property whose bean has no "id", and column "account.id" belongs to the
    // top-level property accountId.
    public static class AccountColumnHolder {
        @com.landawn.abacus.annotation.Column("account.id")
        private Long accountId;
        private NoIdAccount accounts;

        public Long getAccountId() {
            return accountId;
        }

        public void setAccountId(final Long accountId) {
            this.accountId = accountId;
        }

        public NoIdAccount getAccounts() {
            return accounts;
        }

        public void setAccounts(final NoIdAccount accounts) {
            this.accounts = accounts;
        }
    }

    // The same bean properties without a column named "account.id".
    public static class NoIdAccountHolder {
        private NoIdAccount accounts;

        public NoIdAccount getAccounts() {
            return accounts;
        }

        public void setAccounts(final NoIdAccount accounts) {
            this.accounts = accounts;
        }
    }

    // "account.id" maps through the column-to-property map to accountId (plain and prefix-map bean BiRowMappers): neither
    // checkPrefix's pluralized "accounts.id" (which doesn't resolve) nor a prefix map naming "accounts" redirects it, and the
    // pluralized bean property is left alone. (The column-to-property lookup of the original label already succeeds before
    // checkPrefix runs.)
    @Test
    public void testBeanBiRowMapperKeepsOriginalLabelWhenRewrittenPluralPrefixDoesNotResolve() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getObject(1)).thenReturn(7L);
        final List<String> labels = List.of("account.id");

        for (final Jdbc.BiRowMapper<AccountColumnHolder> mapper : List.of(Jdbc.BiRowMapper.to(AccountColumnHolder.class),
                Jdbc.BiRowMapper.to(AccountColumnHolder.class, Map.of("other", "accounts")),
                Jdbc.BiRowMapper.to(AccountColumnHolder.class, Map.of("account", "accounts"), false))) {
            final AccountColumnHolder holder = mapper.apply(rs, labels);
            assertEquals(Long.valueOf(7L), holder.getAccountId());
            assertNull(holder.getAccounts());
        }
    }

    // A rewritten prefix that resolves is used ("account.name" -> accounts.name). "account.id" does not resolve rewritten
    // ("accounts.id"), and the original label is neither a property path (its prefix "account" is no property, which is why it
    // was rewritten) nor a mapped column: it is an unmatched column, rejected by a strict mapper and skipped by a lenient one.
    @Test
    public void testBeanBiRowMapperRewrittenPluralPrefixResolvesOrIsUnmatched() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("savings");
        when(rs.getObject(1)).thenReturn("savings");

        for (final Jdbc.BiRowMapper<NoIdAccountHolder> mapper : List.of(Jdbc.BiRowMapper.to(NoIdAccountHolder.class),
                Jdbc.BiRowMapper.to(NoIdAccountHolder.class, Map.of("other", "accounts")))) {
            final NoIdAccountHolder holder = mapper.apply(rs, List.of("account.name"));
            assertNotNull(holder.getAccounts());
            assertEquals("savings", holder.getAccounts().getName());
        }

        final ResultSet idRs = mock(ResultSet.class);
        when(idRs.getObject(1)).thenReturn(7L);
        final List<String> idLabels = List.of("account.id");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class).apply(idRs, idLabels));
        assertTrue(failure.getMessage().contains("mapping to column: account.id"), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class, Map.of("account", "accounts"), false).apply(idRs, idLabels));
        assertTrue(failure.getMessage().contains("mapping to column: account.id"), failure.getMessage());

        assertNull(Jdbc.BiRowMapper.to(NoIdAccountHolder.class, true).apply(idRs, idLabels).getAccounts());
        assertNull(Jdbc.BiRowMapper.to(NoIdAccountHolder.class, Map.of("account", "accounts"), true).apply(idRs, idLabels).getAccounts());
    }

    // The plural-prefix rule ("account." -> the bean property "accounts") applies only while no column is labelled "accounts.".
    // A bean BiRowMapper with a column-name filter decides that from the labels the filter keeps, not from every label of the
    // result set: a filtered-out "accounts.name" column must not stop "account.name" from being mapped.
    @Test
    public void testFilteringBeanBiRowMapperResolvesPluralPrefixAgainstFilteredLabels() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("checking");
        when(rs.getObject(1)).thenReturn("checking");
        when(rs.getString(2)).thenReturn("savings");
        when(rs.getObject(2)).thenReturn("savings");
        final List<String> labels = List.of("accounts.name", "account.name");

        final NoIdAccountHolder filtered = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, label -> !"accounts.name".equals(label), label -> label, false)
                .apply(rs, labels);
        assertNotNull(filtered.getAccounts());
        assertEquals("savings", filtered.getAccounts().getName());

        // With both columns mapped, "account." is ambiguous next to "accounts." and is left alone: an unmatched column.
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class, false).apply(rs, labels));
        assertTrue(failure.getMessage().contains("mapping to column: account.name"), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class, label -> true, label -> label, false).apply(rs, labels));
        assertTrue(failure.getMessage().contains("mapping to column: account.name"), failure.getMessage());

        final NoIdAccountHolder lenient = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, true).apply(rs, labels);
        assertNotNull(lenient.getAccounts());
        assertEquals("checking", lenient.getAccounts().getName());
    }

    // ... and from the converted labels, not the raw ones.
    @Test
    public void testConvertingBeanBiRowMapperResolvesPluralPrefixAgainstConvertedLabels() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("checking");
        when(rs.getObject(1)).thenReturn("checking");
        when(rs.getString(2)).thenReturn("savings");
        when(rs.getObject(2)).thenReturn("savings");

        // A label that becomes an "accounts." label only when converted makes "account." ambiguous.
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "ACCTS_NAME".equals(label) ? "accounts.name" : label, false)
                        .apply(rs, List.of("ACCTS_NAME", "account.name")));
        assertTrue(failure.getMessage().contains("mapping to column: account.name"), failure.getMessage());

        // A raw "accounts." label that is converted to something else no longer does: to an unmatched name (skipped) ...
        final List<String> labels = List.of("accounts.name", "account.name");
        final NoIdAccountHolder renamed = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "accounts.name".equals(label) ? "unmatched" : label, true)
                .apply(rs, labels);
        assertNotNull(renamed.getAccounts());
        assertEquals("savings", renamed.getAccounts().getName());

        // ... or to null, which excludes the column.
        final NoIdAccountHolder excluded = Jdbc.BiRowMapper.to(NoIdAccountHolder.class, null, label -> "accounts.name".equals(label) ? null : label, false)
                .apply(rs, labels);
        assertNotNull(excluded.getAccounts());
        assertEquals("savings", excluded.getAccounts().getName());
    }

    // RowExtractor.forType(entityClass) failed with a NullPointerException on a column without a label (lower-casing it for the
    // column-to-property lookup); such a column matches no property and is read like an unmatched column.
    @Test
    public void testRowExtractorForTypeReadsNullLabelColumnAsUnmatched() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn(null);
        when(md.getColumnName(1)).thenReturn(null);
        when(md.getColumnLabel(2)).thenReturn("name");
        when(rs.getObject(1)).thenReturn("raw");
        when(rs.getString(2)).thenReturn("John");

        final Object[] row = new Object[2];
        Jdbc.RowExtractor.forType(TestEntity.class).accept(rs, row);
        assertEquals("raw", row[0]);
        assertEquals("John", row[1]);

        final Object[] configuredRow = new Object[2];
        Jdbc.RowExtractor.forType(TestEntity.class, Arrays.asList(null, "name"), Map.of("t", "child")).accept(rs, configuredRow);
        assertEquals("raw", configuredRow[0]);
        assertEquals("John", configuredRow[1]);
    }

    @Test
    public void testResultExtractorToDatasetWithEntityClassAndNullLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn(null);
        when(md.getColumnName(1)).thenReturn(null);
        when(md.getColumnLabel(2)).thenReturn("name");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("raw");
        when(rs.getString(2)).thenReturn("John");

        final com.landawn.abacus.util.Dataset dataset = Jdbc.ResultExtractor.toDataset(TestEntity.class).apply(rs);
        assertEquals(1, dataset.size());
        assertEquals("raw", dataset.get(0, 0));
        assertEquals("John", dataset.get(0, 1));
    }

    // Strict bean mapping (ignoreUnmatchedColumns = false) rejects a column without a label: it can't be matched to a property.
    @Test
    public void testStrictBeanBiRowMapperRejectsNullLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(7L);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getObject(2)).thenReturn("raw");
        final List<String> labels = Arrays.asList("id", null);

        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class).apply(rs, labels));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class, false).apply(rs, labels));

        final TestEntity lenient = Jdbc.BiRowMapper.to(TestEntity.class, true).apply(rs, labels);
        assertEquals(Long.valueOf(7L), lenient.getId());
    }

    @Test
    public void testFilteringBeanBiRowMapperNullLabelHandling() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(7L);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getObject(2)).thenReturn("raw");
        final List<String> labels = Arrays.asList("id", null);

        // A filter accepting the null label: the column is included but can't be matched.
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class, s -> true, s -> s, false).apply(rs, labels));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(TestEntity.class, s -> true, s -> s).apply(rs, labels));

        // A filter rejecting it: the column is skipped.
        final List<String> tested = new ArrayList<>();
        final TestEntity filtered = Jdbc.BiRowMapper.to(TestEntity.class, s -> {
            tested.add(s);
            return s != null;
        }, s -> s, false).apply(rs, labels);
        assertEquals(Long.valueOf(7L), filtered.getId());
        assertEquals(Arrays.asList("id", null), tested);

        // ignoreUnmatchedColumns = true: the null label is skipped without being passed to the filter.
        tested.clear();
        final TestEntity lenient = Jdbc.BiRowMapper.to(TestEntity.class, s -> {
            tested.add(s);
            return true;
        }, s -> s, true).apply(rs, labels);
        assertEquals(Long.valueOf(7L), lenient.getId());
        assertEquals(Arrays.asList("id"), tested);
    }

    @Test
    public void testPrefixMapBeanBiRowMapperNullLabelHandling() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(7L);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getObject(2)).thenReturn("raw");
        when(rs.getObject(3)).thenReturn("Kid");
        when(rs.getString(3)).thenReturn("Kid");
        final List<String> labels = Arrays.asList("id", null, "c.name");

        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(ParentWithChildEntity.class, Map.of("c", "child")).apply(rs, labels));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.BiRowMapper.to(ParentWithChildEntity.class, Map.of("c", "child"), false).apply(rs, labels));

        final ParentWithChildEntity lenient = Jdbc.BiRowMapper.to(ParentWithChildEntity.class, Map.of("c", "child"), true).apply(rs, labels);
        assertEquals(Long.valueOf(7L), lenient.getId());
        assertNotNull(lenient.getChild());
        assertEquals("Kid", lenient.getChild().getName());
    }

    @Test
    public void testRowMapperToDisposableObjArrayClearsBufferOnMidRowFailure() throws SQLException {
        final Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray();
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(rs.getObject(1)).thenReturn("row1-a", "row2-a");
        when(rs.getObject(2)).thenReturn("row1-b").thenThrow(new SQLException("col 2 boom"));

        final DisposableObjArray first = mapper.apply(rs);
        assertEquals("row1-a", first.get(0));
        assertEquals("row1-b", first.get(1));

        assertThrows(SQLException.class, () -> mapper.apply(rs));
        // The shared buffer must not keep a mix of the failed row's and the previous row's values.
        assertNull(first.get(0));
        assertNull(first.get(1));
    }

    @Test
    public void testRowMapperToDisposableObjArrayWithClassClearsBufferAndSkipsNullLabels() throws SQLException {
        final Jdbc.RowMapper<DisposableObjArray> mapper = Jdbc.RowMapper.toDisposableObjArray(TestEntity.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        // A driver reporting neither a label nor a name: the column used to NPE on toLowerCase; it is read with the default reader.
        when(md.getColumnLabel(1)).thenReturn(null);
        when(md.getColumnName(1)).thenReturn(null);
        when(md.getColumnLabel(2)).thenReturn("name");
        when(rs.getObject(1)).thenReturn("raw", "raw2");
        when(rs.getString(2)).thenReturn("John").thenThrow(new SQLException("col 2 boom"));

        final DisposableObjArray first = mapper.apply(rs);
        assertEquals("raw", first.get(0));
        assertEquals("John", first.get(1));

        assertThrows(SQLException.class, () -> mapper.apply(rs));
        assertNull(first.get(0));
        assertNull(first.get(1));
    }

    // The BiRowMapper variant: a column without a label (null) is read with the default reader instead of failing with
    // "'propName' cannot be null", and a row failing part-way clears the shared buffer instead of leaving a mix of the failed
    // row's and the previous row's values.
    @Test
    public void testBiRowMapperToDisposableObjArrayWithClassClearsBufferAndSkipsNullLabels() throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = Jdbc.BiRowMapper.toDisposableObjArray(TestEntity.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("raw", "raw2");
        when(rs.getLong(2)).thenReturn(5L, 6L);
        when(rs.getObject(2)).thenReturn(5L, 6L);
        when(rs.getString(3)).thenReturn("n1").thenThrow(new SQLException("col 3 boom"));
        final List<String> labels = Arrays.asList(null, "id", "name");

        final DisposableObjArray first = mapper.apply(rs, labels);
        assertEquals(Arrays.asList("raw", 5L, "n1"), first.toList());

        assertThrows(SQLException.class, () -> mapper.apply(rs, labels));
        assertEquals(Arrays.asList(null, null, null), first.toList());
    }
}
